import type { FastifyInstance } from "fastify";
import type pg from "pg";
import {
  applyNotebookWrite,
  backupStatus as sharedBackupStatus,
  commitLog,
  commitMove,
  listNotebooks as sharedListNotebooks,
  notebookInkHash as sharedNotebookInkHash,
  notebookLog,
  undoDelete,
  type BackupMissing,
  type BackupStatus,
  type SqlClient,
  type WebNotebook,
} from "@zetteldraw/sync";
import { pgSqlRunner } from "./db.js";
import type { SyncScope } from "./sync.js";
import { asSharedBlobStore, MissingBlobError, type InkStorage } from "./storage.js";
import { BadRequest } from "./validate.js";
import { ackLostDevice, cancelHandOff, getWriterStatus, handBack, handOff } from "./writer.js";

export type { BackupMissing, BackupStatus, WebNotebook };
export { SCRATCHPAD } from "@zetteldraw/sync";

export class NotFound extends Error {}
export class Forbidden extends Error {}

function sqlOf(db: pg.Pool | pg.PoolClient): SqlClient {
  return {
    async query<T = Record<string, unknown>>(text: string, params: readonly unknown[] = []) {
      const res = await db.query(text, params as unknown[]);
      return { rows: res.rows as T[] };
    },
  };
}

export function listNotebooks(pool: pg.Pool, scope: SyncScope) {
  return sharedListNotebooks(sqlOf(pool), scope);
}

export function backupStatus(pool: pg.Pool, storage: InkStorage, scope: SyncScope): Promise<BackupStatus> {
  return sharedBackupStatus(pgSqlRunner(pool), asSharedBlobStore(storage), scope);
}

function header(req: { headers: Record<string, unknown> }, name: string): string {
  const value = req.headers[name];
  return typeof value === "string" ? value : "";
}

function writeFrom(req: { headers: Record<string, unknown>; body: unknown }) {
  const baseHash = header(req, "x-base-hash");
  const baseRev = Number(header(req, "x-base-rev"));
  if (!/^[0-9a-f]{64}$/.test(baseHash) || !Number.isSafeInteger(baseRev)) {
    throw new BadRequest("x-base-hash and x-base-rev are required");
  }
  if (!Buffer.isBuffer(req.body)) throw new BadRequest("expected application/octet-stream body");
  const undo = header(req, "x-undo-page");
  return { baseHash, baseRev, bytes: new Uint8Array(req.body), undoPage: undo || null };
}

export function registerWebRoutes(
  app: FastifyInstance,
  pool: pg.Pool,
  scopeOf: (req: { principal?: import("./auth.js").AuthPrincipal }) => SyncScope,
  storage?: InkStorage,
): void {
  app.get("/web/notebooks", async (req) => ({
    notebooks: await listNotebooks(pool, scopeOf(req)),
  }));

  app.get<{ Params: { id: string } }>("/web/notebooks/:id/pages", async (req) => {
    const log = await notebookLog(sqlOf(pool), req.params.id, scopeOf(req));
    return { ...log, pages: [], ink_url: `/web/notebooks/${req.params.id}/ink` };
  });

  if (storage) {
    const sendInk = async (
      req: { params: { id: string }; method: string; headers: { "if-none-match"?: string } },
      reply: {
        header: (k: string, v: string) => unknown;
        code: (n: number) => { send: (b?: unknown) => unknown };
        send: (b?: unknown) => unknown;
      },
    ) => {
      const hash = await sharedNotebookInkHash(sqlOf(pool), req.params.id, scopeOf(req as never));
      const etag = `"${hash}"`;
      reply.header("content-type", "application/octet-stream");
      reply.header("cache-control", "private, max-age=60");
      reply.header("etag", etag);
      if (req.headers["if-none-match"] === etag) return reply.code(304).send();
      try {
        if (req.method === "HEAD") {
          const bytes = storage.size ? await storage.size(hash) : (await storage.get(hash)).length;
          reply.header("content-length", String(bytes));
          return reply.send();
        }
        return reply.send(await storage.get(hash));
      } catch (err) {
        if (err instanceof MissingBlobError || (err instanceof Error && /missing object/.test(err.message))) {
          throw new NotFound("ink log blob missing");
        }
        throw err;
      }
    };
    app.get<{ Params: { id: string } }>("/web/notebooks/:id/ink", { exposeHeadRoute: false }, sendInk as never);
    app.head<{ Params: { id: string } }>("/web/notebooks/:id/ink", sendInk as never);

    app.post<{ Params: { id: string } }>("/web/notebooks/:id/log", async (req) => {
      return commitLog(pgSqlRunner(pool), asSharedBlobStore(storage), scopeOf(req), req.params.id, writeFrom(req));
    });

    app.post<{ Params: { id: string } }>("/web/notebooks/:id/move", async (req) => {
      const dest = header(req, "x-dest-notebook");
      const destBytes = Number(header(req, "x-dest-bytes"));
      if (!dest) throw new BadRequest("x-dest-notebook is required");
      if (!Buffer.isBuffer(req.body) || !Number.isSafeInteger(destBytes) || destBytes <= 0 || destBytes >= req.body.length) {
        throw new BadRequest("move body must be destination bytes followed by source bytes");
      }
      const destHash = header(req, "x-dest-hash");
      const destRev = Number(header(req, "x-dest-rev"));
      const source = writeFrom(req);
      return commitMove(
        pgSqlRunner(pool),
        asSharedBlobStore(storage),
        scopeOf(req),
        req.params.id,
        dest,
        { ...source, bytes: new Uint8Array(req.body.subarray(destBytes)) },
        { baseHash: destHash, baseRev: destRev, bytes: new Uint8Array(req.body.subarray(0, destBytes)) },
      );
    });

    app.get("/web/backup-status", async (req) => backupStatus(pool, storage, scopeOf(req)));

    app.get("/web/writer", async (req) => {
      const scope = scopeOf(req);
      if (scope.kind !== "user") throw new Forbidden("Google sign-in required");
      return getWriterStatus(pool, scope.userId);
    });

    app.post<{ Body?: { target?: unknown } }>("/web/writer/hand-off", async (req) => {
      const scope = scopeOf(req);
      if (scope.kind !== "user") throw new Forbidden("Google sign-in required");
      const target = req.body?.target === "device" ? "device" : "cloud";
      const backup = await backupStatus(pool, storage, scope);
      try {
        return await handOff(pool, scope.userId, backup.ready_for_device_restore, { target });
      } catch (err) {
        throw new BadRequest(err instanceof Error ? err.message : "Hand off failed");
      }
    });

    app.post("/web/writer/lost-device", async (req) => {
      const scope = scopeOf(req);
      if (scope.kind !== "user") throw new Forbidden("Google sign-in required");
      const backup = await backupStatus(pool, storage, scope);
      try {
        return await ackLostDevice(pool, scope.userId, backup.ready_for_device_restore);
      } catch (err) {
        throw new BadRequest(err instanceof Error ? err.message : "Lost-device confirm failed");
      }
    });

    app.post("/web/writer/cancel", async (req) => {
      const scope = scopeOf(req);
      if (scope.kind !== "user") throw new Forbidden("Google sign-in required");
      try {
        return await cancelHandOff(pool, scope.userId, true);
      } catch (err) {
        throw new BadRequest(err instanceof Error ? err.message : "Cancel failed");
      }
    });

    app.post("/web/writer/hand-back", async (req) => {
      const scope = scopeOf(req);
      if (scope.kind !== "user") throw new Forbidden("Google sign-in required");
      try {
        return await handBack(pool, scope.userId, true);
      } catch (err) {
        throw new BadRequest(err instanceof Error ? err.message : "Hand back failed");
      }
    });

    app.post<{ Params: { id: string } }>("/web/pages/:id/undo", async (req) => {
      return undoDelete(pgSqlRunner(pool), asSharedBlobStore(storage), scopeOf(req), req.params.id);
    });
  }

  const notebookWrite = (scope: SyncScope, action: string, id: string | null, body: unknown) => {
    if (!storage) throw new BadRequest("ink storage is required");
    return applyNotebookWrite(
      pgSqlRunner(pool),
      asSharedBlobStore(storage),
      scope,
      action,
      id,
      body && typeof body === "object" ? (body as Record<string, unknown>) : {},
    );
  };

  app.post<{ Body: Record<string, unknown> }>("/web/notebooks", async (req) =>
    notebookWrite(scopeOf(req), "create", null, req.body),
  );

  app.post<{ Params: { id: string; action: string }; Body: Record<string, unknown> }>(
    "/web/notebooks/:id/:action",
    async (req) => notebookWrite(scopeOf(req), req.params.action, req.params.id, req.body),
  );

  app.patch("/web/notebooks/:id", async (_req, reply) =>
    reply.code(405).send({ error: "read_only", message: "Use the notebook write actions." }),
  );
}

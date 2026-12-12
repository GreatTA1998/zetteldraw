import type { FastifyInstance } from "fastify";
import type pg from "pg";
import {
  backupStatus as sharedBackupStatus,
  listNotebooks as sharedListNotebooks,
  listPages as sharedListPages,
  notebookInkHash as sharedNotebookInkHash,
  placeOfPage as sharedPlaceOfPage,
  placesOf as sharedPlacesOf,
  type BackupMissing,
  type BackupStatus,
  type PagePlace,
  type SqlClient,
  type WebNotebook,
  type WebPage,
  type WebPageLink,
} from "@zetteldraw/sync";
import { pgSqlRunner } from "./db.js";
import type { SyncScope } from "./sync.js";
import { asSharedBlobStore, MissingBlobError, type InkStorage } from "./storage.js";
import { BadRequest } from "./validate.js";
import { deletePage, movePage, placeNotebook, reorderPage, undoDelete } from "./structure.js";
import { ackLostDevice, cancelHandOff, discardPageEdits, getWriterStatus, handBack, handOff } from "./writer.js";

export type { BackupMissing, BackupStatus, PagePlace, WebNotebook, WebPage, WebPageLink };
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

function blobs(storage?: InkStorage) {
  return storage ? asSharedBlobStore(storage) : undefined;
}

export function placesOf(
  pool: pg.Pool | pg.PoolClient,
  pageIds: string[],
  scope: SyncScope,
  storage?: InkStorage,
) {
  return sharedPlacesOf(sqlOf(pool), pageIds, scope, blobs(storage));
}

export function listNotebooks(pool: pg.Pool, scope: SyncScope, storage?: InkStorage) {
  return sharedListNotebooks(sqlOf(pool), scope, blobs(storage));
}

export function listPages(
  pool: pg.Pool,
  rawNotebookId: string,
  scope: SyncScope,
  storage?: InkStorage,
  includeLinks = true,
) {
  return sharedListPages(sqlOf(pool), rawNotebookId, scope, blobs(storage), includeLinks);
}

export function placeOfPage(pool: pg.Pool, pageId: string, scope: SyncScope, storage?: InkStorage) {
  return sharedPlaceOfPage(sqlOf(pool), pageId, scope, blobs(storage));
}

export function backupStatus(pool: pg.Pool, storage: InkStorage, scope: SyncScope): Promise<BackupStatus> {
  return sharedBackupStatus(pgSqlRunner(pool), asSharedBlobStore(storage), scope);
}

function notebookInkHash(pool: pg.Pool, rawNotebookId: string, scope: SyncScope) {
  return sharedNotebookInkHash(sqlOf(pool), rawNotebookId, scope);
}

export function registerWebRoutes(
  app: FastifyInstance,
  pool: pg.Pool,
  scopeOf: (req: { principal?: import("./auth.js").AuthPrincipal }) => SyncScope,
  storage?: InkStorage,
): void {
  app.get("/web/notebooks", async (req) => ({
    notebooks: await listNotebooks(pool, scopeOf(req), storage),
  }));

  app.get<{ Params: { id: string }; Querystring: { links?: string } }>("/web/notebooks/:id/pages", async (req) => ({
    notebook_id: req.params.id,
    pages: await listPages(pool, req.params.id, scopeOf(req), storage, req.query.links !== "0"),
    ink_url: `/web/notebooks/${req.params.id}/ink`,
  }));

  app.get<{ Params: { id: string } }>("/web/pages/:id/place", async (req) =>
    placeOfPage(pool, req.params.id, scopeOf(req), storage),
  );

  if (storage) {
    const sendInk = async (
      req: { params: { id: string }; method: string; headers: { "if-none-match"?: string } },
      reply: {
        header: (k: string, v: string) => unknown;
        code: (n: number) => { send: (b?: unknown) => unknown };
        send: (b?: unknown) => unknown;
      },
    ) => {
      const hash = await notebookInkHash(pool, req.params.id, scopeOf(req as never));
      const etag = `"${hash}"`;
      reply.header("content-type", "application/octet-stream");
      reply.header("cache-control", "private, max-age=60");
      reply.header("etag", etag);
      if (req.headers["if-none-match"] === etag) {
        return reply.code(304).send();
      }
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

    app.get("/web/backup-status", async (req) => backupStatus(pool, storage, scopeOf(req)));

    app.get("/web/writer", async (req) => {
      const scope = scopeOf(req);
      if (scope.kind !== "user") {
        throw new Forbidden("Google sign-in required");
      }
      return getWriterStatus(pool, scope.userId);
    });

    app.post<{ Body?: { target?: unknown } }>("/web/writer/hand-off", async (req) => {
      const scope = scopeOf(req);
      if (scope.kind !== "user") {
        throw new Forbidden("Google sign-in required");
      }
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
      if (scope.kind !== "user") {
        throw new Forbidden("Google sign-in required");
      }
      const backup = await backupStatus(pool, storage, scope);
      try {
        return await ackLostDevice(pool, scope.userId, backup.ready_for_device_restore);
      } catch (err) {
        throw new BadRequest(err instanceof Error ? err.message : "Lost-device confirm failed");
      }
    });

    app.post("/web/writer/cancel", async (req) => {
      const scope = scopeOf(req);
      if (scope.kind !== "user") {
        throw new Forbidden("Google sign-in required");
      }
      try {
        return await cancelHandOff(pool, scope.userId, true);
      } catch (err) {
        throw new BadRequest(err instanceof Error ? err.message : "Cancel failed");
      }
    });

    app.post("/web/writer/discard-page-edits", async (req) => {
      const scope = scopeOf(req);
      if (scope.kind !== "user") {
        throw new Forbidden("Google sign-in required");
      }
      try {
        return await discardPageEdits(pool, scope.userId);
      } catch (err) {
        throw new BadRequest(err instanceof Error ? err.message : "Discard failed");
      }
    });

    app.post("/web/writer/hand-back", async (req) => {
      const scope = scopeOf(req);
      if (scope.kind !== "user") {
        throw new Forbidden("Google sign-in required");
      }
      try {
        return await handBack(pool, scope.userId, true);
      } catch (err) {
        throw new BadRequest(err instanceof Error ? err.message : "Hand back failed");
      }
    });
  }

  app.post<{ Params: { id: string }; Body: { notebook_id?: unknown } }>("/web/pages/:id/delete", async (req) => {
    if (!storage) throw new BadRequest("ink storage is required");
    const notebook = req.body?.notebook_id;
    if (typeof notebook !== "string") throw new BadRequest("notebook_id is required");
    try {
      return await deletePage(pool, storage, scopeOf(req), req.params.id, notebook);
    } catch (err) {
      if (err instanceof Error && (err.name === "NotFound" || err.name === "Busy")) {
        if (err.name === "NotFound") throw new NotFound(err.message);
        throw err;
      }
      if (err instanceof Error && (err.name === "NotLiveWriter" || err.name === "NeedsSync")) throw err;
      throw new BadRequest(err instanceof Error ? err.message : "Delete failed");
    }
  });

  app.post<{ Params: { id: string } }>("/web/pages/:id/undo", async (req) => {
    if (!storage) throw new BadRequest("ink storage is required");
    try {
      return await undoDelete(pool, storage, scopeOf(req), req.params.id);
    } catch (err) {
      if (err instanceof Error && err.name === "NotFound") throw new NotFound(err.message);
      if (err instanceof Error && (err.name === "NotLiveWriter" || err.name === "Busy" || err.name === "NeedsSync")) throw err;
      throw new BadRequest(err instanceof Error ? err.message : "Undo failed");
    }
  });

  app.post<{ Params: { id: string }; Body: { after_id?: unknown; notebook_id?: unknown } }>(
    "/web/pages/:id/reorder",
    async (req) => {
      if (!storage) throw new BadRequest("ink storage is required");
      const after = req.body?.after_id;
      const notebook = req.body?.notebook_id;
      if (typeof notebook !== "string") throw new BadRequest("notebook_id is required");
      if (after !== null && after !== undefined && typeof after !== "string") {
        throw new BadRequest("after_id must be a page id or null");
      }
      try {
        return await reorderPage(pool, storage, scopeOf(req), req.params.id, after ?? null, notebook);
      } catch (err) {
        if (err instanceof Error && err.name === "NotFound") throw new NotFound(err.message);
        if (err instanceof Error && (err.name === "NotLiveWriter" || err.name === "Busy" || err.name === "NeedsSync")) throw err;
        throw new BadRequest(err instanceof Error ? err.message : "Reorder failed");
      }
    },
  );

  app.post<{
    Params: { id: string };
    Body: { notebook_id?: unknown; before_id?: unknown; source_notebook_id?: unknown };
  }>("/web/pages/:id/move", async (req) => {
    if (!storage) throw new BadRequest("ink storage is required");
    const dest = req.body?.notebook_id;
    const before = req.body?.before_id;
    const source = req.body?.source_notebook_id;
    if (typeof dest !== "string") throw new BadRequest("notebook_id is required");
    if (typeof source !== "string") throw new BadRequest("source_notebook_id is required");
    if (before !== null && before !== undefined && typeof before !== "string") {
      throw new BadRequest("before_id must be a page id or null");
    }
    try {
      return await movePage(pool, storage, scopeOf(req), req.params.id, dest, before ?? null, source);
    } catch (err) {
      if (err instanceof Error && err.name === "NotFound") throw new NotFound(err.message);
      if (err instanceof Error && (err.name === "NotLiveWriter" || err.name === "Busy" || err.name === "NeedsSync")) throw err;
      throw new BadRequest(err instanceof Error ? err.message : "Move failed");
    }
  });

  app.post<{ Params: { id: string }; Body: { parent_id?: unknown; before_id?: unknown } }>(
    "/web/notebooks/:id/place",
    async (req) => {
      const parent = req.body?.parent_id;
      const before = req.body?.before_id;
      if (parent !== null && parent !== undefined && typeof parent !== "string") {
        throw new BadRequest("parent_id must be a notebook id or null");
      }
      if (before !== null && before !== undefined && typeof before !== "string") {
        throw new BadRequest("before_id must be a notebook id or null");
      }
      try {
        return await placeNotebook(pool, scopeOf(req), req.params.id, parent ?? null, before ?? null);
      } catch (err) {
        if (err instanceof Error && err.name === "NotFound") throw new NotFound(err.message);
        if (err instanceof Error && (err.name === "NotLiveWriter" || err.name === "Busy" || err.name === "NeedsSync")) throw err;
        throw new BadRequest(err instanceof Error ? err.message : "Place failed");
      }
    },
  );

  app.patch("/web/notebooks/:id", async (_req, reply) =>
    reply.code(405).send({ error: "read_only", message: "The web companion cannot rename notebooks." }),
  );
}

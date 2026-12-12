import postgres from "postgres";
import {
  ackLostDevice,
  assertCanPush,
  backupStatus,
  BadRequest,
  cancelHandOff,
  claimWriter,
  deletePage,
  getWriterStatus,
  handBack,
  handOff,
  discardPageEdits,
  NeedsSync,
  insertSyncDiag,
  logHeads,
  MissingBlobsError,
  movePage,
  NotFound,
  NotLiveWriter,
  parseHeldLogs,
  parseSyncDiagBody,
  placeNotebook,
  prepareSeal,
  pull,
  push,
  reorderPage,
  SCHEMA_VERSION,
  SYNC_DIAG_MAX_BYTES,
  listNotebooks,
  listPages,
  notebookInkHash,
  placeOfPage,
  undoDelete,
  type PushBody,
  type SqlClient,
  type SqlRunner,
} from "@zetteldraw/sync";
import {
  issueAccessToken,
  resolveBearer,
  verifyGoogleIdToken,
  type GoogleUser,
  type Principal,
} from "./auth";
import { R2BlobStore, SHA256 } from "./blob-store";
import { handoffHtml } from "./handoff-page";

export interface Env {
  INK: R2Bucket;
  HYPERDRIVE: Hyperdrive;
  SESSION_SECRET: string;
  GOOGLE_CLIENT_IDS: string;
  DEVICE_TOKENS: string;
}

const SCHEMA_HEADER = "x-zetteldraw-schema";

function json(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(data), {
    status,
    headers: { "content-type": "application/json", "cache-control": "no-store" },
  });
}

function splitCsv(s: string): string[] {
  return s.split(",").map((x) => x.trim()).filter(Boolean);
}

function sqlClient(env: Env) {
  return postgres(env.HYPERDRIVE.connectionString, {
    prepare: false,
    max: 4,
    types: {
      bigint: {
        to: 20,
        from: [20],
        serialize: (x: number) => String(x),
        parse: (x: string) => Number(x),
      },
    },
  });
}

function createSqlRunner(sql: ReturnType<typeof postgres>): SqlRunner {
  const wrap = (conn: ReturnType<typeof postgres>): SqlClient => ({
    async query<T = Record<string, unknown>>(text: string, params: readonly unknown[] = []) {
      const rows = await conn.unsafe(text, params as postgres.ParameterOrJSON<never>[]);
      return { rows: Array.from(rows) as T[] };
    },
  });
  return {
    ...wrap(sql),
    async transaction<T>(fn: (tx: SqlClient) => Promise<T>): Promise<T> {
      return (await sql.begin((tx) => fn(wrap(tx as unknown as ReturnType<typeof postgres>)))) as T;
    },
  };
}

async function upsertUser(db: SqlClient, user: GoogleUser, now = Date.now()) {
  await db.query(
    `INSERT INTO users (id, email, created_at) VALUES ($1, $2, $3)
     ON CONFLICT (id) DO UPDATE SET email = COALESCE(EXCLUDED.email, users.email)`,
    [user.id, user.email, now],
  );
}

async function getLibraryClaimer(db: SqlClient): Promise<string | null> {
  const res = await db.query<{ user_id: string }>("SELECT user_id FROM library_claim WHERE id = 1");
  return res.rows[0]?.user_id ?? null;
}

function mapError(e: unknown): Response {
  if (e instanceof NotLiveWriter) {
    return json(
      {
        error: "not_live_writer",
        message: e.message,
        ...(e.sotLabel ? { sot_label: e.sotLabel } : {}),
        ...(e.sotSince != null ? { sot_since: e.sotSince } : {}),
      },
      403,
    );
  }
  if (e instanceof MissingBlobsError) {
    return json({ error: "missing_blobs", message: e.message, missing_hashes: e.missingHashes }, 400);
  }
  if (e instanceof NotFound) return json({ error: "not_found", message: e.message }, 404);
  if (e instanceof Error && e.name === "Busy") return json({ error: "busy", message: e.message }, 409);
  if (e instanceof NeedsSync || (e instanceof Error && e.name === "NeedsSync")) {
    return json({ error: "needs_sync", message: e instanceof Error ? e.message : "needs sync" }, 409);
  }
  if (e instanceof BadRequest) return json({ error: "bad_request", message: e.message }, 400);
  console.error(e);
  return json({ error: "internal", message: e instanceof Error ? e.message : "error" }, 500);
}

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const url = new URL(request.url);
    const path = url.pathname;
    const sql = sqlClient(env);
    const db = createSqlRunner(sql);
    const ink = new R2BlobStore(env.INK);
    const googleClientIds = splitCsv(env.GOOGLE_CLIENT_IDS);
    const deviceTokens = splitCsv(env.DEVICE_TOKENS);

    const finish = (res: Response) => {
      ctx.waitUntil(sql.end({ timeout: 2 }).catch(() => {}));
      return res;
    };

    try {
      if (request.method === "GET" && (path === "/" || path === "/handoff")) {
        return finish(
          new Response(handoffHtml(googleClientIds[0] || ""), {
            headers: { "content-type": "text/html; charset=utf-8", "cache-control": "no-store" },
          }),
        );
      }
      if (request.method === "GET" && path === "/healthz") {
        return finish(json({ ok: true, schema_version: SCHEMA_VERSION, door: "worker" }));
      }
      if (request.method === "POST" && path === "/auth/google") {
        const body = (await request.json()) as { id_token?: unknown };
        const idToken = typeof body.id_token === "string" ? body.id_token.trim() : "";
        if (!idToken) return finish(json({ error: "bad_request", message: "id_token is required" }, 400));
        const user = await verifyGoogleIdToken(idToken, googleClientIds);
        if (!user) return finish(json({ error: "unauthorized", message: "invalid Google ID token" }, 401));
        await upsertUser(db, user);
        const issued = await issueAccessToken(user, env.SESSION_SECRET);
        return finish(json({ user: { id: user.id, email: user.email }, ...issued, token_type: "Bearer", claim: null }));
      }

      const needsAuth = path.startsWith("/sync/") || path.startsWith("/web/") || path === "/auth/claim";
      let principal: Principal | undefined;
      if (needsAuth) {
        const claimedBy = await getLibraryClaimer(db);
        const p = await resolveBearer(request.headers.get("authorization") ?? undefined, {
          sessionSecret: env.SESSION_SECRET,
          deviceTokens,
          googleClientIds,
          libraryClaimed: claimedBy !== null,
          rejectDeviceTokensAfterClaim: true,
        });
        if (!p) return finish(json({ error: "unauthorized" }, 401));
        principal = p;
        if (path.startsWith("/sync/") && path !== "/sync/diag") {
          const clientSchema = Number(request.headers.get(SCHEMA_HEADER));
          if (clientSchema !== SCHEMA_VERSION) {
            return finish(
              json({ error: "schema_mismatch", server_schema: SCHEMA_VERSION, client_schema: clientSchema || null }, 409),
            );
          }
        }
      }

      const uid = principal?.kind === "google" ? principal.user.id : null;
      const scope = uid ? ({ kind: "user", userId: uid } as const) : null;

      if (request.method === "POST" && path === "/sync/diag") {
        try {
          if (uid && Number(request.headers.get("content-length") || 0) <= SYNC_DIAG_MAX_BYTES) {
            const raw = await request.arrayBuffer();
            if (raw.byteLength <= SYNC_DIAG_MAX_BYTES) {
              const row = parseSyncDiagBody(JSON.parse(new TextDecoder().decode(raw)), uid, "worker");
              if (row) await insertSyncDiag(db, row);
            }
          }
        } catch (e) {
          console.warn("sync/diag write failed", e);
        }
        return finish(json({ ok: true }));
      }

      if (request.method === "POST" && path === "/sync/claim-writer") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const body = (await request.json()) as {
          device_id?: unknown;
          device_label?: unknown;
          synced_rev?: unknown;
          page_order?: unknown;
          page_order_rev?: unknown;
        };
        const deviceId = typeof body.device_id === "string" ? body.device_id.trim() : "";
        const deviceLabel = typeof body.device_label === "string" ? body.device_label.trim() : "";
        const syncedRev =
          typeof body.synced_rev === "number" && Number.isFinite(body.synced_rev) ? body.synced_rev : undefined;
        const pageOrder = typeof body.page_order === "number" ? body.page_order : undefined;
        const pageOrderRev =
          typeof body.page_order_rev === "number" && Number.isFinite(body.page_order_rev)
            ? body.page_order_rev
            : undefined;
        return finish(
          json({
            ok: true,
            ...(await claimWriter(db, uid, deviceId, deviceLabel, { syncedRev, pageOrder, pageOrderRev })),
          }),
        );
      }

      if (request.method === "POST" && path === "/sync/prepare-transfer") {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const body = (await request.json()) as {
          device_id?: unknown;
          device_label?: unknown;
          held_logs?: unknown;
        };
        const deviceId = typeof body.device_id === "string" ? body.device_id.trim() : "";
        const deviceLabel = typeof body.device_label === "string" ? body.device_label.trim() : "";
        const held = parseHeldLogs(body.held_logs);
        const sealed = await prepareSeal(db, ink, scope, deviceId, deviceLabel, held);
        return finish(json({ ok: true, ...sealed.status, backup: sealed.backup, reconcile: sealed.reconcile }));
      }

      const blobMatch = /^\/sync\/blob\/([0-9a-f]{64})$/i.exec(path);
      if (blobMatch && request.method === "PUT") {
        const hash = blobMatch[1].toLowerCase();
        if (!SHA256.test(hash)) return finish(json({ error: "bad_request", message: "bad hash" }, 400));
        const deviceId = (url.searchParams.get("device_id") || "").trim();
        await assertCanPush(db, scope ?? { kind: "unowned" }, deviceId);
        const declared = (request.headers.get("content-length") || "").trim();
        const length = Number(declared);
        if (!declared || !Number.isInteger(length) || length < 1 || length > 256 * 1024 * 1024) {
          return finish(json({ error: "bad_request", message: "Content-Length is required" }, 400));
        }
        const headerHash = (request.headers.get("x-content-sha256") || hash).trim().toLowerCase();
        if (headerHash !== hash) {
          return finish(json({ error: "bad_request", message: `blob ${hash} does not match its sha256` }, 400));
        }
        if (!request.body) return finish(json({ error: "bad_request", message: "blob body required" }, 400));
        try {
          await ink.putStream(hash, request.body, length);
        } catch (e) {
          if (e instanceof Error && /sha256|checksum|digest/i.test(e.message)) {
            return finish(json({ error: "bad_request", message: `blob ${hash} does not match its sha256` }, 400));
          }
          throw e;
        }
        const stored = await ink.size(hash);
        if (stored !== length) {
          return finish(json({ error: "bad_request", message: `blob ${hash} does not match its sha256` }, 400));
        }
        return finish(json({ ok: true, hash, bytes: length }));
      }
      if (blobMatch && (request.method === "GET" || request.method === "HEAD")) {
        const hash = blobMatch[1].toLowerCase();
        if (request.method === "HEAD") {
          const sz = await ink.size(hash);
          if (sz === null) return finish(json({ error: "not_found", message: `blob ${hash}` }, 404));
          return finish(
            new Response(null, {
              status: 200,
              headers: {
                "content-type": "application/octet-stream",
                "content-length": String(sz),
                "x-zetteldraw-ink-hash": hash,
                "cache-control": "no-store",
              },
            }),
          );
        }
        const opened = await ink.open(hash);
        if (!opened) return finish(json({ error: "not_found", message: `blob ${hash}` }, 404));
        return finish(
          new Response(opened.body, {
            headers: {
              "content-type": "application/octet-stream",
              "content-length": String(opened.size),
              "x-zetteldraw-ink-hash": hash,
              "cache-control": "no-store",
            },
          }),
        );
      }

      if (request.method === "POST" && path === "/sync/push") {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const body = (await request.json()) as PushBody;
        if (body.schema_version !== SCHEMA_VERSION) {
          return finish(json({ error: "bad_request", message: "schema_version mismatch" }, 400));
        }
        const results = await push(db, ink, body, scope);
        return finish(json({ schema_version: SCHEMA_VERSION, results }));
      }

      if (request.method === "GET" && path === "/sync/pull") {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const since = Number(url.searchParams.get("since") ?? 0);
        const limit = Math.min(500, Math.max(1, Number(url.searchParams.get("limit") ?? 200)));
        return finish(json(await pull(db, ink, SCHEMA_VERSION, since, limit, scope)));
      }

      if (request.method === "GET" && path === "/sync/log-heads") {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(json({ logs: await logHeads(db, scope) }));
      }

      if (request.method === "GET" && path === "/web/session") {
        return finish(
          json({
            ok: true,
            schema_version: SCHEMA_VERSION,
            auth:
              principal?.kind === "google"
                ? { kind: "google", user: { id: principal.user.id, email: principal.user.email } }
                : { kind: "device" },
          }),
        );
      }

      if (request.method === "GET" && path === "/web/notebooks") {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(json({ notebooks: await listNotebooks(db, scope, ink) }));
      }

      const pagesMatch = path.match(/^\/web\/notebooks\/([^/]+)\/pages$/);
      if (request.method === "GET" && pagesMatch) {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(
          json({
            notebook_id: pagesMatch[1],
            pages: await listPages(db, pagesMatch[1], scope, ink, url.searchParams.get("links") !== "0"),
            ink_url: `/web/notebooks/${pagesMatch[1]}/ink`,
          }),
        );
      }

      const inkMatch = path.match(/^\/web\/notebooks\/([^/]+)\/ink$/);
      if ((request.method === "GET" || request.method === "HEAD") && inkMatch) {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const hash = await notebookInkHash(db, inkMatch[1], scope);
        const etag = `"${hash}"`;
        const headers = new Headers({
          "content-type": "application/octet-stream",
          "cache-control": "private, max-age=60",
          etag,
        });
        if (request.headers.get("if-none-match") === etag) return finish(new Response(null, { status: 304, headers }));
        if (request.method === "HEAD") {
          const bytes = await ink.size(hash);
          if (bytes === null) return finish(json({ error: "not_found", message: "ink log blob missing" }, 404));
          headers.set("content-length", String(bytes));
          return finish(new Response(null, { status: 200, headers }));
        }
        const opened = await ink.open(hash);
        if (!opened) return finish(json({ error: "not_found", message: "ink log blob missing" }, 404));
        headers.set("content-length", String(opened.size));
        return finish(new Response(opened.body, { status: 200, headers }));
      }

      const placeMatch = path.match(/^\/web\/pages\/([^/]+)\/place$/);
      if (request.method === "GET" && placeMatch) {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(json(await placeOfPage(db, placeMatch[1], scope, ink)));
      }

      if (request.method === "GET" && path === "/web/backup-status") {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(json(await backupStatus(db, ink, scope)));
      }

      if (request.method === "GET" && path === "/web/writer") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(json(await getWriterStatus(db, uid)));
      }

      if (request.method === "POST" && path === "/web/writer/hand-off") {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const body = (await request.json().catch(() => ({}))) as { target?: unknown };
        const target = body.target === "device" ? "device" : "cloud";
        const backup = await backupStatus(db, ink, scope);
        return finish(json(await handOff(db, scope.userId, backup.ready_for_device_restore, { target })));
      }

      if (request.method === "POST" && path === "/web/writer/lost-device") {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const backup = await backupStatus(db, ink, scope);
        return finish(json(await ackLostDevice(db, scope.userId, backup.ready_for_device_restore)));
      }

      if (request.method === "POST" && path === "/web/writer/cancel") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(json(await cancelHandOff(db, uid, true)));
      }

      if (request.method === "POST" && path === "/web/writer/hand-back") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(json(await handBack(db, uid, true)));
      }

      if (request.method === "POST" && path === "/web/writer/discard-page-edits") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(json(await discardPageEdits(db, uid)));
      }

      const pageWrite = path.match(/^\/web\/pages\/([^/]+)\/(delete|undo|reorder|move)$/);
      if (request.method === "POST" && pageWrite) {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const [, pageId, action] = pageWrite;
        if (action === "delete") {
          const body = (await request.json().catch(() => ({}))) as { notebook_id?: unknown };
          if (typeof body.notebook_id !== "string") {
            return finish(json({ error: "bad_request", message: "notebook_id is required" }, 400));
          }
          return finish(json(await deletePage(db, ink, scope, pageId, Date.now(), body.notebook_id)));
        }
        if (action === "undo") return finish(json(await undoDelete(db, ink, scope, pageId)));
        if (action === "move") {
          const body = (await request.json().catch(() => ({}))) as {
            notebook_id?: unknown;
            before_id?: unknown;
            source_notebook_id?: unknown;
          };
          if (typeof body.notebook_id !== "string") {
            return finish(json({ error: "bad_request", message: "notebook_id is required" }, 400));
          }
          if (typeof body.source_notebook_id !== "string") {
            return finish(json({ error: "bad_request", message: "source_notebook_id is required" }, 400));
          }
          if (body.before_id !== null && body.before_id !== undefined && typeof body.before_id !== "string") {
            return finish(json({ error: "bad_request", message: "before_id must be a page id or null" }, 400));
          }
          return finish(
            json(
              await movePage(
                db,
                ink,
                scope,
                pageId,
                body.notebook_id,
                body.before_id ?? null,
                Date.now(),
                body.source_notebook_id,
              ),
            ),
          );
        }
        const body = (await request.json().catch(() => ({}))) as { after_id?: unknown; notebook_id?: unknown };
        if (typeof body.notebook_id !== "string") {
          return finish(json({ error: "bad_request", message: "notebook_id is required" }, 400));
        }
        if (body.after_id !== null && body.after_id !== undefined && typeof body.after_id !== "string") {
          return finish(json({ error: "bad_request", message: "after_id must be a page id or null" }, 400));
        }
        return finish(json(await reorderPage(db, ink, scope, pageId, body.after_id ?? null, Date.now(), body.notebook_id)));
      }

      const nbWrite = path.match(/^\/web\/notebooks\/([^/]+)\/place$/);
      if (request.method === "POST" && nbWrite) {
        if (!scope) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const [, nbId] = nbWrite;
        const body = (await request.json().catch(() => ({}))) as { parent_id?: unknown; before_id?: unknown };
        if (body.parent_id !== null && body.parent_id !== undefined && typeof body.parent_id !== "string") {
          return finish(json({ error: "bad_request", message: "parent_id must be a notebook id or null" }, 400));
        }
        if (body.before_id !== null && body.before_id !== undefined && typeof body.before_id !== "string") {
          return finish(json({ error: "bad_request", message: "before_id must be a notebook id or null" }, 400));
        }
        return finish(json(await placeNotebook(db, scope, nbId, body.parent_id ?? null, body.before_id ?? null)));
      }

      return finish(new Response("not found", { status: 404, headers: { "cache-control": "no-store" } }));
    } catch (e) {
      return finish(mapError(e));
    }
  },
} satisfies ExportedHandler<Env>;

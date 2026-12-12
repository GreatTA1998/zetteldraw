import postgres from "postgres";
import {
  issueAccessToken,
  resolveBearer,
  verifyGoogleIdToken,
  type Principal,
} from "./auth";
import { backupStatus } from "./backup";
import { deletePage, NotFound, reorderPage, undoDelete } from "./structure";
import { handoffHtml } from "./handoff-page";
import { R2InkStore, SHA256 } from "./ink";
import {
  BadRequest,
  logHeads,
  pullMeta,
  pushMeta,
  reconcilePrepareLiveLogs,
  tombstoneUnreadableLiveLogs,
  type HeldLiveLog,
  type PushBody,
} from "./sync-meta";
import {
  SCHEMA_VERSION,
  NotLiveWriter,
  ackLostDevice,
  assertCanPush,
  dropPreparedOnEdit,
  cancelHandOff,
  claimWriter,
  ensureCloudWriter,
  getLibraryClaimer,
  getWriterStatus,
  handBack,
  handOff,
  prepareTransfer,
  upsertUser,
} from "./writer";
import { insertSyncDiag, parseSyncDiagBody, SYNC_DIAG_MAX_BYTES } from "./sync-diag";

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

function text(message: string, status: number): Response {
  return new Response(message, { status, headers: { "cache-control": "no-store" } });
}

function splitCsv(s: string): string[] {
  return s.split(",").map((x) => x.trim()).filter(Boolean);
}

function sqlClient(env: Env) {
  return postgres(env.HYPERDRIVE.connectionString, { prepare: false, max: 4 });
}

function userId(p: Principal | undefined): string | null {
  return p?.kind === "google" ? p.user.id : null;
}

async function readJson(req: Request): Promise<unknown> {
  return req.json();
}

/** Optional Prepare SoT list from tip v255+. Null = older tip (tombstone unreadable only). */
function parseHeldLogs(raw: unknown): HeldLiveLog[] | null {
  if (raw == null) return null;
  if (!Array.isArray(raw)) throw new BadRequest("held_logs must be an array");
  return raw.map((row, i) => {
    if (!row || typeof row !== "object") throw new BadRequest(`held_logs[${i}] must be an object`);
    const id = typeof (row as { id?: unknown }).id === "string" ? (row as { id: string }).id.trim() : "";
    const ink_hash =
      typeof (row as { ink_hash?: unknown }).ink_hash === "string"
        ? (row as { ink_hash: string }).ink_hash.trim()
        : "";
    const ink_bytes = (row as { ink_bytes?: unknown }).ink_bytes;
    return typeof ink_bytes === "number" && ink_bytes >= 0 ? { id, ink_hash, ink_bytes } : { id, ink_hash };
  });
}

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const url = new URL(request.url);
    const path = url.pathname;
    const sql = sqlClient(env);
    const ink = new R2InkStore(env.INK);
    const googleClientIds = splitCsv(env.GOOGLE_CLIENT_IDS);
    const deviceTokens = splitCsv(env.DEVICE_TOKENS);

    const finish = async (res: Response) => {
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
        const body = (await readJson(request)) as { id_token?: unknown; claim?: unknown };
        const idToken = typeof body.id_token === "string" ? body.id_token.trim() : "";
        if (!idToken) return finish(json({ error: "bad_request", message: "id_token is required" }, 400));
        const user = await verifyGoogleIdToken(idToken, googleClientIds);
        if (!user) return finish(json({ error: "unauthorized", message: "invalid Google ID token" }, 401));
        await upsertUser(sql, user);
        const issued = await issueAccessToken(user, env.SESSION_SECRET);
        return finish(
          json({
            user: { id: user.id, email: user.email },
            ...issued,
            token_type: "Bearer",
            claim: null,
          }),
        );
      }

      const needsAuth =
        path.startsWith("/sync/") || path.startsWith("/web/") || path === "/auth/claim";
      let principal: Principal | undefined;
      if (needsAuth) {
        const claimedBy = await getLibraryClaimer(sql);
        const p = await resolveBearer(request.headers.get("authorization") ?? undefined, {
          sessionSecret: env.SESSION_SECRET,
          deviceTokens,
          googleClientIds,
          libraryClaimed: claimedBy !== null,
          rejectDeviceTokensAfterClaim: true,
        });
        if (!p) return finish(json({ error: "unauthorized" }, 401));
        principal = p;
        // /sync/diag stays schema-agnostic so restore hangs still report.
        if (path.startsWith("/sync/") && path !== "/sync/diag") {
          const clientSchema = Number(request.headers.get(SCHEMA_HEADER));
          if (clientSchema !== SCHEMA_VERSION) {
            return finish(
              json(
                {
                  error: "schema_mismatch",
                  server_schema: SCHEMA_VERSION,
                  client_schema: clientSchema || null,
                },
                409,
              ),
            );
          }
        }
      }

      const uid = userId(principal);

      // Best-effort client restore/sync breadcrumbs. Never fail the caller.
      if (request.method === "POST" && path === "/sync/diag") {
        try {
          if (!uid) return finish(json({ ok: true }));
          const len = Number(request.headers.get("content-length") || 0);
          if (len > SYNC_DIAG_MAX_BYTES) return finish(json({ ok: true }));
          const raw = await request.arrayBuffer();
          if (raw.byteLength > SYNC_DIAG_MAX_BYTES) return finish(json({ ok: true }));
          const body = JSON.parse(new TextDecoder().decode(raw)) as unknown;
          const row = parseSyncDiagBody(body, uid);
          if (row) await insertSyncDiag(sql, row);
        } catch (e) {
          console.warn("sync/diag write failed", e);
        }
        return finish(json({ ok: true }));
      }

      if (request.method === "POST" && path === "/sync/claim-writer") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const body = (await readJson(request)) as { device_id?: unknown; device_label?: unknown };
        const deviceId = typeof body.device_id === "string" ? body.device_id.trim() : "";
        const deviceLabel = typeof body.device_label === "string" ? body.device_label.trim() : "";
        if (!deviceId) return finish(json({ error: "bad_request", message: "device_id is required" }, 400));
        await ensureCloudWriter(sql);
        const result = await claimWriter(sql, uid, deviceId, deviceLabel);
        return finish(json({ ok: true, ...result }));
      }

      if (request.method === "POST" && path === "/sync/prepare-transfer") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const body = (await readJson(request)) as {
          device_id?: unknown;
          device_label?: unknown;
          held_logs?: unknown;
        };
        const deviceId = typeof body.device_id === "string" ? body.device_id.trim() : "";
        const deviceLabel = typeof body.device_label === "string" ? body.device_label.trim() : "";
        if (!deviceId) return finish(json({ error: "bad_request", message: "device_id is required" }, 400));
        try {
          const held = parseHeldLogs(body.held_logs);
          // Boox SoT: drop cloud live Ready rows whose bytes are gone, or fully
          // align to held_logs when the tip sends them. Cloud rows the device
          // does not hold must never block Prepare.
          const reconcile = held
            ? await reconcilePrepareLiveLogs(sql, ink, { kind: "user", userId: uid }, held)
            : {
                held: 0,
                aligned: 0,
                tombstoned: await tombstoneUnreadableLiveLogs(sql, ink, { kind: "user", userId: uid }),
              };
          const backup = await backupStatus(sql, ink, uid);
          if (!backup.ready_for_device_restore) {
            const missing = backup.missing.length;
            throw new BadRequest(
              missing > 0
                ? `Cloud backup not ready (${missing} ink file(s) still missing). Keep Wi‑Fi on and try Prepare transfer again.`
                : backup.boards_with_ink > 0
                  ? "Uncovered page blob(s) remain — run Prepare transfer again after Ready logs cover them."
                  : "Cloud backup not ready. Wait until notebooks are in the cloud, then Prepare transfer again.",
            );
          }
          const status = await prepareTransfer(sql, uid, deviceId, deviceLabel, true);
          return finish(json({ ok: true, ...status, backup, reconcile }));
        } catch (e) {
          if (e instanceof NotLiveWriter) {
            return finish(json({ error: "not_live_writer", message: e.message }, 403));
          }
          return finish(json({ error: "bad_request", message: e instanceof Error ? e.message : "failed" }, 400));
        }
      }

      const blobMatch = /^\/sync\/blob\/([0-9a-f]{64})$/i.exec(path);
      if (blobMatch && request.method === "PUT") {
        const hash = blobMatch[1].toLowerCase();
        if (!SHA256.test(hash)) return finish(json({ error: "bad_request", message: "bad hash" }, 400));
        const deviceId = (url.searchParams.get("device_id") || "").trim();
        await assertCanPush(sql, uid, deviceId);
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
          const message = e instanceof Error ? e.message : "blob rejected";
          if (/sha256|checksum|digest/i.test(message)) {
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
        if (!(await ink.has(hash))) return finish(json({ error: "not_found", message: `blob ${hash}` }, 404));
        if (request.method === "HEAD") {
          return finish(
            new Response(null, {
              status: 200,
              headers: {
                "content-type": "application/octet-stream",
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
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const body = (await readJson(request)) as PushBody;
        if (body.schema_version !== SCHEMA_VERSION) {
          return finish(json({ error: "bad_request", message: "schema_version mismatch" }, 400));
        }
        await assertCanPush(sql, uid, body.device_id || "");
        const pushed = await pushMeta(sql, ink, body, { kind: "user", userId: uid }, true);
        if (pushed.mutated) await dropPreparedOnEdit(sql, uid, body.device_id || "");
        return finish(json({ schema_version: SCHEMA_VERSION, results: pushed.results }));
      }

      if (request.method === "GET" && path === "/sync/pull") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const since = Number(url.searchParams.get("since") ?? 0);
        // Client may ask for 200; pullMeta caps rows/bytes for Boox 256MB heap.
        const limit = Math.min(500, Math.max(1, Number(url.searchParams.get("limit") ?? 200)));
        try {
          return finish(
            json(await pullMeta(sql, ink, SCHEMA_VERSION, since, limit, { kind: "user", userId: uid })),
          );
        } catch (e) {
          return finish(json({ error: "bad_request", message: e instanceof Error ? e.message : "pull failed" }, 400));
        }
      }

      if (request.method === "GET" && path === "/sync/log-heads") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(json({ logs: await logHeads(sql, { kind: "user", userId: uid }) }));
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

      if (request.method === "GET" && path === "/web/backup-status") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        return finish(json(await backupStatus(sql, ink, uid)));
      }

      if (request.method === "GET" && path === "/web/writer") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        await ensureCloudWriter(sql);
        const backup = await backupStatus(sql, ink, uid);
        return finish(json(await getWriterStatus(sql, uid, backup.ready_for_device_restore)));
      }

      if (request.method === "POST" && path === "/web/writer/hand-off") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        await ensureCloudWriter(sql);
        const backup = await backupStatus(sql, ink, uid);
        try {
          return finish(json(await handOff(sql, uid, backup.ready_for_device_restore)));
        } catch (e) {
          return finish(json({ error: "bad_request", message: e instanceof Error ? e.message : "failed" }, 400));
        }
      }
      if (request.method === "POST" && path === "/web/writer/lost-device") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const backup = await backupStatus(sql, ink, uid);
        try {
          return finish(json(await ackLostDevice(sql, uid, backup.ready_for_device_restore)));
        } catch (e) {
          return finish(json({ error: "bad_request", message: e instanceof Error ? e.message : "failed" }, 400));
        }
      }
      if (request.method === "POST" && path === "/web/writer/cancel") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        await ensureCloudWriter(sql);
        const backup = await backupStatus(sql, ink, uid);
        try {
          return finish(json(await cancelHandOff(sql, uid, backup.ready_for_device_restore)));
        } catch (e) {
          return finish(json({ error: "bad_request", message: e instanceof Error ? e.message : "failed" }, 400));
        }
      }
      if (request.method === "POST" && path === "/web/writer/hand-back") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        await ensureCloudWriter(sql);
        const backup = await backupStatus(sql, ink, uid);
        try {
          return finish(json(await handBack(sql, uid, backup.ready_for_device_restore)));
        } catch (e) {
          return finish(json({ error: "bad_request", message: e instanceof Error ? e.message : "failed" }, 400));
        }
      }

      const pageWrite = path.match(/^\/web\/pages\/([^/]+)\/(delete|undo|reorder)$/);
      if (request.method === "POST" && pageWrite) {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        await ensureCloudWriter(sql);
        const pageId = pageWrite[1];
        const action = pageWrite[2];
        try {
          if (action === "delete") return finish(json(await deletePage(sql, ink, uid, pageId)));
          if (action === "undo") return finish(json(await undoDelete(sql, ink, uid, pageId)));
          const body = (await readJson(request).catch(() => ({}))) as { after_id?: unknown };
          const after = body.after_id;
          if (after !== null && after !== undefined && typeof after !== "string") {
            return finish(json({ error: "bad_request", message: "after_id must be a page id or null" }, 400));
          }
          return finish(json(await reorderPage(sql, ink, uid, pageId, typeof after === "string" ? after : null)));
        } catch (e) {
          if (e instanceof NotLiveWriter) return finish(json({ error: "not_live_writer", message: e.message }, 403));
          if (e instanceof NotFound) return finish(json({ error: "not_found", message: e.message }, 404));
          return finish(json({ error: "bad_request", message: e instanceof Error ? e.message : "failed" }, 400));
        }
      }

      return finish(text("not found", 404));
    } catch (e) {
      if (e instanceof NotLiveWriter) {
        return finish(json({ error: "not_live_writer", message: e.message }, 403));
      }
      console.error(e);
      return finish(json({ error: "internal", message: e instanceof Error ? e.message : "error" }, 500));
    }
  },
} satisfies ExportedHandler<Env>;

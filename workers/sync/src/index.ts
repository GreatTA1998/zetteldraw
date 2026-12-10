import postgres from "postgres";
import {
  issueAccessToken,
  resolveBearer,
  verifyGoogleIdToken,
  type Principal,
} from "./auth";
import { backupStatus } from "./backup";
import { handoffHtml } from "./handoff-page";
import { R2InkStore, SHA256, sha256Hex } from "./ink";
import { logHeads, pullMeta, pushMeta, type PushBody } from "./sync-meta";
import {
  SCHEMA_VERSION,
  NotLiveWriter,
  ackLostDevice,
  assertCanPush,
  cancelHandOff,
  claimWriter,
  getLibraryClaimer,
  getWriterStatus,
  handOff,
  prepareTransfer,
  upsertUser,
} from "./writer";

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
  return postgres(env.HYPERDRIVE.connectionString, { prepare: false, max: 5 });
}

function userId(p: Principal | undefined): string | null {
  return p?.kind === "google" ? p.user.id : null;
}

async function readJson(req: Request): Promise<unknown> {
  return req.json();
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
        if (path.startsWith("/sync/")) {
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

      if (request.method === "POST" && path === "/sync/claim-writer") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const body = (await readJson(request)) as { device_id?: unknown; device_label?: unknown };
        const deviceId = typeof body.device_id === "string" ? body.device_id.trim() : "";
        const deviceLabel = typeof body.device_label === "string" ? body.device_label.trim() : "";
        if (!deviceId) return finish(json({ error: "bad_request", message: "device_id is required" }, 400));
        const result = await claimWriter(sql, uid, deviceId, deviceLabel);
        return finish(json({ ok: true, ...result }));
      }

      if (request.method === "POST" && path === "/sync/prepare-transfer") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const body = (await readJson(request)) as { device_id?: unknown; device_label?: unknown };
        const deviceId = typeof body.device_id === "string" ? body.device_id.trim() : "";
        const deviceLabel = typeof body.device_label === "string" ? body.device_label.trim() : "";
        if (!deviceId) return finish(json({ error: "bad_request", message: "device_id is required" }, 400));
        const backup = await backupStatus(sql, ink, uid);
        try {
          const status = await prepareTransfer(sql, uid, deviceId, deviceLabel, backup.ready_for_device_restore);
          return finish(json({ ok: true, ...status }));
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
        const bytes = new Uint8Array(await request.arrayBuffer());
        if ((await sha256Hex(bytes)) !== hash) {
          return finish(json({ error: "bad_request", message: `blob ${hash} does not match its sha256` }, 400));
        }
        await ink.put(hash, bytes);
        return finish(json({ ok: true, hash, bytes: bytes.byteLength }));
      }
      if (blobMatch && request.method === "GET") {
        const hash = blobMatch[1].toLowerCase();
        if (!(await ink.has(hash))) return finish(json({ error: "not_found", message: `blob ${hash}` }, 404));
        const bytes = await ink.get(hash);
        return finish(
          new Response(bytes, {
            headers: {
              "content-type": "application/octet-stream",
              "content-length": String(bytes.byteLength),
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
        const results = await pushMeta(sql, ink, body, { kind: "user", userId: uid });
        return finish(json({ schema_version: SCHEMA_VERSION, results }));
      }

      if (request.method === "GET" && path === "/sync/pull") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
        const since = Number(url.searchParams.get("since") ?? 0);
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
        const backup = await backupStatus(sql, ink, uid);
        return finish(json(await getWriterStatus(sql, uid, backup.ready_for_device_restore)));
      }

      if (request.method === "POST" && path === "/web/writer/hand-off") {
        if (!uid) return finish(json({ error: "forbidden", message: "Google sign-in required" }, 403));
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
        const backup = await backupStatus(sql, ink, uid);
        return finish(json(await cancelHandOff(sql, uid, backup.ready_for_device_restore)));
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

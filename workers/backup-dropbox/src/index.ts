/**
 * Backup drop box: the only door from the app to the private R2 bucket that
 * holds Compact & back-up uploads (app side: sync/CloudBackup.java).
 *
 *   GET  /backup.json          -> { uploadUrl, token }  (what the app fetches at run time)
 *   PUT  /<deviceId>/<utc>/<sheetId>-<sha256>.zdl | manifest.json
 *        Authorization: Bearer <token>, x-zd-sha256: <hex of the body>
 *        -> 201 { key, sha256, size }
 *
 * Create-only: an existing key is 409, so a backup can never be overwritten.
 * R2 verifies the body against x-zd-sha256 and refuses a mismatch, so the key
 * echoed back is proof the exact bytes landed. Nothing here reads, lists or
 * deletes: a leaked token can add files to the box, never see or damage one.
 */
export interface Env {
  BACKUP: R2Bucket;
  BACKUP_TOKEN: string;
}

const NAME =
  /^[0-9a-f-]{36}\/[0-9]{8}T[0-9]{6}Z\/([0-9a-f-]{36}-[0-9a-f]{64}\.zdl|manifest\.json)$/;
const SHA256 = /^[0-9a-f]{64}$/;
const MAX_BYTES = 256 * 1024 * 1024;

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    if (request.method === "GET" && url.pathname === "/backup.json") {
      return json({ uploadUrl: `${url.origin}/`, token: env.BACKUP_TOKEN });
    }
    if (request.method !== "PUT") {
      return text(405, "PUT only");
    }
    if (!sameSecret(request.headers.get("authorization") ?? "", `Bearer ${env.BACKUP_TOKEN}`)) {
      return text(401, "bad token");
    }
    const name = url.pathname.slice(1);
    const sha256 = request.headers.get("x-zd-sha256") ?? "";
    const length = Number(request.headers.get("content-length"));
    if (!NAME.test(name)) {
      return text(400, "name must be <deviceId>/<utc>/<sheetId>-<sha256>.zdl or manifest.json");
    }
    if (!SHA256.test(sha256) || !(length > 0 && length <= MAX_BYTES) || request.body === null) {
      return text(400, "need x-zd-sha256 and a body of 1..256 MiB");
    }
    if (await env.BACKUP.head(name)) {
      return text(409, "exists");
    }
    let stored: R2Object;
    try {
      stored = await env.BACKUP.put(name, request.body, {
        sha256,
        httpMetadata: { contentType: request.headers.get("content-type") ?? "application/octet-stream" },
      });
    } catch (e) {
      return text(400, `rejected: ${e instanceof Error ? e.message : String(e)}`);
    }
    return json({ key: stored.key, sha256: hex(stored.checksums.sha256), size: stored.size }, 201);
  },
} satisfies ExportedHandler<Env>;

function sameSecret(a: string, b: string): boolean {
  const enc = new TextEncoder();
  const x = enc.encode(a);
  const y = enc.encode(b);
  return x.byteLength === y.byteLength && crypto.subtle.timingSafeEqual(x, y);
}

function hex(buffer: ArrayBuffer | undefined): string {
  return buffer ? [...new Uint8Array(buffer)].map((b) => b.toString(16).padStart(2, "0")).join("") : "";
}

function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { "content-type": "application/json", "cache-control": "no-store" },
  });
}

function text(status: number, message: string): Response {
  return new Response(message, { status, headers: { "cache-control": "no-store" } });
}

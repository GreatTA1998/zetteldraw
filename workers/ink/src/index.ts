/**
 * Private ink door for sync: content-addressed Ready .zdl blobs.
 *
 *   HEAD|GET|PUT /ink/<sha256>
 *   Authorization: Bearer <INK_TOKEN>
 *
 * PUT is create-or-idempotent (same sha body → 204 if already present).
 * No list/delete. Sync server is the only client.
 */
export interface Env {
  INK: R2Bucket;
  INK_TOKEN: string;
}

const SHA256 = /^[0-9a-f]{64}$/;
const MAX_BYTES = 256 * 1024 * 1024;

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    if (!sameSecret(request.headers.get("authorization") ?? "", `Bearer ${env.INK_TOKEN}`)) {
      return text(401, "bad token");
    }
    const url = new URL(request.url);
    const m = /^\/ink\/([0-9a-f]{64})$/.exec(url.pathname);
    if (!m) {
      return text(404, "not found");
    }
    const hash = m[1];
    const key = `ink/${hash}`;
    if (request.method === "HEAD" || request.method === "GET") {
      const obj = await env.INK.get(key);
      if (!obj) {
        return text(404, "missing");
      }
      if (request.method === "HEAD") {
        return new Response(null, {
          status: 200,
          headers: {
            "content-length": String(obj.size),
            "content-type": "application/octet-stream",
            "cache-control": "no-store",
            etag: obj.httpEtag,
          },
        });
      }
      return new Response(obj.body, {
        status: 200,
        headers: {
          "content-type": "application/octet-stream",
          "cache-control": "no-store",
          etag: obj.httpEtag,
        },
      });
    }
    if (request.method !== "PUT") {
      return text(405, "HEAD GET PUT only");
    }
    const length = Number(request.headers.get("content-length"));
    if (!(length > 0 && length <= MAX_BYTES) || request.body === null) {
      return text(400, "need a body of 1..256 MiB");
    }
    if (await env.INK.head(key)) {
      return text(204, "");
    }
    try {
      await env.INK.put(key, request.body, {
        sha256: hash,
        httpMetadata: { contentType: "application/octet-stream" },
      });
    } catch (e) {
      return text(400, `rejected: ${e instanceof Error ? e.message : String(e)}`);
    }
    return text(201, "created");
  },
} satisfies ExportedHandler<Env>;

function sameSecret(a: string, b: string): boolean {
  const enc = new TextEncoder();
  const x = enc.encode(a);
  const y = enc.encode(b);
  return x.byteLength === y.byteLength && crypto.subtle.timingSafeEqual(x, y);
}

function text(status: number, message: string): Response {
  return new Response(message, { status, headers: { "cache-control": "no-store" } });
}

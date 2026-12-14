/** Token-gated publish into the tip bucket. GET /apk and /aab are not this path. */

const KEYS = new Set(["zetteldraw.apk", "release.json", "web-apk.ts", "closed-testing-unsigned.aab"]);
const VERSIONED_AAB = /^closed-testing\/zetteldraw-v\d+-unsigned\.aab$/;
const MAX_BYTES = 64 * 1024 * 1024;

export async function tipPut(
  request: Request,
  env: { TIP: R2Bucket; TIP_TOKEN?: string },
): Promise<Response | null> {
  if (request.method !== "PUT") return null;
  const key = new URL(request.url).pathname.replace(/^\/+/, "");
  if (!KEYS.has(key) && !VERSIONED_AAB.test(key)) return null;
  const presented = request.headers.get("authorization") ?? "";
  if (!env.TIP_TOKEN || !sameSecret(presented, `Bearer ${env.TIP_TOKEN}`)) {
    return text(401, "bad token");
  }
  const length = Number(request.headers.get("content-length"));
  if (!(length > 0 && length <= MAX_BYTES) || request.body === null) return text(400, "need a body of 1..64 MiB");
  const contentType = request.headers.get("content-type") ??
    (key.endsWith(".json") ? "application/json"
      : key.endsWith(".ts") ? "text/plain; charset=utf-8"
        : key.endsWith(".aab") ? "application/octet-stream"
          : "application/vnd.android.package-archive");
  const stored = await env.TIP.put(key, request.body, {
    httpMetadata: {
      contentType,
      contentDisposition: request.headers.get("content-disposition") ?? undefined,
      cacheControl: key === "release.json" ? "no-store" : "public, max-age=60",
    },
    customMetadata: {
      "zetteldraw-release": request.headers.get("x-zetteldraw-release") ?? "",
      sha256: request.headers.get("x-zd-sha256") ?? "",
    },
  });
  return Response.json({ key: stored.key, size: stored.size }, {
    status: 201,
    headers: { "cache-control": "no-store" },
  });
}

function sameSecret(a: string, b: string): boolean {
  const enc = new TextEncoder();
  const x = enc.encode(a);
  const y = enc.encode(b);
  return x.byteLength === y.byteLength && crypto.subtle.timingSafeEqual(x, y);
}

function text(status: number, message: string): Response {
  return new Response(message, { status, headers: { "cache-control": "no-store" } });
}

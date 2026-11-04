/**
 * Tip APK door: public GET for the tip binary + release.json (what /apk
 * mirrors first), token-gated PUT so agents can publish without a GitHub PAT.
 *
 *   GET|HEAD /zetteldraw.apk | /release.json | /web-apk.ts
 *   PUT      same keys — Authorization: Bearer <TIP_TOKEN>
 *
 * `web-apk.ts` is what the Render web build curls over the stock
 * `web/src/lib/apk.ts` (same trick the old Supabase tip used).
 *
 * Intended production host: https://tip.zetteldraw.com (after DNS cutover).
 * Until then: https://zetteldraw-tip.eltonlin1998.workers.dev
 */
export interface Env {
  TIP: R2Bucket;
  TIP_TOKEN: string;
}

const KEYS = new Set(["zetteldraw.apk", "release.json", "web-apk.ts"]);
const MAX_BYTES = 64 * 1024 * 1024;

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    const key = url.pathname.replace(/^\/+/, "");
    if (!KEYS.has(key)) {
      return text(404, "not found");
    }

    if (request.method === "GET" || request.method === "HEAD") {
      const object = await env.TIP.get(key);
      if (object === null) {
        return text(404, "not found");
      }
      const headers = new Headers();
      object.writeHttpMetadata(headers);
      headers.set("etag", object.httpEtag);
      headers.set("cache-control", key === "release.json" ? "no-store" : "public, max-age=60");
      if (key === "zetteldraw.apk") {
        headers.set("content-type", "application/vnd.android.package-archive");
      }
      if (key === "web-apk.ts") {
        headers.set("content-type", "text/plain; charset=utf-8");
      }
      if (request.method === "HEAD") {
        headers.set("content-length", String(object.size));
        return new Response(null, { status: 200, headers });
      }
      return new Response(object.body, { status: 200, headers });
    }

    if (request.method !== "PUT") {
      return text(405, "GET or PUT only");
    }
    if (!sameSecret(request.headers.get("authorization") ?? "", `Bearer ${env.TIP_TOKEN}`)) {
      return text(401, "bad token");
    }
    const length = Number(request.headers.get("content-length"));
    if (!(length > 0 && length <= MAX_BYTES) || request.body === null) {
      return text(400, "need a body of 1..64 MiB");
    }
    const contentType =
      request.headers.get("content-type") ??
      (key.endsWith(".json")
        ? "application/json"
        : key.endsWith(".ts")
          ? "text/plain; charset=utf-8"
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
    return json({ key: stored.key, size: stored.size }, 201);
  },
} satisfies ExportedHandler<Env>;

function sameSecret(a: string, b: string): boolean {
  const enc = new TextEncoder();
  const x = enc.encode(a);
  const y = enc.encode(b);
  return x.byteLength === y.byteLength && crypto.subtle.timingSafeEqual(x, y);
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

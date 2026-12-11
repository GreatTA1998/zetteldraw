/**
 * Tip APK door: public GET for the tip binary + release.json, token-gated PUT.
 * Also hosts Play closed-testing unsigned AABs (versioned + always-latest /aab).
 *
 * Paths:
 *   GET|HEAD /zetteldraw.apk | /release.json | /web-apk.ts
 *   GET|HEAD /apk | /apk/zetteldraw.apk  (aliases for edge route on zetteldraw.com)
 *   GET|HEAD /aab | /closed-testing-unsigned.aab  (always-latest unsigned Play AAB)
 *   GET|HEAD /closed-testing/zetteldraw-vN-unsigned.aab
 *   PUT      tip keys + AAB keys — Authorization: Bearer <TIP_TOKEN>
 *
 * workers.dev is always warm; after GoDaddy→Cloudflare NS cutover, route
 * zetteldraw.com/apk* hits this Worker and never wakes Render.
 */
export interface Env {
  TIP: R2Bucket;
  TIP_TOKEN: string;
}

const KEYS = new Set([
  "zetteldraw.apk",
  "release.json",
  "web-apk.ts",
  "closed-testing-unsigned.aab",
]);
const CLOSED_TESTING_AAB = /^closed-testing\/zetteldraw-v\d+-unsigned\.aab$/;
const MAX_BYTES = 64 * 1024 * 1024;

function objectKey(pathname: string): string | null {
  const trimmed = pathname.replace(/\/+$/, "") || "/";
  const bare = trimmed.replace(/^\/+/, "");
  if (KEYS.has(bare) || CLOSED_TESTING_AAB.test(bare)) return bare;
  if (trimmed === "/apk" || trimmed === "/apk/zetteldraw.apk") return "zetteldraw.apk";
  if (trimmed === "/aab") return "closed-testing-unsigned.aab";
  return null;
}

function isAabKey(key: string): boolean {
  return key === "closed-testing-unsigned.aab" || CLOSED_TESTING_AAB.test(key);
}

async function releaseTag(env: Env): Promise<string> {
  const meta = await env.TIP.get("release.json");
  if (!meta) return "";
  try {
    const body = JSON.parse(await meta.text()) as { tag?: unknown };
    return typeof body.tag === "string" ? body.tag.trim() : "";
  } catch {
    return "";
  }
}

export default {
  async fetch(request: Request, env: Env): Promise<Response> {
    const url = new URL(request.url);
    const key = objectKey(url.pathname);
    if (!key) return text(404, "not found");

    if (request.method === "GET" || request.method === "HEAD") {
      const object = await env.TIP.get(key);
      if (object === null) return text(404, "not found");
      const headers = new Headers();
      object.writeHttpMetadata(headers);
      headers.set("etag", object.httpEtag);
      headers.set("cache-control", key === "release.json" ? "no-store" : "public, max-age=60");
      if (key === "zetteldraw.apk") {
        headers.set("content-type", "application/vnd.android.package-archive");
        const fromMeta = object.customMetadata?.["zetteldraw-release"]?.trim() || "";
        const tag = fromMeta || (await releaseTag(env));
        if (tag) headers.set("x-zetteldraw-release", tag);
        headers.set("x-zetteldraw-tip", "r2");
      }
      if (key === "web-apk.ts") headers.set("content-type", "text/plain; charset=utf-8");
      if (isAabKey(key)) {
        headers.set("content-type", "application/octet-stream");
        const tag = object.customMetadata?.["zetteldraw-release"]?.trim() || "";
        if (tag) headers.set("x-zetteldraw-release", tag);
        headers.set("x-zetteldraw-aab", "r2");
      }
      if (request.method === "HEAD") {
        headers.set("content-length", String(object.size));
        return new Response(null, { status: 200, headers });
      }
      return new Response(object.body, { status: 200, headers });
    }

    if (request.method !== "PUT") return text(405, "GET or PUT only");
    // Publish only writes canonical object keys, never /apk or /aab aliases.
    const putKey = url.pathname.replace(/^\/+/, "");
    if (!KEYS.has(putKey) && !CLOSED_TESTING_AAB.test(putKey)) return text(404, "not found");
    if (!sameSecret(request.headers.get("authorization") ?? "", `Bearer ${env.TIP_TOKEN}`)) {
      return text(401, "bad token");
    }
    const length = Number(request.headers.get("content-length"));
    if (!(length > 0 && length <= MAX_BYTES) || request.body === null) {
      return text(400, "need a body of 1..64 MiB");
    }
    const contentType =
      request.headers.get("content-type") ??
      (putKey.endsWith(".json")
        ? "application/json"
        : putKey.endsWith(".ts")
          ? "text/plain; charset=utf-8"
          : putKey.endsWith(".aab")
            ? "application/octet-stream"
            : "application/vnd.android.package-archive");
    const stored = await env.TIP.put(putKey, request.body, {
      httpMetadata: {
        contentType,
        contentDisposition: request.headers.get("content-disposition") ?? undefined,
        cacheControl: putKey === "release.json" ? "no-store" : "public, max-age=60",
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

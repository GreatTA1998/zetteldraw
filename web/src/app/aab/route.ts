/** Always-latest unsigned Play closed-testing AAB. Does not touch /apk. */
const TIP_BASE = (
  process.env.TIP_BASE_URL ??
  process.env.ZD_APK_MIRROR_BASE ??
  "https://zetteldraw-tip.eltonlin1998.workers.dev"
).replace(/\/$/, "");
const UPSTREAM = `${TIP_BASE}/aab`;

export const dynamic = "force-dynamic";

async function proxy(method: "GET" | "HEAD"): Promise<Response> {
  try {
    const upstream = await fetch(UPSTREAM, {
      method,
      cache: "no-store",
      headers: { "user-agent": "zetteldraw-web" },
    });
    if (!upstream.ok || (method === "GET" && !upstream.body)) {
      throw new Error(`aab upstream ${upstream.status}`);
    }
    const headers = new Headers({
      "content-type": "application/octet-stream",
      "content-disposition": 'attachment; filename="zetteldraw-closed-testing-unsigned.aab"',
      "cache-control": "no-store",
      "x-zetteldraw-aab": "r2",
    });
    const tag = upstream.headers.get("x-zetteldraw-release")?.trim();
    if (tag) headers.set("x-zetteldraw-release", tag);
    const length = upstream.headers.get("content-length");
    if (length) headers.set("content-length", length);
    if (method === "HEAD") return new Response(null, { status: 200, headers });
    return new Response(upstream.body, { status: 200, headers });
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    return new Response(`The Zetteldraw AAB is unavailable right now (${message}).\n`, {
      status: 502,
      headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" },
    });
  }
}

export const GET = () => proxy("GET");
export const HEAD = () => proxy("HEAD");

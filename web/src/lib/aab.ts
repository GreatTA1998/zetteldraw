/**
 * Always-latest unsigned Play closed-testing AAB.
 * Proxies tip R2 `/aab` — never touches tip APK / `/apk` / release.json.
 */
const TIP_BASE = (
  process.env.TIP_BASE_URL ??
  process.env.ZD_APK_MIRROR_BASE ??
  "https://zetteldraw-tip.eltonlin1998.workers.dev"
).replace(/\/$/, "");

const UPSTREAM = `${TIP_BASE}/aab`;

function aabHeaders(upstream: Headers): Headers {
  const headers = new Headers({
    "content-type": "application/octet-stream",
    "content-disposition": 'attachment; filename="zetteldraw-closed-testing-unsigned.aab"',
    "cache-control": "no-store",
    "x-zetteldraw-aab": "r2",
  });
  const tag = upstream.get("x-zetteldraw-release")?.trim();
  if (tag) headers.set("x-zetteldraw-release", tag);
  const length = upstream.get("content-length");
  if (length) headers.set("content-length", length);
  return headers;
}

function unavailable(error: unknown): Response {
  const message = error instanceof Error ? error.message : String(error);
  return new Response(`The Zetteldraw AAB is unavailable right now (${message}).\n`, {
    status: 502,
    headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" },
  });
}

export async function aabGet(): Promise<Response> {
  try {
    const upstream = await fetch(UPSTREAM, {
      headers: { "user-agent": "zetteldraw-web" },
      cache: "no-store",
    });
    if (!upstream.ok || !upstream.body) throw new Error(`aab upstream ${upstream.status}`);
    return new Response(upstream.body, { status: 200, headers: aabHeaders(upstream.headers) });
  } catch (error) {
    return unavailable(error);
  }
}

export async function aabHead(): Promise<Response> {
  try {
    const upstream = await fetch(UPSTREAM, {
      method: "HEAD",
      headers: { "user-agent": "zetteldraw-web" },
      cache: "no-store",
    });
    if (!upstream.ok) throw new Error(`aab head ${upstream.status}`);
    return new Response(null, { status: 200, headers: aabHeaders(upstream.headers) });
  } catch (error) {
    return unavailable(error);
  }
}

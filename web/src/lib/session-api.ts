/** Sign-in cookie. The door and next dev both call this. next dev's upstream is ZD_SERVER_URL. */

const COOKIE = "zd_token";
const MAX_AGE = 60 * 60 * 24 * 30;
export const BOOX_WEB_CLIENT_ID =
  "569157136940-m8s278j4qdpu1cuo93hkunvu41b588mv.apps.googleusercontent.com";
export type Upstream = (path: string, init?: RequestInit) => Promise<Response>;

export async function sessionResponse(request: Request, upstream: Upstream): Promise<Response> {
  const site = request.headers.get("sec-fetch-site");
  if (request.method !== "GET" && request.method !== "HEAD" && site != null && site !== "same-origin" && site !== "none") {
    return json({ error: "forbidden", message: "Cross-site write refused." }, 403);
  }
  if (request.method === "GET") return get(request, upstream);
  if (request.method === "DELETE") return json({ authenticated: false }, 200, `${COOKIE}=; Path=/; Max-Age=0`);
  if (request.method !== "POST") return json({ error: "method_not_allowed" }, 405);
  const body = (await request.json().catch(() => null)) as { id_token?: unknown } | null;
  const idToken = typeof body?.id_token === "string" ? body.id_token.trim() : "";
  if (!idToken) return json({ error: "missing_token" }, 400);
  let access: string | null = null;
  try {
    const res = await upstream("/auth/google", {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ id_token: idToken, claim: true }),
    });
    if (res.status === 401) return json({ error: "unauthorized" }, 401);
    if (!res.ok) return json({ error: "server_unreachable" }, 502);
    access = ((await res.json()) as { access_token?: string }).access_token ?? null;
  } catch {
    return json({ error: "server_unreachable" }, 502);
  }
  if (!access) return json({ error: "unauthorized" }, 401);
  const secure = request.url.startsWith("https:") || request.headers.get("x-forwarded-proto") === "https";
  return json({ authenticated: true }, 200,
    `${COOKIE}=${access}; HttpOnly; SameSite=Lax; Path=/; Max-Age=${MAX_AGE}${secure ? "; Secure" : ""}`);
}

function cookie(request: Request): string | null {
  for (const part of (request.headers.get("cookie") ?? "").split(";")) {
    const [name, ...rest] = part.trim().split("=");
    if (name === COOKIE) return rest.join("=") || null;
  }
  return null;
}

async function get(request: Request, upstream: Upstream): Promise<Response> {
  const token = cookie(request);
  if (!token) return json({ authenticated: false, shared: false, google: true });
  const status = await check(upstream, token);
  if (status === "unreachable") return json({ error: "server_unreachable" }, 502);
  return json({ authenticated: status === "ok", shared: false, google: true });
}

async function check(upstream: Upstream, token: string): Promise<"ok" | "unauthorized" | "unreachable"> {
  try {
    const res = await upstream("/web/session", {
      headers: { authorization: `Bearer ${token}` },
      signal: AbortSignal.timeout(90_000),
    });
    if (res.status === 401) return "unauthorized";
    return res.ok ? "ok" : "unreachable";
  } catch {
    return "unreachable";
  }
}

function json(body: unknown, status = 200, setCookie?: string): Response {
  const headers = new Headers({ "content-type": "application/json", "cache-control": "no-store" });
  if (setCookie) headers.set("set-cookie", setCookie);
  return new Response(JSON.stringify(body), { status, headers });
}

import type { NextRequest } from "next/server";
import { accessToken, serverUrl } from "@/lib/server-config";

/**
 * Forwards GET /api/zd/<path> to the sync server's /web/<path> with the access
 * token from the sign-in cookie. Write methods are refused — the companion is
 * strictly read-only.
 */
const SAFE_SEGMENT = /^[A-Za-z0-9._-]+$/;
// Do not forward content-length: fetch decodes br/gzip and leaves the compressed length.
const PASS_HEADERS = ["content-type", "cache-control", "etag", "retry-after"];
const UPSTREAM_TIMEOUT_MS = 90_000;
const PAGE_WRITE =
  /^(pages\/[0-9a-fA-F-]{36}\/undo|notebooks|notebooks\/(scratchpad|[0-9a-fA-F-]{36})\/(log|move|place|rename|archive|delete))$/;

type Ctx = { params: Promise<{ path: string[] }> };

function refused() {
  return Response.json(
    { error: "read_only", message: "The web companion cannot change notebooks or pages." },
    { status: 405 },
  );
}

async function forward(request: NextRequest, ctx: Ctx, method: string, body?: BodyInit) {
  const { path } = await ctx.params;
  if (path.length === 0 || !path.every((s: string) => SAFE_SEGMENT.test(s) && s !== "." && s !== "..")) {
    return Response.json({ error: "not_found" }, { status: 404 });
  }
  const token = await accessToken();
  if (!token) {
    return Response.json({ error: "unauthorized" }, { status: 401 });
  }
  const headersOut: Record<string, string> = { authorization: `Bearer ${token}` };
  const inm = request.headers.get("if-none-match");
  if (inm && (method === "GET" || method === "HEAD")) headersOut["if-none-match"] = inm;
  if (body) {
    headersOut["content-type"] = request.headers.get("content-type") || "application/json";
    for (const name of ["x-base-hash", "x-base-rev", "x-undo-page", "x-dest-notebook", "x-dest-hash", "x-dest-rev", "x-dest-bytes"]) {
      const value = request.headers.get(name);
      if (value) headersOut[name] = value;
    }
  }
  let upstream: Response;
  try {
    upstream = await fetch(`${serverUrl()}/web/${path.join("/")}${request.nextUrl.search}`, {
      method,
      headers: headersOut,
      body,
      cache: "no-store",
      signal: AbortSignal.timeout(UPSTREAM_TIMEOUT_MS),
    });
  } catch {
    return Response.json({ error: "server_unreachable" }, { status: 502 });
  }
  const headers = new Headers();
  for (const name of PASS_HEADERS) {
    const value = upstream.headers.get(name);
    if (value) headers.set(name, value);
  }
  if (upstream.status >= 500) {
    const text = await upstream.text();
    console.error(JSON.stringify({ event: "zd_upstream", status: upstream.status, path: path.join("/"), body: text.slice(0, 300) }));
    return new Response(text, { status: upstream.status, headers });
  }
  return new Response(upstream.status === 304 || method === "HEAD" ? null : upstream.body, {
    status: upstream.status,
    headers,
  });
}

async function readForward(request: NextRequest, ctx: Ctx) {
  if (request.method !== "GET" && request.method !== "HEAD") return refused();
  return forward(request, ctx, request.method);
}

export const GET = readForward;
export const HEAD = readForward;

export async function POST(request: NextRequest, ctx: Ctx) {
  const site = request.headers.get("sec-fetch-site");
  if (site != null && site !== "same-origin" && site !== "none") {
    return Response.json({ error: "forbidden", message: "Cross-site write refused." }, { status: 403 });
  }
  const { path } = await ctx.params;
  if (!PAGE_WRITE.test(path.join("/"))) return refused();
  const type = request.headers.get("content-type") || "";
  if (type.includes("application/octet-stream")) {
    return forward(request, ctx, "POST", await request.arrayBuffer());
  }
  const body = await request.text();
  return forward(request, ctx, "POST", body || "{}");
}

export function PATCH() {
  return refused();
}

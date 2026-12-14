export function syncPath(path: string): boolean {
  return path === "/healthz" || path.startsWith("/auth/") || path.startsWith("/sync/") || path.startsWith("/web/");
}

/** A present Sec-Fetch-Site on a write must be same-origin or none. */
export function crossSiteWrite(request: Request): boolean {
  if (request.method === "GET" || request.method === "HEAD" || request.method === "OPTIONS") return false;
  const site = request.headers.get("sec-fetch-site");
  return site != null && site !== "same-origin" && site !== "none";
}

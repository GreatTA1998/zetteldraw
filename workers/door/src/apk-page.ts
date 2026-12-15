/**
 * A browser that navigates to /apk gets a tiny page titled "Update Zetteldraw", so a
 * home-screen shortcut gets that label, and the page starts the same download as
 * /apk?download=1. Every other request (curl, ?download=1, Range, HEAD, no text/html in
 * Accept) is not a landing request and gets the binary.
 */
const NAME = "Update Zetteldraw";
const BINARY = "/apk?download=1";

export const APK_MANIFEST_PATH = "/apk/manifest.webmanifest";

export function wantsApkPage(request: Request): boolean {
  const url = new URL(request.url);
  return request.method === "GET" && url.pathname === "/apk" && !url.searchParams.has("download") &&
    !request.headers.has("range") && (request.headers.get("accept") ?? "").includes("text/html");
}

export function apkManifest(): Response {
  const body = { name: NAME, short_name: NAME, start_url: "/apk", scope: "/apk", display: "browser", background_color: "#ffffff", theme_color: "#ffffff", icons: [{ src: "/favicon.ico", sizes: "any", type: "image/x-icon" }] };
  return new Response(JSON.stringify(body), { headers: { "content-type": "application/manifest+json", "cache-control": "no-store" } });
}

export function apkPage(tag: string): Response {
  const version = tag.replace(/[^\w.-]/g, "_");
  const html = `<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>${NAME}</title><meta name="application-name" content="${NAME}"><meta name="apple-mobile-web-app-title" content="${NAME}"><link rel="manifest" href="${APK_MANIFEST_PATH}"><link rel="icon" href="/favicon.ico"><meta http-equiv="refresh" content="0;url=${BINARY}"></head><body style="margin:2em;font:22px/1.5 sans-serif;color:#000;background:#fff"><h1>${NAME}</h1>${version ? `<p>Version ${version}</p>` : ""}<p>The download starts by itself.</p><p><a href="${BINARY}" style="display:inline-block;padding:.5em 1em;border:3px solid #000;color:#000">Download Zetteldraw</a></p></body></html>`;
  return new Response(html, { headers: { "content-type": "text/html; charset=utf-8", "cache-control": "no-store", vary: "accept" } });
}

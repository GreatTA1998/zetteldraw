/**
 * One Worker for zetteldraw.com. Deployed as zetteldraw. Custom domains and
 * zone routes are moved separately, so a deploy of this Worker does not
 * by itself change which Worker the apex hostnames invoke.
 *
 * /apk and /aab stream from the TIP bucket with the same download headers the
 * apex returns today, except that a browser navigation to /apk gets apk-page.ts. Sync paths call the existing sync handler. Everything
 * else stays the OpenNext site, including /.
 */
import site from "../../../web/.open-next/worker.js";
import sync, { type Env as SyncEnv } from "../../sync/src/index";
import { sessionResponse } from "../../../web/src/lib/session-api";
import { APK_MANIFEST_PATH, apkManifest, apkPage, wantsApkPage } from "./apk-page";
import { crossSiteWrite, syncPath } from "./route";
import { tipPut } from "./tip-put";

export interface Env extends SyncEnv {
  TIP: R2Bucket;
  TIP_TOKEN?: string;
  ASSETS: Fetcher;
}

const APK = new Set(["/apk", "/apk/zetteldraw.apk"]);
const AAB = new Set(["/aab", "/aab/zetteldraw.aab"]);

function text(status: number, message: string): Response {
  return new Response(message, { status, headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" } });
}

async function releaseTag(tip: R2Bucket): Promise<string> {
  const meta = await tip.get("release.json");
  try {
    const tag = meta && (JSON.parse(await meta.text()) as { tag?: unknown }).tag;
    return typeof tag === "string" ? tag.trim() : "";
  } catch {
    return "";
  }
}

async function serveObject(
  request: Request,
  tip: R2Bucket,
  key: string,
  headersFor: (tag: string, size: number) => Headers,
  missing: string,
): Promise<Response> {
  if (request.method !== "GET" && request.method !== "HEAD") return text(405, "GET or HEAD only");
  const object = await tip.get(key);
  if (!object) return text(502, missing);
  const tag = object.customMetadata?.["zetteldraw-release"]?.trim() || (key === "zetteldraw.apk" ? await releaseTag(tip) : "");
  const headers = headersFor(tag, object.size);
  if (request.method === "HEAD") return new Response(null, { status: 200, headers });
  return new Response(object.body, { status: 200, headers });
}

function fileHeaders(tag: string, size: number, kind: "apk" | "aab"): Headers {
  const headers = new Headers({
    "content-type": kind === "apk" ? "application/vnd.android.package-archive" : "application/octet-stream",
    "content-disposition": kind === "apk"
      ? `attachment; filename="zetteldraw-${tag.replace(/[^\w.-]/g, "_")}.apk"`
      : 'attachment; filename="zetteldraw-closed-testing-unsigned.aab"',
    "cache-control": "no-store",
    "content-length": String(size),
  });
  if (kind === "aab") headers.set("x-zetteldraw-aab", "r2");
  if (tag) headers.set("x-zetteldraw-release", tag);
  return headers;
}

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const path = new URL(request.url).pathname;
    if (path === APK_MANIFEST_PATH) return apkManifest();
    if (wantsApkPage(request)) return apkPage(await releaseTag(env.TIP));
    if (APK.has(path)) return serveObject(request, env.TIP, "zetteldraw.apk", (tag, size) => fileHeaders(tag, size, "apk"), "The Zetteldraw APK is unavailable right now (tip object missing). Try again in a minute.\n");
    if (AAB.has(path)) return serveObject(request, env.TIP, "closed-testing-unsigned.aab", (tag, size) => fileHeaders(tag, size, "aab"), "The Zetteldraw AAB is unavailable right now (tip object missing).\n");
    const published = await tipPut(request, env);
    if (published) return published;
    if (path === "/api/session") {
      return sessionResponse(request, (upstreamPath, init) =>
        sync.fetch(new Request(new URL(upstreamPath, "https://zetteldraw.internal"), init), env, ctx));
    }
    if (syncPath(path)) {
      if (crossSiteWrite(request)) {
        return Response.json({ error: "forbidden", message: "Cross-site write refused." }, { status: 403 });
      }
      return sync.fetch(request, env, ctx);
    }
    return site.fetch(request, env, ctx);
  },
};

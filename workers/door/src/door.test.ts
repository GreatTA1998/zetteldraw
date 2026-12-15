import assert from "node:assert/strict";
import { sessionResponse } from "../../../web/src/lib/session-api.ts";
import { apkManifest, apkPage, wantsApkPage } from "./apk-page.ts";
import { crossSiteWrite, syncPath } from "./route.ts";
import { tipPut } from "./tip-put.ts";

assert.equal(syncPath("/healthz"), true);
assert.equal(syncPath("/sync/pull"), true);
assert.equal(syncPath("/web/writer"), true);
assert.equal(syncPath("/auth/google"), true);
assert.equal(syncPath("/"), false);
assert.equal(syncPath("/apk"), false);
assert.equal(syncPath("/transfer"), false);

const post = (site: string | null) =>
  new Request("https://preview.example/sync/push", {
    method: "POST",
    headers: site == null ? {} : { "sec-fetch-site": site },
  });

assert.equal(crossSiteWrite(post(null)), false);
assert.equal(crossSiteWrite(post("same-origin")), false);
assert.equal(crossSiteWrite(post("none")), false);
assert.equal(crossSiteWrite(post("cross-site")), true);
assert.equal(crossSiteWrite(new Request("https://preview.example/sync/pull", { headers: { "sec-fetch-site": "cross-site" } })), false);

const upstream = async (path: string, init?: RequestInit) => {
  const auth = new Headers(init?.headers).get("authorization");
  if (path === "/web/session") {
    return Response.json(auth === "Bearer good" ? { ok: true } : { error: "unauthorized" }, { status: auth === "Bearer good" ? 200 : 401 });
  }
  if (path === "/auth/google") {
    const body = (await new Request("https://x", init).json()) as { id_token?: string };
    if (body.id_token === "id") return Response.json({ access_token: "zd1.issued" });
    return Response.json({ error: "unauthorized" }, { status: 401 });
  }
  return new Response("no", { status: 404 });
};

const anon = await sessionResponse(new Request("https://zetteldraw.com/api/session"), upstream);
assert.deepEqual(await anon.json(), { authenticated: false, shared: false, google: true });

const authed = await sessionResponse(
  new Request("https://zetteldraw.com/api/session", { headers: { cookie: "zd_token=good" } }),
  upstream,
);
assert.deepEqual(await authed.json(), { authenticated: true, shared: false, google: true });

const signed = await sessionResponse(
  new Request("https://zetteldraw.com/api/session", {
    method: "POST",
    headers: { "content-type": "application/json", "sec-fetch-site": "same-origin" },
    body: JSON.stringify({ id_token: "id" }),
  }),
  upstream,
);
assert.equal((await signed.json()).authenticated, true);
assert.match(signed.headers.get("set-cookie") ?? "", /^zd_token=zd1\.issued; HttpOnly; SameSite=Lax; Path=\/; Max-Age=\d+; Secure$/);

const crossed = await sessionResponse(
  new Request("https://zetteldraw.com/api/session", {
    method: "POST",
    headers: { "sec-fetch-site": "cross-site", "content-type": "application/json" },
    body: "{}",
  }),
  upstream,
);
assert.equal(crossed.status, 403);

const noBucket = { TIP: null as unknown as R2Bucket };
assert.equal(await tipPut(new Request("https://zetteldraw.com/apk", { method: "PUT", body: "x" }), noBucket), null);
assert.equal(await tipPut(new Request("https://zetteldraw.com/apk"), noBucket), null);
const denied = await tipPut(new Request("https://zetteldraw.example/zetteldraw.apk", {
  method: "PUT",
  headers: { "content-length": "1" },
  body: "x",
}), noBucket);
assert.equal(denied?.status, 401);

console.log("door routing ok");

const apk = (init: RequestInit = {}, path = "/apk") => new Request("https://zetteldraw.com" + path, init);
const html = { accept: "text/html,application/xhtml+xml,*/*;q=0.8" };
assert.equal(wantsApkPage(apk({ headers: html })), true);
assert.equal(wantsApkPage(apk()), false);
assert.equal(wantsApkPage(apk({ headers: { accept: "*/*" } })), false);
assert.equal(wantsApkPage(apk({ headers: html }, "/apk?download=1")), false);
assert.equal(wantsApkPage(apk({ headers: html }, "/apk/zetteldraw.apk")), false);
assert.equal(wantsApkPage(apk({ headers: { ...html, range: "bytes=0-9" } })), false);
assert.equal(wantsApkPage(apk({ method: "HEAD", headers: html })), false);
const page = await apkPage("v284 <b>").text();
assert.match(page, /<title>Update Zetteldraw<\/title>/);
assert.match(page, /http-equiv="refresh" content="0;url=\/apk\?download=1"/);
assert.match(page, /Version v284__b_/);
const manifest = (await apkManifest().json()) as { name: string; short_name: string; start_url: string };
assert.deepEqual([manifest.name, manifest.short_name, manifest.start_url], ["Update Zetteldraw", "Update Zetteldraw", "/apk"]);

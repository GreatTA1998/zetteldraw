import assert from "node:assert/strict";
import { crossSiteWrite, syncPath } from "./route.ts";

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
console.log("door routing ok");

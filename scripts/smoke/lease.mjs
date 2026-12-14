#!/usr/bin/env node
// Throwaway cloud-lease smoke. Refuses Elton's user id before any request.
// A fresh device becomes the writer, a second device is refused, takeover
// fences the first, release clears only the matching id, and an aged
// heartbeat cannot push. Leaves the seat with no browser bound.
// Reads SESSION_SECRET or ZD_SESSION_SECRET_FILE. The token is never printed.
// Expiry ages last_seen_at only when ZD_DATABASE_URL or ZD_DATABASE_URL_FILE
// is set, and only the throwaway's cloud_live row.
import { createHmac } from "node:crypto";
import { readFileSync } from "node:fs";
import { createRequire } from "node:module";

const origin = (process.env.ZD_SMOKE_ORIGIN || "https://zetteldraw.com").replace(/\/$/, "");
const OWNER = process.env.ZD_SMOKE_USER || "staging-throwaway-gate0-20261213";
const ELTON = "107887656487385459243";
if (OWNER === ELTON) throw new Error("the smoke never signs in as Elton");
const A = "web-lease-a-smoke1";
const B = "web-lease-b-smoke1";
const TTL_MS = 3 * 60 * 1000;

function secret() {
  if (process.env.SESSION_SECRET) return process.env.SESSION_SECRET;
  const file = process.env.ZD_SESSION_SECRET_FILE;
  if (!file) throw new Error("SESSION_SECRET or ZD_SESSION_SECRET_FILE is required");
  const line = readFileSync(file, "utf8").split("\n").find((row) => row.startsWith("SESSION_SECRET="));
  if (!line) throw new Error("SESSION_SECRET missing");
  return line.slice(line.indexOf("=") + 1).trim();
}

function databaseUrl() {
  if (process.env.ZD_DATABASE_URL) return process.env.ZD_DATABASE_URL;
  const file = process.env.ZD_DATABASE_URL_FILE;
  if (!file) return "";
  const lines = readFileSync(file, "utf8").split("\n");
  const line = lines.find((row) => row.startsWith("DATABASE_URL_POOLER=")) || lines.find((row) => row.startsWith("DATABASE_URL="));
  if (!line) throw new Error("database url missing");
  return line.slice(line.indexOf("=") + 1).trim();
}

const payload = Buffer.from(JSON.stringify({ sub: OWNER, email: null, exp: Math.floor(Date.now() / 1000) + 3600 })).toString("base64url");
const token = `zd1.${payload}.${createHmac("sha256", secret()).update(payload).digest("base64url")}`;

async function api(path, body, schema) {
  const res = await fetch(origin + path, {
    method: body ? "POST" : "GET",
    headers: {
      cookie: `zd_token=${token}`,
      ...(body ? { "content-type": "application/json" } : {}),
      ...(schema ? { "x-zetteldraw-schema": "5" } : {}),
    },
    body: body && JSON.stringify(body),
  });
  const reply = await res.json().catch(() => ({}));
  return { status: res.status, reply };
}

try {
const writer = await api("/web/writer");
if (writer.status !== 200) throw new Error("writer status " + writer.status);
if (writer.reply.lease_state === "device_live") throw new Error("throwaway is a Boox writer; not taking that lease");
if (writer.reply.lease_state !== "cloud_live") throw new Error("throwaway lease is " + writer.reply.lease_state);

const first = await api("/web/writer/hand-off", { device_id: A });
if (first.status !== 200 || first.reply.cloud_device_id !== A || first.reply.cloud_seat_held !== true) {
  throw new Error("fresh browser did not become the writer");
}
const claimA = await api("/sync/claim-writer", { device_id: A, device_label: "smoke-a", synced_rev: 0 }, true);
if (claimA.status !== 200) throw new Error("holder claim " + claimA.status);
const claimB = await api("/sync/claim-writer", { device_id: B, device_label: "smoke-b", synced_rev: 0 }, true);
if (claimB.status !== 403) throw new Error("second browser was not read-only (" + claimB.status + ")");
console.log("fresh browser is the writer; second browser is refused");

const taken = await api("/web/writer/hand-off", { device_id: B });
if (taken.status !== 200 || taken.reply.cloud_device_id !== B) throw new Error("takeover did not bind the second browser");
const fenced = await api("/sync/claim-writer", { device_id: A, device_label: "smoke-a", synced_rev: 0 }, true);
if (fenced.status !== 403) throw new Error("old holder was not fenced (" + fenced.status + ")");
const claimB2 = await api("/sync/claim-writer", { device_id: B, device_label: "smoke-b", synced_rev: 0 }, true);
if (claimB2.status !== 200) throw new Error("new holder cannot write");
console.log("takeover fenced the first browser");

const wrong = await api("/web/writer/release", { device_id: A });
if (wrong.status !== 200 || wrong.reply.cloud_device_id !== B) throw new Error("release cleared a different browser");
const released = await api("/web/writer/release", { device_id: B });
if (released.status !== 200 || released.reply.cloud_device_id) throw new Error("release did not clear the holder");
console.log("release cleared only the matching browser");

const again = await api("/web/writer/hand-off", { device_id: A });
if (again.status !== 200 || again.reply.cloud_seat_held !== true) throw new Error("could not bind again for expiry");
const url = databaseUrl();
if (!url) throw new Error("ZD_DATABASE_URL or ZD_DATABASE_URL_FILE is required to age the heartbeat");
const require = createRequire(import.meta.url);
const postgres = require("../../workers/sync/node_modules/postgres");
const sql = postgres(url, { prepare: false, max: 1, ssl: "require" });
try {
  let aged;
  try {
    aged = await sql.begin(async (tx) => {
      await tx`SELECT pg_advisory_xact_lock(7144, hashtext(${OWNER}))`;
      return tx`UPDATE live_writers SET last_seen_at = ${Date.now() - TTL_MS - 1000}
        WHERE user_id = ${OWNER} AND user_id <> ${ELTON}
          AND lease_state = 'cloud_live' AND cloud_device_id = ${A}
        RETURNING user_id`;
    });
  } catch {
    throw new Error("could not age the throwaway heartbeat");
  }
  if (aged.length !== 1) throw new Error("aged " + aged.length + " rows");
  const expired = await api("/sync/claim-writer", { device_id: A, device_label: "smoke-a", synced_rev: 0 }, true);
  if (expired.status !== 403) throw new Error("expired holder could still claim (" + expired.status + ")");
  const quiet = await api("/web/writer");
  if (quiet.reply.cloud_seat_held !== false || quiet.reply.cloud_device_id !== A) throw new Error("expired seat still looks held");
  console.log("expired heartbeat cannot claim");
} finally {
  await sql.end({ timeout: 2 });
}
await api("/web/writer/release", { device_id: A });
const left = await api("/web/writer");
if (left.reply.cloud_device_id) throw new Error("smoke left a browser bound");
if (left.reply.lease_state !== "cloud_live") throw new Error("smoke changed the lease state");
console.log("lease smoke ok " + origin);
} finally {
  await api("/web/writer/release", { device_id: A }).catch(() => {});
  await api("/web/writer/release", { device_id: B }).catch(() => {});
}

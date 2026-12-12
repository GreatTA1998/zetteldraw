#!/usr/bin/env node
/**
 * Live stress for page delete and move on a 32 MB notebook.
 * Does not write Elton's Scratchpad. Needs SESSION_SECRET and DATABASE_URL_POOLER.
 *
 *   node scripts/stress-structure.mjs
 */
import { createHash, createHmac, randomUUID } from "node:crypto";
import { readFileSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { createRequire } from "node:module";
import { PAGE_WIDTH_PX, readSliceIndex } from "../shared/zdl/dist/zdl.js";
import { encodeCompact } from "../shared/zdl/test/ink-writer.ts";

const require = createRequire(import.meta.url);
const postgres = require("../workers/sync/node_modules/postgres");

const USER = "107887656487385459243";
const SCRATCH_LOG = "879af025-de31-3e36-8c0b-fc7ac9269da8";
const LARGE_NB = "a1111111-1111-4111-8111-111111111111";
const LARGE_LOG = LARGE_NB;
const DEST_NB = "a3333333-3333-4333-8333-333333333333";
const DEST_LOG = DEST_NB;
const BASE = process.env.STRESS_BASE ?? "http://127.0.0.1:8793";
const PREFIX = process.env.STRESS_PREFIX ?? "/web";

function b64url(buf) {
  return Buffer.from(buf).toString("base64").replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function token() {
  const exp = Math.floor(Date.now() / 1000) + 3600;
  const payload = b64url(JSON.stringify({ sub: USER, email: null, exp }));
  const sig = b64url(createHmac("sha256", process.env.SESSION_SECRET).update(payload).digest());
  return `zd1.${payload}.${sig}`;
}

const headers = () => ({
  authorization: `Bearer ${token()}`,
  "content-type": "application/json",
  "sec-fetch-site": "same-origin",
  "user-agent": "Mozilla/5.0",
});

async function call(method, path, body) {
  const t0 = Date.now();
  const res = await fetch(BASE + PREFIX + path, {
    method,
    headers: headers(),
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await res.text();
  let json = null;
  try { json = JSON.parse(text); } catch {}
  return { status: res.status, ms: Date.now() - t0, json, text: text.slice(0, 180) };
}

async function scratchGuard(sql) {
  const row = (await sql`select ink_hash, ink_bytes, rev from notebook_logs where id = ${SCRATCH_LOG}`)[0];
  const pages = await call("GET", "/notebooks/scratchpad/pages?links=0");
  return {
    hash: row.ink_hash,
    bytes: Number(row.ink_bytes),
    rev: Number(row.rev),
    pages: pages.json?.pages?.length ?? null,
    status: pages.status,
  };
}

function destBlob() {
  const ids = [randomUUID(), randomUUID()];
  const paper = {
    pageWidth: PAGE_WIDTH_PX,
    sliceHeight: 1407,
    slices: ids.map((id) => ({ id, height: 1407 })),
    strokes: [],
  };
  const bytes = encodeCompact(paper);
  return { bytes, hash: createHash("sha256").update(bytes).digest("hex"), ids };
}

function uniqueLarge(scratchHash) {
  const source = readFileSync("/tmp/stress-log/base.zdl");
  const hash = createHash("sha256").update(source).digest("hex");
  if (hash !== scratchHash) throw new Error("saved fixture copy is not the Scratchpad log");
  const text = source.toString("latin1");
  let out = text;
  for (const slice of readSliceIndex(source)) {
    if (text.split(slice.id).length - 1 !== 1) throw new Error("fixture page id is not unique in the log");
    out = out.split(slice.id).join(randomUUID());
  }
  const bytes = Buffer.from(out, "latin1");
  if (bytes.byteLength !== source.byteLength) throw new Error("unique fixture size changed");
  return { bytes, hash: createHash("sha256").update(bytes).digest("hex") };
}

async function ensureFixture(sql, scratch) {
  const now = Date.now();
  const dest = destBlob();
  writeFileSync("/tmp/stress-dest.zdl", dest.bytes);
  const large = uniqueLarge(scratch.hash);
  writeFileSync("/tmp/stress-large.zdl", large.bytes);
  for (const [hash, file] of [[dest.hash, "/tmp/stress-dest.zdl"], [large.hash, "/tmp/stress-large.zdl"]]) {
    const put = spawnSync("npx", ["wrangler", "r2", "object", "put", `zetteldraw-ink/ink/${hash}`, "--file", file, "--remote"], {
      cwd: new URL("../workers/sync", import.meta.url),
      encoding: "utf8",
    });
    if (put.status !== 0) throw new Error(put.stderr || put.stdout || "r2 put failed");
  }

  for (const [id, title, position] of [
    [LARGE_NB, "stress 32mb", "zzzz-stress-a"],
    [DEST_NB, "stress dest", "zzzz-stress-b"],
  ]) {
    await sql`insert into notebooks (id, title, position, created_at, updated_at, rev, parent_id, archived)
      values (${id}, ${title}, ${position}, ${now}, ${now}, nextval('sync_rev'), null, false)
      on conflict (id) do update set title = excluded.title, deleted_at = null, archived = false, updated_at = ${now}, rev = nextval('sync_rev')`;
    await sql`insert into row_owners (table_name, row_id, user_id) values ('notebooks', ${id}, ${USER}) on conflict do nothing`;
  }
  await sql`insert into notebook_logs (id, notebook_id, ink_hash, ink_bytes, slice_height, created_at, updated_at, rev)
    values (${LARGE_LOG}, ${LARGE_NB}, ${large.hash}, ${large.bytes.byteLength}, 1407, ${now}, ${now}, nextval('sync_rev'))
    on conflict (id) do update set notebook_id = ${LARGE_NB}, ink_hash = ${large.hash}, ink_bytes = ${large.bytes.byteLength}, deleted_at = null, conflict_of = null, updated_at = ${now}, rev = nextval('sync_rev')`;
  await sql`insert into notebook_logs (id, notebook_id, ink_hash, ink_bytes, slice_height, created_at, updated_at, rev)
    values (${DEST_LOG}, ${DEST_NB}, ${dest.hash}, ${dest.bytes.byteLength}, 1407, ${now}, ${now}, nextval('sync_rev'))
    on conflict (id) do update set notebook_id = ${DEST_NB}, ink_hash = ${dest.hash}, ink_bytes = ${dest.bytes.byteLength}, deleted_at = null, conflict_of = null, updated_at = ${now}, rev = nextval('sync_rev')`;
  await sql`insert into row_owners (table_name, row_id, user_id) values ('notebook_logs', ${LARGE_LOG}, ${USER}) on conflict do nothing`;
  await sql`insert into row_owners (table_name, row_id, user_id) values ('notebook_logs', ${DEST_LOG}, ${USER}) on conflict do nothing`;
  return { dest, large };
}

async function pagesOf(notebookId) {
  const res = await call("GET", `/notebooks/${notebookId}/pages?links=0`);
  if (res.status !== 200) throw new Error(`pages ${notebookId} ${res.status} ${res.text}`);
  return res.json.pages.map((p) => p.id);
}

async function restoreLogs(sql) {
  await sql`delete from page_placements where user_id = ${USER} and (home_log in (${LARGE_LOG}, ${DEST_LOG}) or log_id in (${LARGE_LOG}, ${DEST_LOG}))`;
}

async function main() {
  if (!process.env.SESSION_SECRET || !process.env.DATABASE_URL_POOLER) {
    throw new Error("SESSION_SECRET and DATABASE_URL_POOLER are required");
  }
  const sql = postgres(process.env.DATABASE_URL_POOLER, { max: 1, ssl: "require" });
  const before = await scratchGuard(sql);
  const undo = (await sql`select cloud_undo_log, cloud_undo_prev, cloud_undo_after, cloud_undo_page, cloud_undo_dest_log, cloud_undo_dest_prev, cloud_undo_dest_after, cloud_undo_nb_parent, cloud_undo_nb_position, cloud_undo_nb_after_parent, cloud_undo_nb_after_position, cloud_edit_count from live_writers where user_id = ${USER}`)[0];
  const dest = await ensureFixture(sql, before);
  const rows = [];
  try {
  await runStress(sql, before, dest, undo, rows);
  } finally {
    const after = await scratchGuard(sql);
    const scratchSame = after.hash === before.hash && after.bytes === before.bytes && (after.pages == null || after.pages === before.pages);
    if (scratchSame) {
      await sql`update live_writers set
        cloud_undo_log = ${undo.cloud_undo_log},
        cloud_undo_prev = ${undo.cloud_undo_prev},
        cloud_undo_after = ${undo.cloud_undo_after},
        cloud_undo_page = ${undo.cloud_undo_page},
        cloud_undo_dest_log = ${undo.cloud_undo_dest_log},
        cloud_undo_dest_prev = ${undo.cloud_undo_dest_prev},
        cloud_undo_dest_after = ${undo.cloud_undo_dest_after},
        cloud_undo_nb_parent = ${undo.cloud_undo_nb_parent},
        cloud_undo_nb_position = ${undo.cloud_undo_nb_position},
        cloud_undo_nb_after_parent = ${undo.cloud_undo_nb_after_parent},
        cloud_undo_nb_after_position = ${undo.cloud_undo_nb_after_position},
        cloud_edit_count = ${undo.cloud_edit_count}
        where user_id = ${USER}`;
    }
    await restoreLogs(sql);
    const failed = rows.filter((r) => !r.ok);
    console.log(JSON.stringify({ summary: {
      scratchBefore: before,
      scratchAfter: after,
      scratchSame,
      requests: rows.length,
      failed: failed.length,
      failures: failed,
      maxMs: rows.length ? Math.max(...rows.map((r) => r.ms)) : null,
    } }));
    await sql.end();
    if (!scratchSame || failed.length) throw new Error(`stress failed: ${failed.length} requests`);
  }
}

async function runStress(sql, before, dest, undo, rows) {
  void sql; void before; void dest; void undo;
  const record = (name, res) => {
    const ok = res.status >= 200 && res.status < 300;
    const row = { name, status: res.status, ms: res.ms, ok, text: ok ? undefined : res.text };
    rows.push(row);
    console.log(JSON.stringify(row));
    return res;
  };

  let large = await pagesOf(LARGE_NB);
  if (large.length < 20) throw new Error(`large notebook has ${large.length} pages`);
  const destStart = await pagesOf(DEST_NB);
  if (destStart.length < 1) throw new Error("dest notebook has no pages");

  const headsBefore = await sql`select id, ink_hash, ink_bytes from notebook_logs where id in (${LARGE_LOG}, ${DEST_LOG}) order by id`;
  await restoreLogs(sql);
  for (let i = 0; i < 200; i++) {
    large = await pagesOf(LARGE_NB);
    const destPages = await pagesOf(DEST_NB);
    const kind = i % 4;
    if (kind === 0 && large.length > 2) {
      const id = large[large.length - 1];
      record(`delete ${i + 1}`, await call("POST", `/pages/${id}/delete`, { notebook_id: LARGE_NB }));
      record(`undo ${i + 1}`, await call("POST", `/pages/${id}/undo`, {}));
    } else if (kind === 1 && large.length > 2) {
      const id = large[0];
      record(`reorder ${i + 1}`, await call("POST", `/pages/${id}/reorder`, { notebook_id: LARGE_NB, after_id: large[1] }));
    } else if (kind === 2 && large.length > 2) {
      const id = large[0];
      record(`move-out ${i + 1}`, await call("POST", `/pages/${id}/move`, { notebook_id: DEST_NB, source_notebook_id: LARGE_NB, before_id: null }));
    } else if (destPages.length > 0) {
      const id = destPages[destPages.length - 1];
      record(`move-back ${i + 1}`, await call("POST", `/pages/${id}/move`, { notebook_id: LARGE_NB, source_notebook_id: DEST_NB, before_id: null }));
    }
    const listed = await call("GET", `/notebooks/${LARGE_NB}/pages?links=0`);
    record(`list ${i + 1}`, listed);
  }
  const headsAfter = await sql`select id, ink_hash, ink_bytes from notebook_logs where id in (${LARGE_LOG}, ${DEST_LOG}) order by id`;
  const same = JSON.stringify(headsBefore) === JSON.stringify(headsAfter);
  rows.push({ name: "fixture-heads", status: same ? 200 : 500, ms: 0, ok: same, text: same ? undefined : JSON.stringify({ headsBefore, headsAfter }) });
  await restoreLogs(sql);
}

main().catch((err) => {
  console.error(String(err));
  process.exit(1);
});

#!/usr/bin/env node
/**
 * Index current live heads into log_pages and print the unclean-base report.
 * Reads R2. Writes only missing log_pages rows. Does not change notebook heads.
 *
 *   node scripts/backfill-log-pages.mjs
 */
import { createHash } from "node:crypto";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { createRequire } from "node:module";
import { readSliceIndex } from "../shared/zdl/dist/zdl.js";

const require = createRequire(import.meta.url);
const postgres = require("../workers/sync/node_modules/postgres");
const USER = "107887656487385459243";
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[1-8][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/i;
const OUT = "/tmp/log-pages-backfill";

function download(hash) {
  mkdirSync(OUT, { recursive: true });
  const file = `${OUT}/${hash}.zdl`;
  const got = spawnSync(
    "npx",
    ["wrangler", "r2", "object", "get", `zetteldraw-ink/ink/${hash}`, "--file", file, "--remote"],
    { cwd: new URL("../workers/sync", import.meta.url), encoding: "utf8" },
  );
  if (got.status !== 0) throw new Error(got.stderr || got.stdout || `r2 get ${hash}`);
  const bytes = readFileSync(file);
  const digest = createHash("sha256").update(bytes).digest("hex");
  if (digest !== hash) throw new Error(`hash mismatch ${hash}`);
  return bytes;
}

async function main() {
  if (!process.env.DATABASE_URL_POOLER) throw new Error("DATABASE_URL_POOLER is required");
  const sql = postgres(process.env.DATABASE_URL_POOLER, { max: 1, ssl: "require" });
  const heads = await sql`
    select l.id, l.notebook_id, l.ink_hash, l.ink_bytes, l.conflict_of, l.deleted_at
    from notebook_logs l
    join row_owners o on o.table_name = 'notebook_logs' and o.row_id = l.id
    where o.user_id = ${USER} and l.ink_hash is not null
    order by l.id`;
  const live = heads.filter((row) => row.deleted_at == null && row.conflict_of == null);
  const indexed = [];
  for (const head of live) {
    const existing = await sql`select page_ids from log_pages where ink_hash = ${head.ink_hash}`;
    let ids;
    if (existing[0]) ids = existing[0].page_ids.map(String);
    else {
      const bytes = download(head.ink_hash);
      ids = readSliceIndex(bytes).map((slice) => slice.id);
      await sql`insert into log_pages (ink_hash, page_ids, created_at)
        values (${head.ink_hash}, ${ids}::text[], ${Date.now()})
        on conflict (ink_hash) do nothing`;
      const again = await sql`select page_ids from log_pages where ink_hash = ${head.ink_hash}`;
      ids = again[0].page_ids.map(String);
    }
    indexed.push({ id: head.id, notebook_id: head.notebook_id, hash: head.ink_hash, bytes: Number(head.ink_bytes), ids });
  }

  const sample = indexed.find((row) => row.id === "a1111111-1111-4111-8111-111111111111") ?? indexed[0];
  let sampleMatch = null;
  if (sample) {
    const full = readSliceIndex(download(sample.hash)).map((slice) => slice.id);
    sampleMatch = full.length === sample.ids.length && full.every((id, i) => id === sample.ids[i]);
  }

  const unclean = [];
  const nonUuid = [];
  const where = new Map();
  for (const row of indexed) {
    const seen = new Set();
    let repeat = false;
    for (const id of row.ids) {
      if (!UUID.test(id)) nonUuid.push({ log: row.id, id });
      if (seen.has(id)) repeat = true;
      seen.add(id);
      const logs = where.get(id) ?? [];
      logs.push(row.id);
      where.set(id, logs);
    }
    if (repeat || row.ids.some((id) => !UUID.test(id))) unclean.push(row.id);
  }
  const shared = [...where.entries()]
    .filter(([, logs]) => new Set(logs).size > 1)
    .map(([id, logs]) => ({ id, logs: [...new Set(logs)] }));

  const cloud = await sql`
    select distinct on (v.log_id) v.log_id, v.ink_hash, v.source
    from notebook_log_versions v
    join row_owners o on o.table_name = 'notebook_logs' and o.row_id = v.log_id
    where o.user_id = ${USER}
    order by v.log_id, v.rev desc`;
  const byLog = new Map(indexed.map((row) => [row.id, row]));
  const cloudHeads = cloud
    .filter((row) => String(row.source ?? "").startsWith("cloud_") && byLog.has(row.log_id))
    .map((row) => {
      const head = byLog.get(row.log_id);
      return { log_id: row.log_id, ink_hash: head.hash, source: row.source, page_ids: head.ids };
    });

  const report = {
    liveHeads: indexed.length,
    indexed: indexed.length,
    sample: sample ? { log: sample.id, match: sampleMatch } : null,
    unclean,
    nonUuid,
    shared,
    cloudHeads,
  };
  for (const head of cloudHeads) download(head.ink_hash);
  writeFileSync("/tmp/log-pages-backfill.json", JSON.stringify(report, null, 2));
  console.log(JSON.stringify(report));
  await sql.end();
  if (sampleMatch === false) process.exit(1);
}

main().catch((err) => {
  console.error(String(err));
  process.exit(1);
});

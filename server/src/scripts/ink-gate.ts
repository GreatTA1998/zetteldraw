/**
 * Cutover gate: every ink hash Postgres references must GET through this
 * process's BlobStore, and sha256(bytes) must equal the hash.
 * Read-only. Exit 1 on the first miss or mismatch.
 */
import pg from "pg";
import { createHash } from "node:crypto";
import { inkStorageFromConfig } from "../storage.js";
import { loadConfig } from "../config.js";

const HASH_SQL = `
  SELECT ink_hash AS h FROM notebook_logs WHERE ink_hash IS NOT NULL
  UNION
  SELECT ink_hash FROM boards WHERE ink_hash IS NOT NULL
  UNION
  SELECT ink_hash FROM notebook_log_versions WHERE ink_hash IS NOT NULL
  UNION
  SELECT replaced_by_hash FROM notebook_log_versions WHERE replaced_by_hash IS NOT NULL
  UNION
  SELECT thumb_hash FROM boards WHERE thumb_hash IS NOT NULL
`;

const config = loadConfig();
const storage = inkStorageFromConfig(config);
const pool = new pg.Pool({ connectionString: config.databaseUrl, max: 1 });
const rows = await pool.query<{ h: string }>(HASH_SQL);
let bad = 0;
for (const { h } of rows.rows) {
  const hash = h.trim().toLowerCase();
  try {
    const bytes = await storage.get(hash);
    const digest = createHash("sha256").update(bytes).digest("hex");
    if (digest !== hash) {
      console.error(`mismatch ${hash} got ${digest}`);
      bad++;
    }
  } catch (err) {
    console.error(`miss ${hash} ${err instanceof Error ? err.message : err}`);
    bad++;
  }
}
await pool.end();
console.log(`checked ${rows.rows.length} hashes, bad ${bad}`);
if (bad) process.exit(1);

/**
 * Cutover gate: hashes current open, sync, web, and backup-status read must
 * GET through this process's BlobStore, and sha256(bytes) must equal the hash.
 * That set is live primary log heads, undo pointers, and any live board hash
 * that no live primary log covers. Board hashes covered by a live primary log,
 * conflict shelves, and version history are skipped.
 * Read-only. Exit 1 on a miss or a mismatch.
 */
import pg from "pg";
import { createHash } from "node:crypto";
import { inkStorageFromConfig } from "../storage.js";
import { loadConfig } from "../config.js";

const HASH_SQL = `
  SELECT ink_hash AS h FROM notebook_logs
   WHERE deleted_at IS NULL AND conflict_of IS NULL AND ink_hash IS NOT NULL
  UNION
  SELECT cloud_undo_prev FROM live_writers WHERE cloud_undo_prev IS NOT NULL
  UNION
  SELECT cloud_undo_after FROM live_writers WHERE cloud_undo_after IS NOT NULL
  UNION
  SELECT cloud_undo_dest_prev FROM live_writers WHERE cloud_undo_dest_prev IS NOT NULL
  UNION
  SELECT cloud_undo_dest_after FROM live_writers WHERE cloud_undo_dest_after IS NOT NULL
  UNION
  SELECT b.ink_hash FROM boards b
   WHERE b.deleted_at IS NULL AND b.conflict_of IS NULL AND b.ink_hash IS NOT NULL
     AND NOT EXISTS (
       SELECT 1 FROM notebook_logs l
       WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL
         AND ((b.notebook_id IS NULL AND l.notebook_id IS NULL) OR l.notebook_id = b.notebook_id)
     )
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

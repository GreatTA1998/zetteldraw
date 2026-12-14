// Seeds a benchmark database: bench-user whose Scratchpad is one log file, written as a Boox-prepared lease.
// Usage: ZD_DB=postgresql://…/zd_bench BENCH_LOG=copy.zdl SESSION_SECRET_FILE=… node bench/seed.mjs > token
// The log's bytes must already be in the sync Worker's R2 at ink/<sha256> (wrangler r2 object put --local).
import { createHash, createHmac } from "node:crypto";
import { readFileSync } from "node:fs";
import postgres from "../workers/sync/node_modules/postgres/src/index.js";

const USER = "bench-user";
const SCRATCHPAD_ID = "879af025-de31-3e36-8c0b-fc7ac9269da8";
const sql = postgres(process.env.ZD_DB);
const now = Date.now();
if (!(await sql`SELECT 1 FROM users WHERE id = ${USER}`).length) {
  const bytes = readFileSync(process.env.BENCH_LOG);
  const hash = createHash("sha256").update(bytes).digest("hex");
  const [{ rev }] = await sql`SELECT COALESCE(MAX(rev), 0)::int + 1 AS rev FROM notebook_logs`;
  await sql`INSERT INTO users (id, email, created_at) VALUES (${USER}, 'bench@local.test', ${now})`;
  await sql`INSERT INTO notebook_logs (id, notebook_id, ink_hash, ink_bytes, slice_height, created_at, updated_at, rev)
    VALUES (${SCRATCHPAD_ID}, ${null}, ${hash}, ${bytes.length}, ${bytes.readInt32BE(8)}, ${now}, ${now}, ${rev})`;
  await sql`INSERT INTO row_owners VALUES ('notebook_logs', ${SCRATCHPAD_ID}, ${USER})`;
  await sql`INSERT INTO live_writers (user_id, device_id, device_label, claimed_at, last_seen_at, lease_state, prepare_reason, prepared_rev, transfer_prepared_at)
    VALUES (${USER}, 'boox-bench-device', 'Boox (bench)', ${now}, ${now}, 'device_prepared', 'prepared', ${rev}, ${now})`;
}
await sql.end();
const payload = Buffer.from(JSON.stringify({ sub: USER, email: "bench@local.test", exp: Math.floor(now / 1000) + 30 * 86400 })).toString("base64url");
const secret = readFileSync(process.env.SESSION_SECRET_FILE, "utf8").trim();
process.stdout.write(`zd1.${payload}.${createHmac("sha256", secret).update(payload).digest("base64url")}`);

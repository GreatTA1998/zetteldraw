/** Client restore/sync diagnostics (POST /sync/diag). No ink/tokens. */

export const SYNC_DIAG_MAX_BYTES = 64 * 1024;

const PHASE_MAX = 64;
const DEVICE_MAX = 128;
const MSG_MAX = 240;
const BODY_MAX = 48 * 1024;

export interface SyncDiagRow {
  userId: string;
  deviceId: string;
  appVersion: number | null;
  launchId: number | null;
  phase: string;
  lastError: Record<string, unknown> | null;
  counts: Record<string, unknown> | null;
  bytes: number | null;
  elapsedMs: number | null;
  door: "worker";
  body: string | null;
}

type Sql = ReturnType<typeof import("postgres")>;

function clip(s: string, max: number): string {
  return s.length <= max ? s : s.slice(0, max);
}

function asInt(v: unknown): number | null {
  if (typeof v === "number" && Number.isFinite(v)) return Math.trunc(v);
  if (typeof v === "string" && /^-?\d+$/.test(v.trim())) return Number(v.trim());
  return null;
}

function asObject(v: unknown): Record<string, unknown> | null {
  if (!v || typeof v !== "object" || Array.isArray(v)) return null;
  return v as Record<string, unknown>;
}

function sanitizeError(raw: unknown): Record<string, unknown> | null {
  const o = asObject(raw);
  if (!o) return null;
  const out: Record<string, unknown> = {};
  if (typeof o.host === "string") out.host = clip(o.host, 120);
  if (typeof o.path === "string") out.path = clip(o.path, 160);
  if (typeof o.status === "number" && Number.isFinite(o.status)) out.status = Math.trunc(o.status);
  if (typeof o.hash === "string" && /^[0-9a-f]{8,64}$/i.test(o.hash)) {
    out.hash = o.hash.toLowerCase().slice(0, 64);
  }
  if (typeof o.message === "string") out.message = clip(o.message.replace(/\s+/g, " "), MSG_MAX);
  return Object.keys(out).length ? out : null;
}

function sanitizeCounts(raw: unknown): Record<string, unknown> | null {
  const o = asObject(raw);
  if (!o) return null;
  const out: Record<string, unknown> = {};
  for (const [k, v] of Object.entries(o)) {
    if (!/^[a-z_]{1,32}$/.test(k)) continue;
    const n = asInt(v);
    if (n != null && Math.abs(n) < 1_000_000_000) out[k] = n;
  }
  return Object.keys(out).length ? out : null;
}

export function parseSyncDiagBody(body: unknown, userId: string): SyncDiagRow | null {
  const o = asObject(body);
  if (!o || !userId) return null;
  const phase = typeof o.phase === "string" ? clip(o.phase.trim(), PHASE_MAX) : "";
  if (!phase) return null;
  const deviceId =
    typeof o.device_id === "string" ? clip(o.device_id.trim(), DEVICE_MAX) : "";
  const bodyRaw = typeof o.body === "string" ? o.body : null;
  return {
    userId,
    deviceId,
    appVersion: asInt(o.app_version),
    launchId: asInt(o.launch_id),
    phase,
    lastError: sanitizeError(o.last_error),
    counts: sanitizeCounts(o.counts),
    bytes: asInt(o.bytes),
    elapsedMs: asInt(o.elapsed_ms),
    door: "worker",
    body: bodyRaw == null ? null : clip(bodyRaw, BODY_MAX),
  };
}

export async function insertSyncDiag(sql: Sql, row: SyncDiagRow): Promise<void> {
  await sql.unsafe(`
    CREATE TABLE IF NOT EXISTS sync_diag (
      id           bigserial PRIMARY KEY,
      created_at   timestamptz NOT NULL DEFAULT now(),
      user_id      text NOT NULL,
      device_id    text NOT NULL DEFAULT '',
      app_version  integer,
      launch_id    integer,
      phase        text NOT NULL,
      last_error   jsonb,
      counts       jsonb,
      bytes        bigint,
      elapsed_ms   integer,
      door         text NOT NULL DEFAULT '',
      body         text
    );
    CREATE INDEX IF NOT EXISTS sync_diag_user_created ON sync_diag (user_id, created_at DESC);
    ALTER TABLE sync_diag ADD COLUMN IF NOT EXISTS body text;
  `);
  const lastError = row.lastError == null ? null : JSON.stringify(row.lastError);
  const counts = row.counts == null ? null : JSON.stringify(row.counts);
  await sql`
    INSERT INTO sync_diag
      (user_id, device_id, app_version, launch_id, phase, last_error, counts, bytes, elapsed_ms, door, body)
    VALUES
      (${row.userId}, ${row.deviceId}, ${row.appVersion}, ${row.launchId}, ${row.phase},
       ${lastError}::jsonb, ${counts}::jsonb, ${row.bytes}, ${row.elapsedMs}, ${row.door}, ${row.body})`;
  await sql`
    DELETE FROM sync_diag
    WHERE created_at < now() - interval '14 days'
       OR id IN (
         SELECT id FROM sync_diag
         WHERE device_id = ${row.deviceId}
         ORDER BY created_at DESC
         OFFSET 400
       )`;
}

import type postgres from "postgres";
import type { GoogleUser } from "./auth";

export const HANDOFF_MS = 48 * 60 * 60 * 1000;
export const SCHEMA_VERSION = 5;
export const CLOUD_DEVICE_ID = "cloud";

export class NotLiveWriter extends Error {
  constructor(message: string) {
    super(message);
    this.name = "NotLiveWriter";
  }
}

export interface WriterStatus {
  state: "live" | "cloud_live" | "handoff_open" | "none";
  device_id: string | null;
  device_label: string;
  claimed_at: number | null;
  last_seen_at: number | null;
  handoff_until: number | null;
  handoff_open: boolean;
  transfer_prepared: boolean;
  transfer_prepared_at: number | null;
  lost_device_ack: boolean;
  lost_device_ack_at: number | null;
  can_hand_off: boolean;
  can_hand_back: boolean;
  can_cancel_cloud: boolean;
  writer_kind: "device" | "cloud" | null;
  cloud_edit_count: number;
  backup_ready: boolean;
  note: string;
}

type Row = {
  user_id: string;
  device_id: string;
  device_label: string;
  claimed_at: number;
  last_seen_at: number;
  handoff_until: number | null;
  transfer_prepared_at: number | null;
  lost_device_ack_at: number | null;
  writer_kind?: string | null;
  cloud_edit_count?: number | null;
};

type Sql = ReturnType<typeof postgres>;
function num(v: unknown): number | null {
  if (v == null) return null;
  const n = typeof v === "number" ? v : Number(v);
  return Number.isFinite(n) ? n : null;
}

function kindOf(row: Row | null): "device" | "cloud" {
  return row?.writer_kind === "cloud" ? "cloud" : "device";
}

function editsOf(row: Row | null): number {
  const n = num(row?.cloud_edit_count);
  return n ?? 0;
}

async function load(sql: Sql, userId: string): Promise<Row | null> {
  const rows = await sql<Row[]>`SELECT * FROM live_writers WHERE user_id = ${userId}`;
  const row = rows[0];
  if (!row) return null;
  return {
    ...row,
    claimed_at: num(row.claimed_at) ?? 0,
    last_seen_at: num(row.last_seen_at) ?? 0,
    handoff_until: num(row.handoff_until),
    transfer_prepared_at: num(row.transfer_prepared_at),
    lost_device_ack_at: num(row.lost_device_ack_at),
    cloud_edit_count: num(row.cloud_edit_count) ?? 0,
  };
}

function handoffOpen(row: Row | null, now: number): boolean {
  return row !== null && row.handoff_until !== null && row.handoff_until > now;
}

function releaseReady(row: Row): boolean {
  return row.transfer_prepared_at != null || row.lost_device_ack_at != null;
}

function shortId(id: string): string {
  return id.length <= 8 ? id : id.slice(0, 8);
}

function statusOf(
  state: WriterStatus["state"],
  row: Row | null,
  backupReady: boolean,
  open: boolean,
  canHandOff: boolean,
  note: string,
  cloudFacing: boolean,
): WriterStatus {
  const kind = row ? kindOf(row) : null;
  return {
    state,
    device_id: cloudFacing ? CLOUD_DEVICE_ID : row?.device_id ?? null,
    device_label: cloudFacing ? "Cloud" : row ? row.device_label || shortId(row.device_id) : "",
    claimed_at: row?.claimed_at ?? null,
    last_seen_at: row?.last_seen_at ?? null,
    handoff_until: open ? row?.handoff_until ?? null : null,
    handoff_open: open,
    transfer_prepared: row?.transfer_prepared_at != null,
    transfer_prepared_at: row?.transfer_prepared_at ?? null,
    lost_device_ack: row?.lost_device_ack_at != null,
    lost_device_ack_at: row?.lost_device_ack_at ?? null,
    can_hand_off: canHandOff,
    can_hand_back: kind === "cloud" && !open,
    can_cancel_cloud: kind === "cloud" && !open && editsOf(row) === 0,
    writer_kind: kind,
    cloud_edit_count: editsOf(row),
    backup_ready: backupReady,
    note,
  };
}

let cloudWriterReady: Promise<void> | null = null;

/** Additive schema so Worker can serve cloud-live before Render migrate runs. */
export async function ensureCloudWriter(sql: Sql): Promise<void> {
  if (!cloudWriterReady) {
    cloudWriterReady = ensureCloudWriterOnce(sql).catch((err) => {
      cloudWriterReady = null;
      throw err;
    });
  }
  await cloudWriterReady;
}

async function ensureCloudWriterOnce(sql: Sql): Promise<void> {
  const cols = await sql<{ column_name: string }[]>`
    SELECT column_name FROM information_schema.columns
    WHERE table_schema = 'public' AND table_name = 'live_writers'`;
  const have = new Set(cols.map((c) => c.column_name));
  const needed = ["writer_kind", "cloud_edit_count", "cloud_undo_log", "cloud_undo_prev", "cloud_undo_after", "cloud_undo_page"];
  const ops = await sql<{ t: string | null }[]>`SELECT to_regclass('public.structure_ops')::text AS t`;
  if (needed.every((name) => have.has(name)) && ops[0]?.t) return;
  await sql.unsafe(`
    ALTER TABLE live_writers ADD COLUMN IF NOT EXISTS writer_kind text NOT NULL DEFAULT 'device';
    ALTER TABLE live_writers ADD COLUMN IF NOT EXISTS cloud_edit_count integer NOT NULL DEFAULT 0;
    ALTER TABLE live_writers ADD COLUMN IF NOT EXISTS cloud_undo_log uuid;
    ALTER TABLE live_writers ADD COLUMN IF NOT EXISTS cloud_undo_prev text;
    ALTER TABLE live_writers ADD COLUMN IF NOT EXISTS cloud_undo_after text;
    ALTER TABLE live_writers ADD COLUMN IF NOT EXISTS cloud_undo_page uuid;
    CREATE TABLE IF NOT EXISTS structure_ops (
      id uuid PRIMARY KEY,
      user_id text NOT NULL,
      kind text NOT NULL,
      page_id uuid NOT NULL,
      payload jsonb NOT NULL DEFAULT '{}'::jsonb,
      created_at bigint NOT NULL
    );
  `);
}

export async function getWriterStatus(
  sql: Sql,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  const row = await load(sql, userId);
  const open = handoffOpen(row, now);
  if (!row) {
    return statusOf("none", null, backupReady, false, false,
      "No live device yet. The first Boox that signs in and syncs becomes the live writer.", false);
  }
  if (kindOf(row) === "cloud" && open) {
    return statusOf("handoff_open", row, backupReady, true, false,
      "Hand back open. Sign in on the Boox that should become the live writer. Cloud stays the writer until that claim succeeds.", true);
  }
  if (kindOf(row) === "cloud") {
    return statusOf("cloud_live", row, backupReady, false, false,
      "Cloud is the live writer. Devices are read-only until Hand back.", true);
  }
  if (open) {
    // Older APKs freeze only when device_id differs from this device. Keep the
    // cloud id here so a hand-off that left writer_kind=device still read-only.
    return statusOf("handoff_open", row, backupReady, true, false,
      "Hand off is open. Install the app on the new device, sign in with the same Google account, and wait for sync.", true);
  }
  const prepared = row.transfer_prepared_at != null;
  const lostAck = row.lost_device_ack_at != null;
  let note: string;
  if (!backupReady) {
    note = "Cloud backup is not ready yet. On the live Boox, finish sync, then Settings → Prepare transfer.";
  } else if (prepared) {
    note = "Transfer prepared on the live Boox. Tap Hand off to make the cloud the live writer.";
  } else if (lostAck) {
    note = "Lost-device confirmed. Tap Hand off when cloud backup is ready.";
  } else {
    note = "On the live Boox: Settings → Prepare transfer. Web Hand off stays locked until that ack arrives.";
  }
  return statusOf("live", row, backupReady, false, backupReady && releaseReady(row), note, false);
}

export async function prepareTransfer(
  sql: Sql,
  userId: string,
  deviceId: string,
  deviceLabel: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  if (!deviceId || deviceId.length < 8) throw new Error("device_id is required");
  if (!backupReady) {
    throw new Error("Cloud backup is not ready. Wait until every notebook log is in the cloud, then try again.");
  }
  const row = await load(sql, userId);
  if (!row) throw new NotLiveWriter("No live writer yet. Sync this device first.");
  if (kindOf(row) === "cloud") {
    throw new NotLiveWriter("Cloud is the live writer. Hand back on the web first.");
  }
  if (handoffOpen(row, now)) throw new Error("Hand off is already open.");
  if (row.device_id !== deviceId) throw new NotLiveWriter("This device is not the live writer.");
  const label = (deviceLabel || "").slice(0, 120);
  await sql`
    UPDATE live_writers
    SET transfer_prepared_at = ${now}, last_seen_at = ${now},
        device_label = COALESCE(NULLIF(${label}, ''), device_label),
        lost_device_ack_at = NULL
    WHERE user_id = ${userId}`;
  return getWriterStatus(sql, userId, backupReady, now);
}

export async function ackLostDevice(sql: Sql, userId: string, backupReady: boolean, now = Date.now()) {
  const row = await load(sql, userId);
  if (!row) throw new Error("No live device on record.");
  if (kindOf(row) === "cloud" || handoffOpen(row, now)) throw new Error("Hand off is already open.");
  await sql`UPDATE live_writers SET lost_device_ack_at = ${now} WHERE user_id = ${userId}`;
  return getWriterStatus(sql, userId, backupReady, now);
}

export async function handOff(sql: Sql, userId: string, backupReady: boolean, now = Date.now()) {
  await sql.begin(async (tx) => {
    await tx`SELECT pg_advisory_xact_lock(7144)`;
    const status = await getWriterStatus(tx as unknown as Sql, userId, backupReady, now);
    if (status.state !== "live") {
      throw new Error(status.state === "handoff_open" || status.state === "cloud_live" ? "Hand off is already done." : "No live device to hand off from.");
    }
    if (!status.backup_ready) throw new Error("Cloud backup is not ready.");
    if (!status.transfer_prepared && !status.lost_device_ack) {
      throw new Error("Hand off stays locked until Prepare transfer (or lost-device confirm).");
    }
    await tx`
      UPDATE live_writers
      SET writer_kind = 'cloud', cloud_edit_count = 0, handoff_until = NULL, last_seen_at = ${now}
      WHERE user_id = ${userId}`;
  });
  return getWriterStatus(sql, userId, backupReady, now);
}

export async function handBack(sql: Sql, userId: string, backupReady: boolean, now = Date.now()) {
  await sql.begin(async (tx) => {
    await tx`SELECT pg_advisory_xact_lock(7144)`;
    const row = await load(tx as unknown as Sql, userId);
    if (!row || kindOf(row) !== "cloud") throw new Error("Cloud is not the live writer.");
    if (handoffOpen(row, now)) throw new Error("Hand back is already open.");
    await tx`UPDATE live_writers SET handoff_until = ${now + HANDOFF_MS} WHERE user_id = ${userId}`;
  });
  return getWriterStatus(sql, userId, backupReady, now);
}

export async function cancelHandOff(sql: Sql, userId: string, backupReady: boolean, now = Date.now()) {
  await sql.begin(async (tx) => {
    await tx`SELECT pg_advisory_xact_lock(7144)`;
    const row = await load(tx as unknown as Sql, userId);
    if (row && kindOf(row) === "cloud") {
      if (handoffOpen(row, now)) {
        await tx`UPDATE live_writers SET handoff_until = NULL WHERE user_id = ${userId}`;
      } else if (editsOf(row) === 0) {
        await tx`
          UPDATE live_writers
          SET writer_kind = 'device', handoff_until = NULL,
              transfer_prepared_at = NULL, lost_device_ack_at = NULL
          WHERE user_id = ${userId}`;
      } else {
        throw new Error("Cloud already edited pages. Hand back to a Boox instead of cancelling.");
      }
    } else {
      await tx`
        UPDATE live_writers
        SET handoff_until = NULL, transfer_prepared_at = NULL, lost_device_ack_at = NULL
        WHERE user_id = ${userId}`;
    }
  });
  return getWriterStatus(sql, userId, backupReady, now);
}

export async function claimWriter(
  sql: Sql,
  userId: string,
  deviceId: string,
  deviceLabel: string,
  now = Date.now(),
): Promise<{ claimed: boolean; status: "already" | "claimed" | "first" }> {
  if (!deviceId || deviceId.length < 8) throw new Error("device_id is required");
  const label = (deviceLabel || "").slice(0, 120);
  return await sql.begin(async (tx) => {
    await tx`SELECT pg_advisory_xact_lock(7144)`;
    const rows = await tx<Row[]>`SELECT * FROM live_writers WHERE user_id = ${userId}`;
    const raw = rows[0] ?? null;
    const row = raw
      ? { ...raw, handoff_until: num(raw.handoff_until), writer_kind: raw.writer_kind, cloud_edit_count: num(raw.cloud_edit_count) }
      : null;
    if (!row) {
      await tx`
        INSERT INTO live_writers (user_id, device_id, device_label, claimed_at, last_seen_at, handoff_until, transfer_prepared_at, lost_device_ack_at, writer_kind, cloud_edit_count)
        VALUES (${userId}, ${deviceId}, ${label}, ${now}, ${now}, NULL, NULL, NULL, 'device', 0)`;
      return { claimed: true, status: "first" as const };
    }
    const open = handoffOpen(row, now);
    if (kindOf(row) === "cloud" && !open) {
      throw new NotLiveWriter("Cloud is the live writer. On the web: Hand back, then sync this device to claim.");
    }
    if (open) {
      if (kindOf(row) !== "cloud" && row.device_id === deviceId) {
        throw new NotLiveWriter("Hand off is open. Cancel Hand off on the web to keep writing from this device.");
      }
      await tx`
        UPDATE live_writers
        SET device_id = ${deviceId}, device_label = ${label || shortId(deviceId)}, claimed_at = ${now}, last_seen_at = ${now},
            handoff_until = NULL, transfer_prepared_at = NULL, lost_device_ack_at = NULL,
            writer_kind = 'device', cloud_edit_count = 0,
            cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL
        WHERE user_id = ${userId}`;
      return { claimed: true, status: "claimed" as const };
    }
    if (row.device_id === deviceId) {
      await tx`
        UPDATE live_writers SET last_seen_at = ${now},
          device_label = COALESCE(NULLIF(${label}, ''), device_label)
        WHERE user_id = ${userId}`;
      return { claimed: true, status: "already" as const };
    }
    throw new NotLiveWriter("This device is not the live writer. Prepare transfer, then Hand off on the web.");
  });
}

export async function assertCanPush(
  sql: Sql,
  userId: string | null,
  deviceId: string,
  now = Date.now(),
): Promise<void> {
  if (!userId) return;
  await ensureCloudWriter(sql);
  const row = await load(sql, userId);
  if (!row) {
    if (!deviceId) throw new NotLiveWriter("device_id is required to become the live writer.");
    await claimWriter(sql, userId, deviceId, "", now);
    return;
  }
  if (kindOf(row) === "cloud") {
    throw new NotLiveWriter("Cloud is the live writer. Devices cannot push until a Boox claims after Hand back.");
  }
  if (handoffOpen(row, now)) {
    throw new NotLiveWriter("Hand off is open. Sign in on the new device (or cancel Hand off on the web).");
  }
  if (row.device_id !== deviceId) {
    throw new NotLiveWriter("This device is not the live writer. Prepare transfer, then Hand off on the web.");
  }
  await sql`UPDATE live_writers SET last_seen_at = ${now} WHERE user_id = ${userId}`;
}

/** A mutating device push drops the Prepare seal so Hand off cannot freeze a stale snapshot. */
export async function dropPreparedOnEdit(sql: Sql, userId: string, deviceId: string): Promise<void> {
  await sql`
    UPDATE live_writers
    SET transfer_prepared_at = NULL, lost_device_ack_at = NULL
    WHERE user_id = ${userId} AND device_id = ${deviceId}
      AND COALESCE(writer_kind, 'device') <> 'cloud'
      AND transfer_prepared_at IS NOT NULL`;
}

export async function assertCloudLive(sql: Sql, userId: string, now = Date.now()): Promise<void> {
  const row = await load(sql, userId);
  if (!row || kindOf(row) !== "cloud" || handoffOpen(row, now)) {
    throw new NotLiveWriter("Cloud is not the live writer. Hand off on the web before deleting or reordering pages.");
  }
}

export async function upsertUser(sql: Sql, user: GoogleUser, now = Date.now()) {
  await sql`
    INSERT INTO users (id, email, created_at) VALUES (${user.id}, ${user.email}, ${now})
    ON CONFLICT (id) DO UPDATE SET email = COALESCE(EXCLUDED.email, users.email)`;
}

export async function getLibraryClaimer(sql: Sql): Promise<string | null> {
  const rows = await sql<{ user_id: string }[]>`SELECT user_id FROM library_claim WHERE id = 1`;
  return rows[0]?.user_id ?? null;
}

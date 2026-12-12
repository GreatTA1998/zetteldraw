import type postgres from "postgres";
import type { GoogleUser } from "./auth";

export const HANDOFF_MS = 48 * 60 * 60 * 1000;
export const SCHEMA_VERSION = 5;

export class NotLiveWriter extends Error {
  constructor(message: string) {
    super(message);
    this.name = "NotLiveWriter";
  }
}

export interface WriterStatus {
  state: "live" | "handoff_open" | "none";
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
  backup_ready: boolean;
  note: string;
  sot_label: string;
  sot_since: number | null;
  restores: DeviceRestore[];
}

export interface DeviceRestore {
  device_id: string;
  restore_completed_at: number;
  notebooks: number;
  pages: number;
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
};

type Sql = ReturnType<typeof postgres>;

function num(v: unknown): number | null {
  if (v == null) return null;
  const n = typeof v === "number" ? v : Number(v);
  return Number.isFinite(n) ? n : null;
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

export async function getWriterStatus(
  sql: Sql,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  const row = await load(sql, userId);
  const open = handoffOpen(row, now);
  if (!row) {
    return {
      state: "none",
      device_id: null,
      device_label: "",
      claimed_at: null,
      last_seen_at: null,
      handoff_until: null,
      handoff_open: false,
      transfer_prepared: false,
      transfer_prepared_at: null,
      lost_device_ack: false,
      lost_device_ack_at: null,
      can_hand_off: false,
      backup_ready: backupReady,
      note: "No live device yet. The first Boox that signs in and syncs becomes the live writer.",
      sot_label: "",
      sot_since: null,
      restores: await listRestores(sql, userId),
    };
  }
  const prepared = row.transfer_prepared_at != null;
  const lostAck = row.lost_device_ack_at != null;
  if (open) {
    return {
      state: "handoff_open",
      device_id: row.device_id,
      device_label: row.device_label || shortId(row.device_id),
      claimed_at: row.claimed_at,
      last_seen_at: row.last_seen_at,
      handoff_until: row.handoff_until,
      handoff_open: true,
      transfer_prepared: prepared,
      transfer_prepared_at: row.transfer_prepared_at,
      lost_device_ack: lostAck,
      lost_device_ack_at: row.lost_device_ack_at,
      can_hand_off: false,
      backup_ready: backupReady,
      note: "Hand off is open. Install the app on the new device, sign in with the same Google account, and wait for sync.",
      sot_label: row.device_label || shortId(row.device_id),
      sot_since: row.claimed_at,
      restores: await listRestores(sql, userId),
    };
  }
  const canHandOff = backupReady && releaseReady(row);
  let note: string;
  if (!backupReady) {
    note = "Cloud backup is not ready yet. On the live Boox, finish sync, then Settings → Prepare transfer.";
  } else if (prepared) {
    note = "Transfer prepared on the live Boox. Tap Hand off to release the writer lease for a new device.";
  } else if (lostAck) {
    note = "Lost-device confirmed. Tap Hand off when cloud backup is ready.";
  } else {
    note = "On the live Boox: Settings → Prepare transfer. Web Hand off stays locked until that ack arrives.";
  }
  return {
    state: "live",
    device_id: row.device_id,
    device_label: row.device_label || shortId(row.device_id),
    claimed_at: row.claimed_at,
    last_seen_at: row.last_seen_at,
    handoff_until: null,
    handoff_open: false,
    transfer_prepared: prepared,
    transfer_prepared_at: row.transfer_prepared_at,
    lost_device_ack: lostAck,
    lost_device_ack_at: row.lost_device_ack_at,
    can_hand_off: canHandOff,
    backup_ready: backupReady,
    note,
    sot_label: row.device_label || shortId(row.device_id),
    sot_since: row.claimed_at,
    restores: await listRestores(sql, userId),
  };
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
  if (handoffOpen(row, now)) throw new Error("Hand off is already open.");
  await sql`UPDATE live_writers SET lost_device_ack_at = ${now} WHERE user_id = ${userId}`;
  return getWriterStatus(sql, userId, backupReady, now);
}

export async function handOff(sql: Sql, userId: string, backupReady: boolean, now = Date.now()) {
  const status = await getWriterStatus(sql, userId, backupReady, now);
  if (status.state !== "live") {
    throw new Error(status.state === "handoff_open" ? "Hand off is already open." : "No live device to hand off from.");
  }
  if (!status.backup_ready) throw new Error("Cloud backup is not ready.");
  if (!status.transfer_prepared && !status.lost_device_ack) {
    throw new Error("Hand off stays locked until Prepare transfer (or lost-device confirm).");
  }
  const until = now + HANDOFF_MS;
  await sql`UPDATE live_writers SET handoff_until = ${until} WHERE user_id = ${userId}`;
  return getWriterStatus(sql, userId, backupReady, now);
}

export async function cancelHandOff(sql: Sql, userId: string, backupReady: boolean, now = Date.now()) {
  await sql`
    UPDATE live_writers
    SET handoff_until = NULL, transfer_prepared_at = NULL, lost_device_ack_at = NULL
    WHERE user_id = ${userId}`;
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
    const row = rows[0] ?? null;
    if (!row) {
      await tx`
        INSERT INTO live_writers (user_id, device_id, device_label, claimed_at, last_seen_at, handoff_until, transfer_prepared_at, lost_device_ack_at)
        VALUES (${userId}, ${deviceId}, ${label}, ${now}, ${now}, NULL, NULL, NULL)`;
      return { claimed: true, status: "first" as const };
    }
    const open = handoffOpen(row, now);
    if (open) {
      if (row.device_id === deviceId) {
        throw new NotLiveWriter("Hand off is open. Cancel Hand off on the web to keep writing from this device.");
      }
      await tx`
        UPDATE live_writers
        SET device_id = ${deviceId}, device_label = ${label || shortId(deviceId)}, claimed_at = ${now}, last_seen_at = ${now},
            handoff_until = NULL, transfer_prepared_at = NULL, lost_device_ack_at = NULL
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

/** Google pull requires the lease, or an open/prepared hand-off, or lost-device ack. */
export async function assertCanPull(
  sql: Sql,
  userId: string | null,
  deviceId: string,
  now = Date.now(),
): Promise<void> {
  if (!userId) return;
  if (!deviceId) throw new NotLiveWriter("device_id is required to pull the library.");
  const row = await load(sql, userId);
  if (!row || row.device_id === deviceId) return;
  if (handoffOpen(row, now) || releaseReady(row)) return;
  throw new NotLiveWriter(
    "This device is not the live writer. Hand off must be prepared or open, or lost-device confirmed, before a restore pull.",
  );
}

export async function recordRestore(
  sql: Sql,
  userId: string,
  deviceId: string,
  notebooks: number,
  pages: number,
  completedAt: number,
): Promise<DeviceRestore> {
  if (!deviceId || deviceId.length < 8) throw new Error("device_id is required");
  if (!Number.isSafeInteger(notebooks) || notebooks < 0 || !Number.isSafeInteger(pages) || pages < 0) {
    throw new Error("notebooks and pages must be non-negative integers");
  }
  if (!Number.isSafeInteger(completedAt) || completedAt <= 0) throw new Error("completed_at is required");
  await sql.unsafe(`
    CREATE TABLE IF NOT EXISTS device_restores (
      user_id text NOT NULL,
      device_id text NOT NULL,
      restore_completed_at bigint NOT NULL,
      notebooks integer NOT NULL,
      pages integer NOT NULL,
      PRIMARY KEY (user_id, device_id)
    )`);
  await sql`
    INSERT INTO device_restores (user_id, device_id, restore_completed_at, notebooks, pages)
    VALUES (${userId}, ${deviceId}, ${completedAt}, ${notebooks}, ${pages})
    ON CONFLICT (user_id, device_id) DO UPDATE SET
      restore_completed_at = EXCLUDED.restore_completed_at,
      notebooks = EXCLUDED.notebooks,
      pages = EXCLUDED.pages`;
  return { device_id: deviceId, restore_completed_at: completedAt, notebooks, pages };
}

async function listRestores(sql: Sql, userId: string): Promise<DeviceRestore[]> {
  try {
    await sql.unsafe(`
      CREATE TABLE IF NOT EXISTS device_restores (
        user_id text NOT NULL,
        device_id text NOT NULL,
        restore_completed_at bigint NOT NULL,
        notebooks integer NOT NULL,
        pages integer NOT NULL,
        PRIMARY KEY (user_id, device_id)
      )`);
    return await sql<DeviceRestore[]>`
      SELECT device_id, restore_completed_at, notebooks, pages
      FROM device_restores WHERE user_id = ${userId}
      ORDER BY restore_completed_at DESC`;
  } catch {
    return [];
  }
}

export async function assertCanPush(
  sql: Sql,
  userId: string | null,
  deviceId: string,
  now = Date.now(),
): Promise<void> {
  if (!userId) return;
  const row = await load(sql, userId);
  if (!row) {
    if (!deviceId) throw new NotLiveWriter("device_id is required to become the live writer.");
    await claimWriter(sql, userId, deviceId, "", now);
    return;
  }
  if (handoffOpen(row, now)) {
    throw new NotLiveWriter("Hand off is open. Sign in on the new device (or cancel Hand off on the web).");
  }
  if (row.device_id !== deviceId) {
    throw new NotLiveWriter("This device is not the live writer. Prepare transfer, then Hand off on the web.");
  }
  await sql`UPDATE live_writers SET last_seen_at = ${now} WHERE user_id = ${userId}`;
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

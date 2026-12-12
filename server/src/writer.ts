import type pg from "pg";
import type { SyncScope } from "./sync.js";

/** How long a Hand off window stays open for a new device to claim. */
export const HANDOFF_MS = 48 * 60 * 60 * 1000;

export class NotLiveWriter extends Error {
  constructor(message: string) {
    super(message);
    this.name = "NotLiveWriter";
  }
}

export interface WriterStatus {
  /** Short verb for UI: live | handoff_open | none */
  state: "live" | "handoff_open" | "none";
  device_id: string | null;
  device_label: string;
  claimed_at: number | null;
  last_seen_at: number | null;
  handoff_until: number | null;
  handoff_open: boolean;
  /** Live Boox called Prepare transfer (final sync + release ack). */
  transfer_prepared: boolean;
  transfer_prepared_at: number | null;
  /** Web secondary path: user confirmed they no longer have the old device. */
  lost_device_ack: boolean;
  lost_device_ack_at: number | null;
  /**
   * True when web may offer Hand off: backup ready + live +
   * (Prepare transfer ack OR lost-device ack) + not already open.
   */
  can_hand_off: boolean;
  backup_ready: boolean;
  note: string;
  /** Source of truth: same as device_label / claimed_at, named for clients. */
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

interface Row {
  user_id: string;
  device_id: string;
  device_label: string;
  claimed_at: number;
  last_seen_at: number;
  handoff_until: number | null;
  transfer_prepared_at: number | null;
  lost_device_ack_at: number | null;
}

async function load(pool: pg.Pool | pg.PoolClient, userId: string): Promise<Row | null> {
  const res = await pool.query<Row>("SELECT * FROM live_writers WHERE user_id = $1", [userId]);
  return res.rows[0] ?? null;
}

function handoffOpen(row: Row | null, now: number): boolean {
  return row !== null && row.handoff_until !== null && row.handoff_until > now;
}

function releaseReady(row: Row): boolean {
  return row.transfer_prepared_at != null || row.lost_device_ack_at != null;
}

function statusOf(
  state: WriterStatus["state"],
  row: Row | null,
  backupReady: boolean,
  open: boolean,
  canHandOff: boolean,
  note: string,
): WriterStatus {
  return {
    state,
    device_id: row?.device_id ?? null,
    device_label: row ? row.device_label || shortId(row.device_id) : "",
    claimed_at: row?.claimed_at ?? null,
    last_seen_at: row?.last_seen_at ?? null,
    handoff_until: open ? row?.handoff_until ?? null : null,
    handoff_open: open,
    transfer_prepared: row?.transfer_prepared_at != null,
    transfer_prepared_at: row?.transfer_prepared_at ?? null,
    lost_device_ack: row?.lost_device_ack_at != null,
    lost_device_ack_at: row?.lost_device_ack_at ?? null,
    can_hand_off: canHandOff,
    backup_ready: backupReady,
    note,
    sot_label: row ? row.device_label || shortId(row.device_id) : "",
    sot_since: row?.claimed_at ?? null,
    restores: [],
  };
}

export async function getWriterStatus(
  pool: pg.Pool,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  const row = await load(pool, userId);
  const open = handoffOpen(row, now);
  if (!row) {
    const status = statusOf("none", null, backupReady, false, false,
      "No live device yet. First Boox that signs in and syncs becomes the live writer.");
    status.restores = await listRestores(pool, userId);
    return status;
  }
  if (open) {
    const status = statusOf("handoff_open", row, backupReady, true, false,
      "Hand off open. New device: same Google account, wait for sync. Old device blocked until cancel/claim.");
    status.restores = await listRestores(pool, userId);
    return status;
  }
  const prepared = row.transfer_prepared_at != null;
  const lostAck = row.lost_device_ack_at != null;
  const note = !backupReady
    ? "Cloud backup not ready. Live Boox: finish sync, then Settings → Prepare transfer."
    : prepared
      ? "Transfer prepared. Tap Hand off to release the writer lease."
      : lostAck
        ? "Lost-device confirmed. Tap Hand off when backup is ready."
        : "Live Boox: Settings → Prepare transfer. Web Hand off locked until that ack.";
  const status = statusOf("live", row, backupReady, false, backupReady && releaseReady(row), note);
  status.restores = await listRestores(pool, userId);
  return status;
}

/**
 * Live Boox: final sync ack. Marks transfer prepared so web Hand off can open.
 * Does not open the Hand off window itself — web Hand off (or lost-device path) does.
 */
export async function prepareTransfer(
  pool: pg.Pool,
  userId: string,
  deviceId: string,
  deviceLabel: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  if (!deviceId || deviceId.length < 8) {
    throw new Error("device_id is required");
  }
  if (!backupReady) {
    throw new Error("Cloud backup not ready. Wait until notebooks are in the cloud, then Prepare transfer again.");
  }
  const row = await load(pool, userId);
  if (!row) {
    throw new NotLiveWriter("No live writer yet. Sync this device first.");
  }
  if (handoffOpen(row, now)) {
    throw new Error("Hand off already open. Cancel on the web if you need to prepare again.");
  }
  if (row.device_id !== deviceId) {
    throw new NotLiveWriter("Not the live writer. Only the live Boox can Prepare transfer.");
  }
  const label = (deviceLabel || "").slice(0, 120);
  await pool.query(
    `UPDATE live_writers
     SET transfer_prepared_at = $2,
         last_seen_at = $2,
         device_label = COALESCE(NULLIF($3, ''), device_label),
         lost_device_ack_at = NULL
     WHERE user_id = $1`,
    [userId, now, label],
  );
  return getWriterStatus(pool, userId, backupReady, now);
}

/**
 * Web secondary path when the old Boox is gone. Higher friction than Prepare transfer.
 * Does not open Hand off by itself — user still taps Hand off after confirm.
 */
export async function ackLostDevice(
  pool: pg.Pool,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  const row = await load(pool, userId);
  if (!row) {
    throw new Error("No live device on record. Sign in on a Boox first.");
  }
  if (handoffOpen(row, now)) {
    throw new Error("Hand off already open.");
  }
  await pool.query(
    `UPDATE live_writers SET lost_device_ack_at = $2 WHERE user_id = $1`,
    [userId, now],
  );
  return getWriterStatus(pool, userId, backupReady, now);
}

/** Open a hand-off window. Requires backup ready + Prepare transfer OR lost-device ack. */
export async function handOff(
  pool: pg.Pool,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  const status = await getWriterStatus(pool, userId, backupReady, now);
  if (status.state !== "live") {
    throw new Error(status.state === "handoff_open" ? "Hand off is already open." : "No live device to hand off from.");
  }
  if (!status.backup_ready) {
    throw new Error("Cloud backup not ready. Wait until the backup banner says ready.");
  }
  if (!status.transfer_prepared && !status.lost_device_ack) {
    throw new Error("Hand off locked until Prepare transfer (or lost-device confirm).");
  }
  const until = now + HANDOFF_MS;
  await pool.query(`UPDATE live_writers SET handoff_until = $2 WHERE user_id = $1`, [userId, until]);
  return getWriterStatus(pool, userId, backupReady, now);
}

export async function cancelHandOff(pool: pg.Pool, userId: string, backupReady: boolean, now = Date.now()) {
  await pool.query(
    `UPDATE live_writers
     SET handoff_until = NULL, transfer_prepared_at = NULL, lost_device_ack_at = NULL
     WHERE user_id = $1`,
    [userId],
  );
  return getWriterStatus(pool, userId, backupReady, now);
}

/**
 * Claim (or refresh) live-writer status for this device.
 * Allowed when: no writer yet, already this device, or handoff is open.
 */
export async function claimWriter(
  pool: pg.Pool,
  userId: string,
  deviceId: string,
  deviceLabel: string,
  now = Date.now(),
): Promise<{ claimed: boolean; status: "already" | "claimed" | "first" }> {
  if (!deviceId || deviceId.length < 8) {
    throw new Error("device_id is required");
  }
  const label = (deviceLabel || "").slice(0, 120);
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    await client.query("SELECT pg_advisory_xact_lock(7144)");
    const row = await load(client, userId);
    if (!row) {
      await client.query(
        `INSERT INTO live_writers (user_id, device_id, device_label, claimed_at, last_seen_at, handoff_until, transfer_prepared_at, lost_device_ack_at)
         VALUES ($1, $2, $3, $4, $4, NULL, NULL, NULL)`,
        [userId, deviceId, label, now],
      );
      await client.query("COMMIT");
      return { claimed: true, status: "first" };
    }
    const open = handoffOpen(row, now);
    if (open) {
      if (row.device_id === deviceId) {
        await client.query("COMMIT");
        throw new NotLiveWriter(
          "Hand off is open. Cancel Hand off on the web to keep writing from this device, or finish signing in on the new device.",
        );
      }
      await client.query(
        `UPDATE live_writers
         SET device_id = $2, device_label = $3, claimed_at = $4, last_seen_at = $4,
             handoff_until = NULL, transfer_prepared_at = NULL, lost_device_ack_at = NULL
         WHERE user_id = $1`,
        [userId, deviceId, label || shortId(deviceId), now],
      );
      await client.query("COMMIT");
      return { claimed: true, status: "claimed" };
    }
    if (row.device_id === deviceId) {
      await client.query(
        `UPDATE live_writers SET last_seen_at = $2, device_label = COALESCE(NULLIF($3, ''), device_label)
         WHERE user_id = $1`,
        [userId, now, label],
      );
      await client.query("COMMIT");
      return { claimed: true, status: "already" };
    }
    await client.query("COMMIT");
    throw new NotLiveWriter(
      "This device is not the live writer. On the old Boox: Settings → Prepare transfer, then on the web: Hand off.",
    );
  } catch (err) {
    await client.query("ROLLBACK").catch(() => {});
    throw err;
  } finally {
    client.release();
  }
}

/**
 * Full library pull. A Google device that does not hold the lease may pull only
 * when Hand off is open, transfer is prepared, or lost-device is acknowledged.
 * Legacy device-token sync stays ungated.
 */
export async function assertCanPull(
  pool: pg.Pool,
  scope: SyncScope,
  deviceId: string,
  now = Date.now(),
): Promise<void> {
  if (scope.kind !== "user") return;
  if (!deviceId) {
    throw new NotLiveWriter("device_id is required to pull the library.");
  }
  const row = await load(pool, scope.userId);
  if (!row || row.device_id === deviceId) return;
  if (handoffOpen(row, now) || releaseReady(row)) return;
  throw new NotLiveWriter(
    "This device is not the live writer. Hand off must be prepared or open, or lost-device confirmed, before a restore pull.",
  );
}

export async function recordRestore(
  pool: pg.Pool,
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
  if (!Number.isSafeInteger(completedAt) || completedAt <= 0) {
    throw new Error("completed_at is required");
  }
  await pool.query(
    `INSERT INTO device_restores (user_id, device_id, restore_completed_at, notebooks, pages)
     VALUES ($1, $2, $3, $4, $5)
     ON CONFLICT (user_id, device_id) DO UPDATE SET
       restore_completed_at = EXCLUDED.restore_completed_at,
       notebooks = EXCLUDED.notebooks,
       pages = EXCLUDED.pages`,
    [userId, deviceId, completedAt, notebooks, pages],
  );
  return { device_id: deviceId, restore_completed_at: completedAt, notebooks, pages };
}

async function listRestores(pool: pg.Pool, userId: string): Promise<DeviceRestore[]> {
  try {
    const res = await pool.query<DeviceRestore>(
      `SELECT device_id, restore_completed_at, notebooks, pages
       FROM device_restores WHERE user_id = $1 ORDER BY restore_completed_at DESC`,
      [userId],
    );
    return res.rows;
  } catch {
    return [];
  }
}

/**
 * Gate for /sync/push. Pull is gated separately by assertCanPull.
 * Device-token (unowned) sync skips the lease (legacy); Google users must be the live writer.
 */
export async function assertCanPush(
  pool: pg.Pool,
  scope: SyncScope,
  deviceId: string,
  now = Date.now(),
): Promise<void> {
  if (scope.kind !== "user") {
    return;
  }
  const row = await load(pool, scope.userId);
  if (!row) {
    // First push claims — SyncEngine should call claim-writer first; allow empty-library bootstrap.
    if (!deviceId) {
      throw new NotLiveWriter("device_id is required to become the live writer.");
    }
    await claimWriter(pool, scope.userId, deviceId, "", now);
    return;
  }
  if (handoffOpen(row, now)) {
    throw new NotLiveWriter(
      "Hand off is open. Sign in on the new device so it can claim live-writer status (or cancel Hand off on the web).",
    );
  }
  if (row.device_id !== deviceId) {
    throw new NotLiveWriter(
      "This device is not the live writer. Prepare transfer on the old Boox, then Hand off on the web.",
    );
  }
  await pool.query(`UPDATE live_writers SET last_seen_at = $2 WHERE user_id = $1`, [scope.userId, now]);
}

function shortId(id: string): string {
  return id.length <= 8 ? id : id.slice(0, 8);
}

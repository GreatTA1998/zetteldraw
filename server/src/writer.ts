import type pg from "pg";
import type { SyncScope } from "./sync.js";

/** How long a Hand off window stays open for a new device to claim. */
export const HANDOFF_MS = 48 * 60 * 60 * 1000;

/** Sentinel device id reported while the cloud holds the lease (v270 freezes on mismatch). */
export const CLOUD_DEVICE_ID = "cloud";

export class NotLiveWriter extends Error {
  constructor(message: string) {
    super(message);
    this.name = "NotLiveWriter";
  }
}

export interface WriterStatus {
  /** Short verb for UI: live | cloud_live | handoff_open | none */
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
  /** Cloud is the writer and a device may be invited to reclaim. */
  can_hand_back: boolean;
  /** Cloud writer with zero structure edits — Cancel returns the lease to the last device. */
  can_cancel_cloud: boolean;
  writer_kind: "device" | "cloud" | null;
  cloud_edit_count: number;
  backup_ready: boolean;
  note: string;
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
  writer_kind?: string | null;
  cloud_edit_count?: number | null;
}

async function load(pool: pg.Pool | pg.PoolClient, userId: string): Promise<Row | null> {
  const res = await pool.query<Row>("SELECT * FROM live_writers WHERE user_id = $1", [userId]);
  return res.rows[0] ?? null;
}

function kindOf(row: Row | null): "device" | "cloud" {
  return row?.writer_kind === "cloud" ? "cloud" : "device";
}

function editsOf(row: Row | null): number {
  const n = row?.cloud_edit_count;
  return typeof n === "number" && Number.isFinite(n) ? n : 0;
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

export async function getWriterStatus(
  pool: pg.Pool,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  const row = await load(pool, userId);
  const open = handoffOpen(row, now);
  if (!row) {
    return statusOf("none", null, backupReady, false, false,
      "No live device yet. First Boox that signs in and syncs becomes the live writer.", false);
  }
  if (kindOf(row) === "cloud" && open) {
    return statusOf("handoff_open", row, backupReady, true, false,
      "Hand back open. Sign in on the Boox that should become the live writer. Cloud stays the writer until that claim succeeds.", true);
  }
  if (kindOf(row) === "cloud") {
    const cancel = editsOf(row) === 0
      ? " Cancel returns the lease to the previous Boox only while no pages have been deleted or reordered."
      : " Pages were edited on the web. Hand back to a Boox; Cancel is closed.";
    return statusOf("cloud_live", row, backupReady, false, false,
      "Cloud is the live writer. The web can delete and reorder pages. Devices are read-only until Hand back." + cancel, true);
  }
  if (open) {
    return statusOf("handoff_open", row, backupReady, true, false,
      "Hand off window is open, and the cloud is not the writer yet. Tap Hand off to make the cloud the only writer. Devices stay read-only.", false);
  }
  const prepared = row.transfer_prepared_at != null;
  const lostAck = row.lost_device_ack_at != null;
  const note = !backupReady
    ? "Cloud backup not ready. Live Boox: finish sync, then Settings → Prepare transfer."
    : prepared
      ? "Transfer prepared. Tap Hand off to make the cloud the live writer."
      : lostAck
        ? "Lost-device confirmed. Tap Hand off when backup is ready."
        : "Live Boox: Settings → Prepare transfer. Web Hand off locked until that ack.";
  return statusOf("live", row, backupReady, false, backupReady && releaseReady(row), note, false);
}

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
  if (kindOf(row) === "cloud") {
    throw new NotLiveWriter("Cloud is the live writer. Hand back on the web, then Prepare transfer.");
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
  if (kindOf(row) === "cloud" || handoffOpen(row, now)) {
    throw new Error("Hand off already open.");
  }
  await pool.query(
    `UPDATE live_writers SET lost_device_ack_at = $2 WHERE user_id = $1`,
    [userId, now],
  );
  return getWriterStatus(pool, userId, backupReady, now);
}

/** Hand the lease to the cloud. Devices cannot push or claim until Hand back. */
export async function handOff(
  pool: pg.Pool,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    await client.query("SELECT pg_advisory_xact_lock(7144)");
    const status = await getWriterStatus(client as unknown as pg.Pool, userId, backupReady, now);
    // An older Hand off only opened the claim window and left writer_kind=device.
    // Finishing that window names the cloud writer and closes the claim window.
    const finishOpenWindow = status.state === "handoff_open" && status.writer_kind !== "cloud";
    if (status.state !== "live" && !finishOpenWindow) {
      throw new Error(
        status.state === "handoff_open" || status.state === "cloud_live"
          ? "Hand off is already done."
          : "No live device to hand off from.",
      );
    }
    if (!status.backup_ready) {
      throw new Error("Cloud backup not ready. Wait until the backup banner says ready.");
    }
    if (!status.transfer_prepared && !status.lost_device_ack) {
      throw new Error("Hand off locked until Prepare transfer (or lost-device confirm).");
    }
    await client.query(
      `UPDATE live_writers
       SET writer_kind = 'cloud', cloud_edit_count = 0, handoff_until = NULL, last_seen_at = $2
       WHERE user_id = $1`,
      [userId, now],
    );
    await client.query("COMMIT");
  } catch (err) {
    await client.query("ROLLBACK").catch(() => {});
    throw err;
  } finally {
    client.release();
  }
  return getWriterStatus(pool, userId, backupReady, now);
}

/** Open the claim window so a Boox can reclaim. Cloud stays writer until claim. */
export async function handBack(
  pool: pg.Pool,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    await client.query("SELECT pg_advisory_xact_lock(7144)");
    const row = await load(client, userId);
    if (!row || kindOf(row) !== "cloud") {
      throw new Error("Cloud is not the live writer.");
    }
    if (handoffOpen(row, now)) {
      throw new Error("Hand back is already open.");
    }
    await client.query(`UPDATE live_writers SET handoff_until = $2 WHERE user_id = $1`, [
      userId,
      now + HANDOFF_MS,
    ]);
    await client.query("COMMIT");
  } catch (err) {
    await client.query("ROLLBACK").catch(() => {});
    throw err;
  } finally {
    client.release();
  }
  return getWriterStatus(pool, userId, backupReady, now);
}

export async function cancelHandOff(pool: pg.Pool, userId: string, backupReady: boolean, now = Date.now()) {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    await client.query("SELECT pg_advisory_xact_lock(7144)");
    const row = await load(client, userId);
    if (row && kindOf(row) === "cloud") {
      if (handoffOpen(row, now)) {
        await client.query(`UPDATE live_writers SET handoff_until = NULL WHERE user_id = $1`, [userId]);
      } else if (editsOf(row) === 0) {
        await client.query(
          `UPDATE live_writers
           SET writer_kind = 'device', handoff_until = NULL,
               transfer_prepared_at = NULL, lost_device_ack_at = NULL
           WHERE user_id = $1`,
          [userId],
        );
      } else {
        throw new Error("Cloud already edited pages. Hand back to a Boox instead of cancelling.");
      }
    } else {
      await client.query(
        `UPDATE live_writers
         SET handoff_until = NULL, transfer_prepared_at = NULL, lost_device_ack_at = NULL
         WHERE user_id = $1`,
        [userId],
      );
    }
    await client.query("COMMIT");
  } catch (err) {
    await client.query("ROLLBACK").catch(() => {});
    throw err;
  } finally {
    client.release();
  }
  return getWriterStatus(pool, userId, backupReady, now);
}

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
        `INSERT INTO live_writers (user_id, device_id, device_label, claimed_at, last_seen_at, handoff_until, transfer_prepared_at, lost_device_ack_at, writer_kind, cloud_edit_count)
         VALUES ($1, $2, $3, $4, $4, NULL, NULL, NULL, 'device', 0)`,
        [userId, deviceId, label, now],
      );
      await client.query("COMMIT");
      return { claimed: true, status: "first" };
    }
    const open = handoffOpen(row, now);
    if (kindOf(row) === "cloud" && !open) {
      await client.query("COMMIT");
      throw new NotLiveWriter(
        "Cloud is the live writer. On the web: Hand back, then sync this device to claim.",
      );
    }
    if (open) {
      if (kindOf(row) !== "cloud" && row.device_id === deviceId) {
        await client.query("COMMIT");
        throw new NotLiveWriter(
          "Hand off is open. Cancel Hand off on the web to keep writing from this device, or finish signing in on the new device.",
        );
      }
      await client.query(
        `UPDATE live_writers
         SET device_id = $2, device_label = $3, claimed_at = $4, last_seen_at = $4,
             handoff_until = NULL, transfer_prepared_at = NULL, lost_device_ack_at = NULL,
             writer_kind = 'device', cloud_edit_count = 0,
             cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL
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
    if (!deviceId) {
      throw new NotLiveWriter("device_id is required to become the live writer.");
    }
    await claimWriter(pool, scope.userId, deviceId, "", now);
    return;
  }
  if (kindOf(row) === "cloud") {
    throw new NotLiveWriter(
      "Cloud is the live writer. Devices cannot push until a Boox claims after Hand back.",
    );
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

/** One gate for web structure writes. Caller must already hold the writer lock inside a transaction. */
export async function assertCloudLive(
  client: pg.PoolClient,
  userId: string,
  now = Date.now(),
): Promise<Row> {
  const row = await load(client, userId);
  if (!row || kindOf(row) !== "cloud" || handoffOpen(row, now)) {
    throw new NotLiveWriter(
      "Cloud is not the live writer. Hand off on the web before deleting or reordering pages.",
    );
  }
  return row;
}

export async function bumpCloudEdits(client: pg.PoolClient, userId: string): Promise<void> {
  await client.query(
    `UPDATE live_writers SET cloud_edit_count = cloud_edit_count + 1 WHERE user_id = $1`,
    [userId],
  );
}

function shortId(id: string): string {
  return id.length <= 8 ? id : id.slice(0, 8);
}

/**
 * Explicit 5-state live-writer lease machine (I-1, I-2, I-4, I-6, I-7).
 *
 * States: NONE | device_live | device_prepared | cloud_live | handoff_open.
 * Single per-user lock: pg_advisory_xact_lock(7144, hashtext(user_id)).
 * 48h handoff_until expiry safely falls back to return_state (same device_live or cloud_live)
 * with zero data deleted and no other device having claimed.
 */

import {
  BadRequest,
  Busy,
  CLOUD_DEVICE_ID,
  currentMaxRev,
  HANDOFF_MS,
  NotLiveWriter,
  type LeaseState,
  type PrepareReason,
  type ReturnState,
  type SqlClient,
  type SqlRunner,
  type SyncScope,
} from "./types.js";

export interface LiveWriterRow {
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
  lease_state?: LeaseState | null;
  prepare_reason?: PrepareReason | null;
  prepared_rev?: number | null;
  handoff_rev?: number | null;
  return_state?: ReturnState | null;
  /** The browser engine that writes while cloud_live; null until a browser takes the lease. */
  cloud_device_id?: string | null;
  cloud_undo_log?: string | null;
  cloud_undo_prev?: string | null;
  cloud_undo_after?: string | null;
  cloud_undo_page?: string | null;
  cloud_undo_dest_log?: string | null;
  cloud_undo_dest_prev?: string | null;
  cloud_undo_dest_after?: string | null;
  cloud_undo_nb_parent?: string | null;
  cloud_undo_nb_position?: string | null;
  cloud_undo_nb_after_parent?: string | null;
  cloud_undo_nb_after_position?: string | null;
}

export interface WriterStatus {
  /** Legacy-compatible coarse state for existing UI / clients. */
  state: "live" | "cloud_live" | "handoff_open" | "none";
  /** Authoritative 5-state machine value. */
  lease_state: LeaseState | "none";
  prepare_reason: PrepareReason | null;
  prepared_rev: number | null;
  handoff_rev: number | null;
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
  cloud_device_id?: string | null;
  backup_ready: boolean;
  note: string;
}

export interface ClaimResult {
  claimed: boolean;
  status: "first" | "already" | "claimed" | "pull_required";
  handoff_rev?: number | null;
  sot_label: string;
  sot_since: number | null;
}

/** Single per-user transaction lock serializing every lease & data mutation (I-1). */
/** Bound a lock-holding transaction so a killed Worker cannot leave the lock forever. */
async function boundLockTx(tx: SqlClient): Promise<void> {
  await tx.query("SET LOCAL idle_in_transaction_session_timeout = '30s'");
  await tx.query("SET LOCAL transaction_timeout = '45s'");
}

/** One in-flight write per user. Wait briefly for the holder, then Busy. */
export async function withUserTryLock<T>(
  db: SqlRunner,
  scope: SyncScope,
  fn: (tx: SqlClient) => Promise<T>,
): Promise<T> {
  const deadline = Date.now() + 12_000;
  for (;;) {
    try {
      return await db.transaction(async (tx) => {
        await boundLockTx(tx);
        const sql =
          scope.kind === "user"
            ? "SELECT pg_try_advisory_xact_lock(7144, hashtext($1)) AS locked"
            : "SELECT pg_try_advisory_xact_lock(7144, 0) AS locked";
        const params = scope.kind === "user" ? [scope.userId] : [];
        const got = await tx.query<{ locked: boolean }>(sql, params);
        if (!got.rows[0]?.locked) throw new Busy();
        return fn(tx);
      });
    } catch (e) {
      if (!(e instanceof Busy) || Date.now() >= deadline) throw e;
      await new Promise((resolve) => setTimeout(resolve, 200));
    }
  }
}

export async function withUserLock<T>(
  db: SqlRunner,
  scope: SyncScope,
  fn: (tx: SqlClient) => Promise<T>,
): Promise<T> {
  return db.transaction(async (tx) => {
    await boundLockTx(tx);
    if (scope.kind === "user") {
      await tx.query("SELECT pg_advisory_xact_lock(7144, hashtext($1))", [scope.userId]);
    } else {
      await tx.query("SELECT pg_advisory_xact_lock(7144, 0)");
    }
    return fn(tx);
  });
}

function shortId(id: string): string {
  return id.length <= 8 ? id : id.slice(0, 8);
}

function editsOf(row: LiveWriterRow | null): number {
  const n = Number(row?.cloud_edit_count ?? 0);
  return Number.isFinite(n) ? n : 0;
}

/** Normalize explicit lease_state (applying 48h handoff_until fallback to return_state). */
export function leaseStateOf(row: LiveWriterRow, now = Date.now()): LeaseState {
  const expired = row.handoff_until != null && Number(row.handoff_until) <= now;
  if (
    row.lease_state === "device_live" ||
    row.lease_state === "device_prepared" ||
    row.lease_state === "cloud_live" ||
    row.lease_state === "handoff_open"
  ) {
    if (row.lease_state === "handoff_open" && expired) {
      return returnStateOf(row);
    }
    return row.lease_state;
  }
  if (row.handoff_until != null && !expired) return "handoff_open";
  if (row.writer_kind === "cloud") return "cloud_live";
  if (row.transfer_prepared_at != null || row.lost_device_ack_at != null) return "device_prepared";
  return "device_live";
}

function prepareReasonOf(row: LiveWriterRow, ls: LeaseState): PrepareReason | null {
  if (ls !== "device_prepared") return null;
  if (row.prepare_reason === "prepared" || row.prepare_reason === "lost_device") return row.prepare_reason;
  if (row.transfer_prepared_at != null) return "prepared";
  if (row.lost_device_ack_at != null) return "lost_device";
  return "prepared";
}

function returnStateOf(row: LiveWriterRow): ReturnState {
  if (row.return_state === "cloud_live" || row.return_state === "device_live") return row.return_state;
  return row.writer_kind === "cloud" ? "cloud_live" : "device_live";
}

export async function loadWriter(db: SqlClient, userId: string): Promise<LiveWriterRow | null> {
  const res = await db.query<LiveWriterRow>("SELECT * FROM live_writers WHERE user_id = $1", [userId]);
  return res.rows[0] ?? null;
}

export function statusFromRow(
  row: LiveWriterRow | null,
  backupReadyOverride?: boolean,
  now = Date.now(),
): WriterStatus {
  if (!row) {
    return {
      state: "none",
      lease_state: "none",
      prepare_reason: null,
      prepared_rev: null,
      handoff_rev: null,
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
      can_hand_back: false,
      can_cancel_cloud: false,
      writer_kind: null,
      cloud_edit_count: 0,
      backup_ready: backupReadyOverride ?? true,
      note: "No live device yet. First Boox that signs in and syncs becomes the live writer.",
    };
  }

  const ls = leaseStateOf(row, now);
  const reason = prepareReasonOf(row, ls);
  const cloudFacing = ls === "cloud_live" || (ls === "handoff_open" && returnStateOf(row) === "cloud_live");
  const edits = editsOf(row);
  // Zero-R2 GET /web/writer default: prepared/cloud/handoff_open already passed backup verification.
  const backupReady = backupReadyOverride ?? ls !== "device_live";
  const label = cloudFacing ? "Cloud" : row.device_label || shortId(row.device_id);
  const prepared = ls === "device_prepared" && reason === "prepared";
  const lostAck = ls === "device_prepared" && reason === "lost_device";

  if (ls === "handoff_open") {
    const note = cloudFacing
      ? "Hand back open. Sign in on the Boox that should become the live writer. Cloud stays read-locked until that Boox finishes pulling and claims."
      : "Hand off open. New device: same Google account, wait for sync. Old device blocked until Cancel, 48h expiry, or claim.";
    return {
      state: "handoff_open",
      lease_state: ls,
      prepare_reason: null,
      prepared_rev: null,
      handoff_rev: row.handoff_rev != null ? Number(row.handoff_rev) : null,
      // Always report CLOUD_DEVICE_ID while handoff_open so older APKs freeze immediately too (v278 fix).
      device_id: CLOUD_DEVICE_ID,
      device_label: label,
      claimed_at: Number(row.claimed_at),
      last_seen_at: Number(row.last_seen_at),
      handoff_until: row.handoff_until != null ? Number(row.handoff_until) : null,
      handoff_open: true,
      transfer_prepared: false,
      transfer_prepared_at: null,
      lost_device_ack: false,
      lost_device_ack_at: null,
      can_hand_off: false,
      can_hand_back: false,
      can_cancel_cloud: false,
      writer_kind: cloudFacing ? "cloud" : "device",
      cloud_edit_count: edits,
      backup_ready: backupReady,
      note,
    };
  }

  if (ls === "cloud_live") {
    const cancelCopy =
      edits === 0
        ? " Cancel returns the lease to the previous Boox only while no pages have been deleted or reordered."
        : " Pages were edited on the web. Hand back to a Boox; Cancel is closed.";
    return {
      state: "cloud_live",
      lease_state: ls,
      prepare_reason: null,
      prepared_rev: null,
      handoff_rev: null,
      device_id: CLOUD_DEVICE_ID,
      device_label: "Cloud",
      claimed_at: Number(row.claimed_at),
      last_seen_at: Number(row.last_seen_at),
      handoff_until: null,
      handoff_open: false,
      transfer_prepared: false,
      transfer_prepared_at: null,
      lost_device_ack: false,
      lost_device_ack_at: null,
      can_hand_off: false,
      can_hand_back: true,
      can_cancel_cloud: edits === 0,
      writer_kind: "cloud",
      cloud_edit_count: edits,
      cloud_device_id: row.cloud_device_id ?? null,
      backup_ready: backupReady,
      note: "A browser is the live writer. Devices are read-only until Hand back." + cancelCopy,
    };
  }

  const canHandOff = ls === "device_prepared" && backupReady;
  const note = !backupReady
    ? "Cloud backup not ready. Live Boox: finish sync, then Settings → Prepare transfer."
    : prepared
      ? "Transfer prepared. Tap Hand off to make the cloud the live writer."
      : lostAck
        ? "Lost-device confirmed. Tap Hand off when backup is ready."
        : "Live Boox: Settings → Prepare transfer. Web Hand off locked until that ack.";

  return {
    state: "live",
    lease_state: ls,
    prepare_reason: reason,
    prepared_rev: ls === "device_prepared" && row.prepared_rev != null ? Number(row.prepared_rev) : null,
    handoff_rev: null,
    device_id: row.device_id,
    device_label: label,
    claimed_at: Number(row.claimed_at),
    last_seen_at: Number(row.last_seen_at),
    handoff_until: null,
    handoff_open: false,
    transfer_prepared: prepared,
    transfer_prepared_at: prepared ? row.transfer_prepared_at : null,
    lost_device_ack: lostAck,
    lost_device_ack_at: lostAck ? row.lost_device_ack_at : null,
    can_hand_off: canHandOff,
    can_hand_back: false,
    can_cancel_cloud: false,
    writer_kind: "device",
    cloud_edit_count: edits,
    backup_ready: backupReady,
    note,
  };
}

/** Pure DB read (0 R2 calls when backupReadyOverride is omitted). */
export async function getWriterStatus(
  db: SqlClient,
  userId: string,
  backupReadyOverride?: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  return statusFromRow(await loadWriter(db, userId), backupReadyOverride, now);
}

/**
 * Materialize an expired 48h handoff_open fallback inside an existing user-locked tx.
 * Safe by invariant: while handoff_open was active, no writes and no claims committed,
 * so expiry only returns to return_state (same device_live or cloud_live) with 0 data deleted.
 */
async function materializeExpiredHandoffTx(
  tx: SqlClient,
  row: LiveWriterRow,
  now: number,
): Promise<LiveWriterRow> {
  const isStoredHandoff = row.lease_state === "handoff_open" || (row.lease_state == null && row.handoff_until != null);
  if (!isStoredHandoff || row.handoff_until == null || Number(row.handoff_until) > now) {
    return row;
  }
  const ret = returnStateOf(row);
  if (ret === "cloud_live") {
    await tx.query(
      `UPDATE live_writers
       SET lease_state = 'cloud_live',
           return_state = NULL,
           handoff_rev = NULL,
           handoff_until = NULL
       WHERE user_id = $1`,
      [row.user_id],
    );
  } else {
    await tx.query(
      `UPDATE live_writers
       SET lease_state = 'device_live',
           writer_kind = 'device',
           return_state = NULL,
           handoff_rev = NULL,
           handoff_until = NULL,
           prepare_reason = NULL,
           prepared_rev = NULL,
           transfer_prepared_at = NULL,
           lost_device_ack_at = NULL
       WHERE user_id = $1`,
      [row.user_id],
    );
  }
  return (await loadWriter(tx, row.user_id)) ?? row;
}

/** Device claim / lease check inside per-user lock. Enforces pull-before-claim (I-7) when syncedRev is sent. */
export async function claimWriter(
  db: SqlRunner,
  userId: string,
  deviceId: string,
  deviceLabel: string,
  opts: { syncedRev?: number; now?: number } = {},
): Promise<ClaimResult> {
  if (!deviceId || deviceId.length < 8) {
    throw new BadRequest("device_id is required");
  }
  const now = opts.now ?? Date.now();
  const label = (deviceLabel || "").slice(0, 120);

  return withUserLock(db, { kind: "user", userId }, async (tx) => {
    const raw = await loadWriter(tx, userId);
    if (!raw) {
      await tx.query(
        `INSERT INTO live_writers
           (user_id, device_id, device_label, claimed_at, last_seen_at,
            handoff_until, transfer_prepared_at, lost_device_ack_at,
            writer_kind, cloud_edit_count, lease_state, prepare_reason,
            prepared_rev, handoff_rev, return_state)
         VALUES ($1, $2, $3, $4, $4, NULL, NULL, NULL, 'device', 0, 'device_live', NULL, NULL, NULL, NULL)`,
        [userId, deviceId, label || shortId(deviceId), now],
      );
      return {
        claimed: true,
        status: "first",
        sot_label: label || shortId(deviceId),
        sot_since: now,
      };
    }

    const row = await materializeExpiredHandoffTx(tx, raw, now);
    const ls = leaseStateOf(row, now);
    const currentLabel = ls === "cloud_live" ? "Cloud" : row.device_label || shortId(row.device_id);
    const currentSince = Number(row.claimed_at);

    if (ls === "cloud_live" && row.cloud_device_id === deviceId) {
      await tx.query("UPDATE live_writers SET last_seen_at = $2 WHERE user_id = $1", [userId, now]);
      return { claimed: true, status: "already", sot_label: "Cloud", sot_since: currentSince };
    }
    if (ls === "cloud_live") {
      throw new NotLiveWriter(
        "Cloud is the live writer. On the web: Hand back, then sync this device to claim.",
        "Cloud",
        currentSince,
      );
    }

    if (ls === "handoff_open") {
      const ret = returnStateOf(row);
      if (ret === "device_live" && row.device_id === deviceId) {
        throw new NotLiveWriter(
          "Hand off is open. Cancel Hand off on the web to keep writing from this device, or finish signing in on the new device.",
          currentLabel,
          currentSince,
        );
      }
      const requiredRev = row.handoff_rev != null ? Number(row.handoff_rev) : 0;
      if (opts.syncedRev !== undefined && opts.syncedRev < requiredRev) {
        return {
          claimed: false,
          status: "pull_required",
          handoff_rev: requiredRev,
          sot_label: ret === "cloud_live" ? "Cloud" : currentLabel,
          sot_since: currentSince,
        };
      }
      const nextLabel = label || shortId(deviceId);
      await tx.query(
        `UPDATE live_writers
         SET device_id = $2, device_label = $3, claimed_at = $4, last_seen_at = $4,
             handoff_until = NULL, transfer_prepared_at = NULL, lost_device_ack_at = NULL,
             writer_kind = 'device', cloud_edit_count = 0,
             lease_state = 'device_live', prepare_reason = NULL, prepared_rev = NULL,
             handoff_rev = NULL, return_state = NULL,
             cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL,
             cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL,
             cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL,
             cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL
         WHERE user_id = $1`,
        [userId, deviceId, nextLabel, now],
      );
      return {
        claimed: true,
        status: "claimed",
        handoff_rev: requiredRev,
        sot_label: nextLabel,
        sot_since: now,
      };
    }

    if (row.device_id === deviceId) {
      await tx.query(
        `UPDATE live_writers
         SET last_seen_at = $2, device_label = COALESCE(NULLIF($3, ''), device_label)
         WHERE user_id = $1`,
        [userId, now, label],
      );
      return {
        claimed: true,
        status: "already",
        sot_label: label || currentLabel,
        sot_since: currentSince,
      };
    }

    throw new NotLiveWriter(
      "This device is not the live writer. On the old Boox: Settings → Prepare transfer, then on the web: Hand off.",
      currentLabel,
      currentSince,
    );
  });
}

/**
 * Inside-lock write guard for device push, blob PUT, and Prepare seal (I-1, I-2).
 * Auto-claims when no live writer exists yet (first Google sync).
 */
export async function requireDeviceWriterTx(
  tx: SqlClient,
  scope: SyncScope,
  deviceId: string,
  now = Date.now(),
): Promise<LiveWriterRow | null> {
  if (scope.kind !== "user") return null;
  if (!deviceId || deviceId.length < 8) {
    throw new NotLiveWriter("device_id is required to write.");
  }
  const raw = await loadWriter(tx, scope.userId);
  if (!raw) {
    await tx.query(
      `INSERT INTO live_writers
         (user_id, device_id, device_label, claimed_at, last_seen_at,
          handoff_until, transfer_prepared_at, lost_device_ack_at,
          writer_kind, cloud_edit_count, lease_state, prepare_reason,
          prepared_rev, handoff_rev, return_state)
       VALUES ($1, $2, $3, $4, $4, NULL, NULL, NULL, 'device', 0, 'device_live', NULL, NULL, NULL, NULL)`,
      [scope.userId, deviceId, shortId(deviceId), now],
    );
    return loadWriter(tx, scope.userId);
  }
  const row = await materializeExpiredHandoffTx(tx, raw, now);
  const ls = leaseStateOf(row, now);
  const label = ls === "cloud_live" ? "Cloud" : row.device_label || shortId(row.device_id);
  const since = Number(row.claimed_at);
  if (ls === "cloud_live" && row.cloud_device_id === deviceId) {
    // Any browser push closes Cancel: the previous Boox no longer has every change.
    await tx.query(
      "UPDATE live_writers SET last_seen_at = $2, cloud_edit_count = cloud_edit_count + 1 WHERE user_id = $1",
      [scope.userId, now],
    );
    return row;
  }
  if (ls === "cloud_live") {
    throw new NotLiveWriter(
      "Cloud is the live writer. Devices cannot push until a Boox claims after Hand back.",
      "Cloud",
      since,
    );
  }
  if (ls === "handoff_open") {
    throw new NotLiveWriter(
      "Hand off is open. Sign in on the new device so it can claim live-writer status (or cancel Hand off on the web).",
      label,
      since,
    );
  }
  if (row.device_id !== deviceId) {
    throw new NotLiveWriter(
      "This device is not the live writer. Prepare transfer on the old Boox, then Hand off on the web.",
      label,
      since,
    );
  }
  await tx.query("UPDATE live_writers SET last_seen_at = $2 WHERE user_id = $1", [scope.userId, now]);
  return row;
}

/** Standalone check for PUT /sync/blob/:hash. */
export async function assertCanPush(
  db: SqlRunner,
  scope: SyncScope,
  deviceId: string,
  now = Date.now(),
): Promise<void> {
  if (scope.kind !== "user") return;
  await withUserLock(db, scope, async (tx) => {
    await requireDeviceWriterTx(tx, scope, deviceId, now);
  });
}

/** Inside-lock guard for cloud structure writes (delete/undo/reorder). */
export async function requireCloudWriterTx(
  tx: SqlClient,
  userId: string,
  now = Date.now(),
): Promise<LiveWriterRow> {
  const raw = await loadWriter(tx, userId);
  if (!raw) {
    throw new NotLiveWriter(
      "Cloud is not the live writer. Hand off on the web before deleting or reordering pages.",
    );
  }
  const row = await materializeExpiredHandoffTx(tx, raw, now);
  if (leaseStateOf(row, now) !== "cloud_live") {
    throw new NotLiveWriter(
      "Cloud is not the live writer. Hand off on the web before deleting or reordering pages.",
    );
  }
  return row;
}

/** Atomically drop device_prepared -> device_live on any mutating push (I-4). */
export async function invalidatePreparedTx(tx: SqlClient, userId: string): Promise<void> {
  await tx.query(
    `UPDATE live_writers
     SET lease_state = 'device_live',
         prepare_reason = NULL,
         prepared_rev = NULL,
         transfer_prepared_at = NULL,
         lost_device_ack_at = NULL
     WHERE user_id = $1 AND lease_state = 'device_prepared'`,
    [userId],
  );
}

/** Seal device_live/device_prepared -> device_prepared(prepared) inside an existing user-locked tx. */
export async function sealPreparedTx(
  tx: SqlClient,
  userId: string,
  deviceLabel: string,
  now = Date.now(),
): Promise<WriterStatus> {
  const rev = await currentMaxRev(tx, { kind: "user", userId });
  const label = (deviceLabel || "").slice(0, 120);
  await tx.query(
    `UPDATE live_writers
     SET lease_state = 'device_prepared',
         prepare_reason = 'prepared',
         prepared_rev = $2,
         transfer_prepared_at = $3,
         lost_device_ack_at = NULL,
         last_seen_at = $3,
         device_label = COALESCE(NULLIF($4, ''), device_label)
     WHERE user_id = $1`,
    [userId, rev, now, label],
  );
  return statusFromRow(await loadWriter(tx, userId), true, now);
}

export async function ackLostDevice(
  db: SqlRunner,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  return withUserLock(db, { kind: "user", userId }, async (tx) => {
    const raw = await loadWriter(tx, userId);
    if (!raw) throw new BadRequest("No live device on record. Sign in on a Boox first.");
    const row = await materializeExpiredHandoffTx(tx, raw, now);
    const ls = leaseStateOf(row, now);
    if (ls === "cloud_live" || ls === "handoff_open") {
      throw new BadRequest("Hand off already open.");
    }
    const rev = await currentMaxRev(tx, { kind: "user", userId });
    await tx.query(
      `UPDATE live_writers
       SET lease_state = 'device_prepared',
           prepare_reason = 'lost_device',
           prepared_rev = $2,
           lost_device_ack_at = $3,
           transfer_prepared_at = NULL
       WHERE user_id = $1`,
      [userId, rev, now],
    );
    return statusFromRow(await loadWriter(tx, userId), backupReady, now);
  });
}

/**
 * Hand off to cloud_live (default) or directly to handoff_open (target='device').
 * Also finishes an older open device-handoff window (handoff_open with return_state='device_live')
 * into cloud_live; refuses to close an open Hand-back window (return_state='cloud_live').
 */
export async function handOff(
  db: SqlRunner,
  userId: string,
  backupReady: boolean,
  opts: { target?: "cloud" | "device"; deviceId?: string; now?: number } = {},
): Promise<WriterStatus> {
  const now = opts.now ?? Date.now();
  const target = opts.target ?? "cloud";
  return withUserLock(db, { kind: "user", userId }, async (tx) => {
    const raw = await loadWriter(tx, userId);
    if (!raw) throw new BadRequest("No live device to hand off from.");
    const row = await materializeExpiredHandoffTx(tx, raw, now);
    const ls = leaseStateOf(row, now);
    const finishOpenDeviceWindow =
      target === "cloud" && ls === "handoff_open" && returnStateOf(row) === "device_live";
    if (ls === "cloud_live" && opts.deviceId) {
      // Another browser takes the cloud lease; the old one's unsynced changes stay behind.
      await tx.query("UPDATE live_writers SET cloud_device_id = $2, last_seen_at = $3 WHERE user_id = $1", [
        userId,
        opts.deviceId,
        now,
      ]);
      return statusFromRow(await loadWriter(tx, userId), backupReady, now);
    }
    if (ls === "cloud_live" || (ls === "handoff_open" && !finishOpenDeviceWindow)) {
      throw new BadRequest("Hand off is already done.");
    }
    if (ls !== "device_prepared" && !finishOpenDeviceWindow) {
      throw new BadRequest("Hand off locked until Prepare transfer (or lost-device confirm).");
    }
    if (!backupReady) {
      throw new BadRequest("Cloud backup not ready. Wait until the backup banner says ready.");
    }
    if (target === "device") {
      const rev = await currentMaxRev(tx, { kind: "user", userId });
      await tx.query(
        `UPDATE live_writers
         SET lease_state = 'handoff_open',
             return_state = 'device_live',
             handoff_rev = $2,
             handoff_until = $3,
             prepare_reason = NULL,
             prepared_rev = NULL,
             last_seen_at = $4
         WHERE user_id = $1`,
        [userId, rev, now + HANDOFF_MS, now],
      );
    } else {
      await tx.query(
        `UPDATE live_writers
         SET lease_state = 'cloud_live',
             writer_kind = 'cloud',
             cloud_edit_count = 0,
             handoff_until = NULL,
             handoff_rev = NULL,
             return_state = NULL,
             prepare_reason = NULL,
             prepared_rev = NULL,
             cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL,
             cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL,
             cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL,
             cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL,
             last_seen_at = $2,
             cloud_device_id = $3
         WHERE user_id = $1`,
        [userId, now, opts.deviceId ?? null],
      );
    }
    return statusFromRow(await loadWriter(tx, userId), backupReady, now);
  });
}

/** Open handoff_open from cloud_live so a Boox can pull to handoff_rev and claim (I-7). */
export async function handBack(
  db: SqlRunner,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  return withUserLock(db, { kind: "user", userId }, async (tx) => {
    const raw = await loadWriter(tx, userId);
    if (!raw) throw new BadRequest("Cloud is not the live writer.");
    const row = await materializeExpiredHandoffTx(tx, raw, now);
    const ls = leaseStateOf(row, now);
    if (ls !== "cloud_live") {
      throw new BadRequest(
        ls === "handoff_open" ? "Hand back is already open." : "Cloud is not the live writer.",
      );
    }
    const rev = await currentMaxRev(tx, { kind: "user", userId });
    await tx.query(
      `UPDATE live_writers
       SET lease_state = 'handoff_open',
           return_state = 'cloud_live',
           handoff_rev = $2,
           handoff_until = $3
       WHERE user_id = $1`,
      [userId, rev, now + HANDOFF_MS],
    );
    return statusFromRow(await loadWriter(tx, userId), backupReady, now);
  });
}

/** Explicit Cancel: closes handoff_open, or returns cloud_live -> device_live ONLY when cloud_edit_count === 0 (I-6). */
export async function cancelHandOff(
  db: SqlRunner,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  return withUserLock(db, { kind: "user", userId }, async (tx) => {
    const raw = await loadWriter(tx, userId);
    if (!raw) return statusFromRow(null, backupReady, now);
    const row = await materializeExpiredHandoffTx(tx, raw, now);
    const ls = leaseStateOf(row, now);
    if (ls === "handoff_open") {
      const ret = returnStateOf(row);
      if (ret === "cloud_live") {
        await tx.query(
          `UPDATE live_writers
           SET lease_state = 'cloud_live',
               return_state = NULL,
               handoff_rev = NULL,
               handoff_until = NULL
           WHERE user_id = $1`,
          [userId],
        );
      } else {
        await tx.query(
          `UPDATE live_writers
           SET lease_state = 'device_live',
               writer_kind = 'device',
               return_state = NULL,
               handoff_rev = NULL,
               handoff_until = NULL,
               prepare_reason = NULL,
               prepared_rev = NULL,
               transfer_prepared_at = NULL,
               lost_device_ack_at = NULL
           WHERE user_id = $1`,
          [userId],
        );
      }
    } else if (ls === "cloud_live") {
      if (editsOf(row) > 0) {
        throw new BadRequest("Cloud already edited pages. Hand back to a Boox instead of cancelling.");
      }
      await tx.query(
        `UPDATE live_writers
         SET lease_state = 'device_live',
             writer_kind = 'device',
             handoff_until = NULL,
             handoff_rev = NULL,
             return_state = NULL,
             prepare_reason = NULL,
             prepared_rev = NULL,
             transfer_prepared_at = NULL,
             lost_device_ack_at = NULL
         WHERE user_id = $1`,
        [userId],
      );
    } else if (ls === "device_prepared") {
      await tx.query(
        `UPDATE live_writers
         SET lease_state = 'device_live',
             prepare_reason = NULL,
             prepared_rev = NULL,
             transfer_prepared_at = NULL,
             lost_device_ack_at = NULL,
             handoff_until = NULL
         WHERE user_id = $1`,
        [userId],
      );
    }
    return statusFromRow(await loadWriter(tx, userId), backupReady, now);
  });
}

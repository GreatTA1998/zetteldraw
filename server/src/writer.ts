import type pg from "pg";
import {
  discardPageEdits as sharedDiscardPageEdits,
  ackLostDevice as sharedAckLostDevice,
  assertCanPush as sharedAssertCanPush,
  cancelHandOff as sharedCancelHandOff,
  claimWriter as sharedClaimWriter,
  CLOUD_DEVICE_ID,
  getWriterStatus as sharedGetWriterStatus,
  HANDOFF_MS,
  handBack as sharedHandBack,
  handOff as sharedHandOff,
  NotLiveWriter,
  type ClaimResult,
  type SyncScope,
  type WriterStatus,
} from "@zetteldraw/sync";
import { pgSqlRunner } from "./db.js";

export { CLOUD_DEVICE_ID, HANDOFF_MS, NotLiveWriter, type ClaimResult, type WriterStatus };

export function getWriterStatus(
  pool: pg.Pool,
  userId: string,
  backupReady?: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  return sharedGetWriterStatus(pgSqlRunner(pool), userId, backupReady, now);
}

export function ackLostDevice(
  pool: pg.Pool,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  return sharedAckLostDevice(pgSqlRunner(pool), userId, backupReady, now);
}

export function discardPageEdits(pool: pg.Pool, userId: string, now = Date.now()): Promise<WriterStatus> {
  return sharedDiscardPageEdits(pgSqlRunner(pool), userId, now);
}

export function handOff(
  pool: pg.Pool,
  userId: string,
  backupReady: boolean,
  opts: { target?: "cloud" | "device"; now?: number } | number = {},
): Promise<WriterStatus> {
  const normalized = typeof opts === "number" ? { now: opts } : opts;
  return sharedHandOff(pgSqlRunner(pool), userId, backupReady, normalized);
}

export function handBack(
  pool: pg.Pool,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  return sharedHandBack(pgSqlRunner(pool), userId, backupReady, now);
}

export function cancelHandOff(
  pool: pg.Pool,
  userId: string,
  backupReady: boolean,
  now = Date.now(),
): Promise<WriterStatus> {
  return sharedCancelHandOff(pgSqlRunner(pool), userId, backupReady, now);
}

export function claimWriter(
  pool: pg.Pool,
  userId: string,
  deviceId: string,
  deviceLabel: string,
  opts: { syncedRev?: number; now?: number; pageOrder?: number; pageOrderRev?: number } | number = {},
): Promise<ClaimResult> {
  const normalized = typeof opts === "number" ? { now: opts } : opts;
  return sharedClaimWriter(pgSqlRunner(pool), userId, deviceId, deviceLabel, normalized);
}

export function assertCanPush(
  pool: pg.Pool,
  scope: SyncScope,
  deviceId: string,
  now = Date.now(),
): Promise<void> {
  return sharedAssertCanPush(pgSqlRunner(pool), scope, deviceId, now);
}

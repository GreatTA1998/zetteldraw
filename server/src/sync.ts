import { createHash } from "node:crypto";
import type pg from "pg";
import {
  INLINE_BLOB_MAX_BYTES,
  logHeads as sharedLogHeads,
  parseHeldLogs,
  prepareSeal as sharedPrepareSeal,
  pull as sharedPull,
  PULL_LOG_BYTES_BUDGET,
  PULL_MAX_ROWS,
  push as sharedPush,
  type HeldLiveLog,
  type LogHead,
  type PrepareSealResult,
  type PullResponse,
  type PushResult,
  type ResultStatus,
  type SyncScope,
} from "@zetteldraw/sync";
import { pgSqlRunner } from "./db.js";
import { asSharedBlobStore, type InkStorage } from "./storage.js";
import type { PushBody } from "./validate.js";

export {
  INLINE_BLOB_MAX_BYTES,
  parseHeldLogs,
  PULL_LOG_BYTES_BUDGET,
  PULL_MAX_ROWS,
  type HeldLiveLog,
  type LogHead,
  type PrepareSealResult,
  type PullResponse,
  type PushResult,
  type ResultStatus,
  type SyncScope,
};

export function sha256Hex(bytes: Buffer): string {
  return createHash("sha256").update(bytes).digest("hex");
}

export function push(
  pool: pg.Pool,
  storage: InkStorage,
  body: PushBody,
  scope: SyncScope = { kind: "unowned" },
  now = Date.now(),
): Promise<PushResult[]> {
  return sharedPush(pgSqlRunner(pool), asSharedBlobStore(storage), body, scope, now);
}

export function logHeads(pool: pg.Pool, scope: SyncScope = { kind: "unowned" }): Promise<LogHead[]> {
  return sharedLogHeads(pgSqlRunner(pool), scope);
}

export function pull(
  pool: pg.Pool,
  storage: InkStorage,
  schemaVersion: number,
  since: number,
  limit: number,
  scope: SyncScope = { kind: "unowned" },
): Promise<PullResponse> {
  return sharedPull(pgSqlRunner(pool), asSharedBlobStore(storage), schemaVersion, since, limit, scope);
}

export function prepareSeal(
  pool: pg.Pool,
  storage: InkStorage,
  scope: SyncScope,
  deviceId: string,
  deviceLabel: string,
  heldLogs: HeldLiveLog[] | null,
  now = Date.now(),
): Promise<PrepareSealResult> {
  return sharedPrepareSeal(pgSqlRunner(pool), asSharedBlobStore(storage), scope, deviceId, deviceLabel, heldLogs, now);
}

import type pg from "pg";
import {
  insertSyncDiag as sharedInsertSyncDiag,
  parseSyncDiagBody,
  SYNC_DIAG_MAX_BYTES,
  type SyncDiagDoor,
  type SyncDiagRow,
} from "@zetteldraw/sync";
import { pgSqlRunner } from "./db.js";

export { parseSyncDiagBody, SYNC_DIAG_MAX_BYTES, type SyncDiagDoor, type SyncDiagRow };

export function insertSyncDiag(pool: pg.Pool, row: SyncDiagRow): Promise<void> {
  return sharedInsertSyncDiag(pgSqlRunner(pool), row);
}

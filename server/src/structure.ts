import type pg from "pg";
import {
  deletePage as sharedDeletePage,
  NotFound,
  reorderPage as sharedReorderPage,
  undoDelete as sharedUndoDelete,
  type SyncScope,
} from "@zetteldraw/sync";
import { pgSqlRunner } from "./db.js";
import { asSharedBlobStore, type InkStorage } from "./storage.js";

export { NotFound };

export function deletePage(pool: pg.Pool, storage: InkStorage, scope: SyncScope, raw: string, now = Date.now()) {
  return sharedDeletePage(pgSqlRunner(pool), asSharedBlobStore(storage), scope, raw, now);
}

export function undoDelete(pool: pg.Pool, storage: InkStorage, scope: SyncScope, raw: string, now = Date.now()) {
  return sharedUndoDelete(pgSqlRunner(pool), asSharedBlobStore(storage), scope, raw, now);
}

export function reorderPage(
  pool: pg.Pool,
  storage: InkStorage,
  scope: SyncScope,
  raw: string,
  afterId: string | null,
  now = Date.now(),
) {
  return sharedReorderPage(pgSqlRunner(pool), asSharedBlobStore(storage), scope, raw, afterId, now);
}

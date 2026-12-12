import type pg from "pg";
import {
  deletePage as sharedDeletePage,
  movePage as sharedMovePage,
  NotFound,
  placeNotebook as sharedPlaceNotebook,
  reorderPage as sharedReorderPage,
  undoDelete as sharedUndoDelete,
  type SyncScope,
} from "@zetteldraw/sync";
import { pgSqlRunner } from "./db.js";
import { asSharedBlobStore, type InkStorage } from "./storage.js";

export { NotFound };

export function deletePage(
  pool: pg.Pool,
  storage: InkStorage,
  scope: SyncScope,
  raw: string,
  notebook: string,
  now = Date.now(),
) {
  return sharedDeletePage(pgSqlRunner(pool), asSharedBlobStore(storage), scope, raw, now, notebook);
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
  notebook: string,
  now = Date.now(),
) {
  return sharedReorderPage(pgSqlRunner(pool), asSharedBlobStore(storage), scope, raw, afterId, now, notebook);
}

export function movePage(
  pool: pg.Pool,
  storage: InkStorage,
  scope: SyncScope,
  raw: string,
  destNotebook: string,
  beforeId: string | null,
  sourceNotebook: string,
  now = Date.now(),
) {
  return sharedMovePage(
    pgSqlRunner(pool),
    asSharedBlobStore(storage),
    scope,
    raw,
    destNotebook,
    beforeId,
    now,
    sourceNotebook,
  );
}

export function placeNotebook(
  pool: pg.Pool,
  scope: SyncScope,
  raw: string,
  parentId: string | null,
  beforeId: string | null,
  now = Date.now(),
) {
  return sharedPlaceNotebook(pgSqlRunner(pool), scope, raw, parentId, beforeId, now);
}

/**
 * Cloud-live page structure. Ink and notebook_logs heads stay frozen.
 * Each op upserts one page_placements row inside the lease transaction.
 */

import { requireCloudWriterTx, withUserTryLock } from "./lease.js";
import { positionBetween } from "./order.js";
import { isAbove, shownParent } from "./tree.js";
import {
  claimEpoch,
  cleanBase,
  inForce,
  libraryView,
  listOf,
  loadPlacements,
  type LibraryView,
  type PlacementRow,
  type PlacedPage,
  type ReadyHead,
} from "./placements.js";
import {
  BadRequest,
  NeedsSync,
  NotFound,
  NotLiveWriter,
  ownedByUserSql,
  UUID,
  type BlobStore,
  type SqlClient,
  type SqlRunner,
  type SyncScope,
} from "./types.js";

const SCRATCHPAD_LOG = "879af025-de31-3e36-8c0b-fc7ac9269da8";
const HEADS = `SELECT l.id, l.notebook_id, l.ink_hash, l.ink_bytes, l.rev FROM notebook_logs l`;

function parseUuid(raw: string, label: string): string {
  if (!UUID.test(raw)) throw new NotFound(`${label} not found`);
  return raw.toLowerCase();
}

function notebookKey(raw: string): string | null {
  if (raw === "scratchpad") return null;
  return parseUuid(raw, "notebook");
}

async function audit(tx: SqlClient, userId: string, kind: string, pageId: string, payload: unknown, now: number) {
  await tx.query(
    `INSERT INTO structure_ops (id, user_id, kind, page_id, payload, created_at)
     VALUES ($1, $2, $3, $4, $5::jsonb, $6)`,
    [crypto.randomUUID(), userId, kind, pageId, JSON.stringify(payload), now],
  );
}

async function readyHeads(tx: SqlClient, userId: string): Promise<ReadyHead[]> {
  const own = ownedByUserSql("notebook_logs", "l", 1);
  const logs = await tx.query<ReadyHead & { created_at: number; updated_at: number }>(
    `${HEADS}
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${own}
       AND (
         (l.notebook_id IS NULL AND l.id = '${SCRATCHPAD_LOG}')
         OR EXISTS (
           SELECT 1 FROM notebooks n
           WHERE n.id = l.id AND n.id = l.notebook_id AND n.deleted_at IS NULL
             AND ${ownedByUserSql("notebooks", "n", 1)}
         )
       )
     ORDER BY l.id`,
    [userId],
  );
  const heads: ReadyHead[] = [];
  for (const log of logs.rows) {
    heads.push({
      id: String(log.id),
      notebook_id: log.notebook_id,
      ink_hash: String(log.ink_hash),
      ink_bytes: Number(log.ink_bytes ?? 0),
      created_at: Number(log.created_at ?? 0),
      updated_at: Number(log.updated_at ?? 0),
      rev: Number(log.rev),
    });
  }
  return heads;
}

function readyOf(heads: ReadyHead[], notebookId: string | null): ReadyHead {
  const id = notebookId ?? SCRATCHPAD_LOG;
  const log = heads.find((row) => row.id === id && row.notebook_id === notebookId);
  if (!log) throw new NotFound("notebook log not found");
  return log;
}

async function forceRow(tx: SqlClient, userId: string, pageId: string, heads: ReadyHead[]): Promise<PlacementRow | undefined> {
  const rows = inForce(await loadPlacements(tx, userId, await claimEpoch(tx, userId)), heads);
  return rows.find((row) => row.page_id === pageId);
}

function requireEditable(view: LibraryView, pageId: string, logIds: string[]): void {
  for (const logId of logIds) {
    if (!cleanBase(view.bases.get(logId) ?? [])) throw new NeedsSync();
  }
  const homes = [...view.bases.values()].filter((ids) => ids.includes(pageId)).length;
  if (homes !== 1) throw new NeedsSync();
}

async function viewOf(tx: SqlClient, storage: BlobStore, userId: string, now: number): Promise<LibraryView> {
  const heads = await readyHeads(tx, userId);
  return libraryView(tx, { kind: "user", userId }, storage, heads, true, now);
}

function uniquePage(view: LibraryView, pageId: string): PlacedPage {
  const hits = view.pages.filter((page) => page.id === pageId);
  if (hits.length !== 1) {
    if (hits.length > 1) throw new NeedsSync();
    throw new NotFound("page not found");
  }
  return hits[0];
}

function pageOn(view: LibraryView, pageId: string, notebookId: string | null): PlacedPage {
  const log = readyOf(view.logs, notebookId);
  const page = listOf(view, log.id).find((row) => row.id === pageId);
  if (!page) throw new NotFound("page not found");
  uniquePage(view, pageId);
  return page;
}

async function upsertPlace(
  tx: SqlClient,
  userId: string,
  page: PlacedPage,
  heads: ReadyHead[],
  next: { log_id: string; position: string; deleted_at: number | null },
): Promise<void> {
  const home = heads.find((log) => log.id === page.home_log);
  const dest = heads.find((log) => log.id === next.log_id);
  if (!home || !dest) throw new NotFound("notebook log not found");
  const epoch = await claimEpoch(tx, userId);
  await tx.query(
    `INSERT INTO page_placements
       (user_id, page_id, epoch, home_log, home_hash, log_id, log_hash, position, deleted_at, rev)
     VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, nextval('sync_rev'))
     ON CONFLICT (user_id, page_id) DO UPDATE SET
       epoch = EXCLUDED.epoch,
       home_log = EXCLUDED.home_log,
       home_hash = EXCLUDED.home_hash,
       log_id = EXCLUDED.log_id,
       log_hash = EXCLUDED.log_hash,
       position = EXCLUDED.position,
       deleted_at = EXCLUDED.deleted_at,
       rev = nextval('sync_rev')`,
    [userId, page.id, epoch, home.id, home.ink_hash, dest.id, dest.ink_hash, next.position, next.deleted_at],
  );
}

async function clearUndo(tx: SqlClient, userId: string, count: boolean): Promise<void> {
  await tx.query(
    count
      ? `UPDATE live_writers SET cloud_undo_page = NULL, cloud_edit_count = cloud_edit_count + 1 WHERE user_id = $1`
      : `UPDATE live_writers SET cloud_undo_page = NULL WHERE user_id = $1`,
    [userId],
  );
}

export async function deletePage(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawPageId: string,
  now = Date.now(),
  notebook?: string | null,
): Promise<{ ok: true; deleted: boolean; page_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const heads = await readyHeads(tx, scope.userId);
    const existing = await forceRow(tx, scope.userId, id, heads);
    if (existing?.deleted_at != null) return { ok: true, deleted: false, page_id: id };
    const view = await libraryView(tx, scope, storage, heads, true, now);
    const page =
      notebook !== undefined
        ? pageOn(view, id, notebookKey(notebook ?? "scratchpad"))
        : (() => {
            const found = uniquePage(view, id);
            if (found.deleted) throw new NotFound("page not found");
            return found;
          })();
    requireEditable(view, id, [page.log_id, page.home_log]);
    await upsertPlace(tx, scope.userId, page, view.logs, {
      log_id: page.log_id,
      position: page.position,
      deleted_at: now,
    });
    await tx.query(
      `UPDATE live_writers SET cloud_undo_page = $2, cloud_edit_count = cloud_edit_count + 1 WHERE user_id = $1`,
      [scope.userId, id],
    );
    await audit(tx, scope.userId, "delete", id, { notebook_id: page.notebook_id }, now);
    return { ok: true, deleted: true, page_id: id };
  });
}

/** Undo the open page-delete slot. Move and reorder do not leave an undo. */
export async function undoDelete(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawId: string,
  now = Date.now(),
): Promise<{ ok: true; restored: boolean; page_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawId, "page");
  return withUserTryLock(db, scope, async (tx) => {
    const undo = await requireCloudWriterTx(tx, scope.userId, now);
    const heads = await readyHeads(tx, scope.userId);
    const row = await forceRow(tx, scope.userId, id, heads);
    if (!row || row.deleted_at == null) return { ok: true, restored: false, page_id: id };
    if (undo.cloud_undo_page !== id) throw new NotFound("page not found");
    const view = await libraryView(tx, scope, storage, heads, true, now);
    requireEditable(view, id, [row.home_log, row.log_id]);
    await tx.query(
      `UPDATE page_placements SET deleted_at = NULL, rev = nextval('sync_rev') WHERE user_id = $1 AND page_id = $2`,
      [scope.userId, id],
    );
    await clearUndo(tx, scope.userId, false);
    await audit(tx, scope.userId, "undo", id, {}, now);
    return { ok: true, restored: true, page_id: id };
  });
}

export async function reorderPage(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawPageId: string,
  afterId: string | null,
  now = Date.now(),
  notebook?: string | null,
): Promise<{ ok: true; page_id: string; after_id: string | null; order: string[] }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  const after = afterId && UUID.test(afterId) ? afterId.toLowerCase() : null;
  if (afterId && !after) throw new BadRequest("after_id must be a page id or null");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const view = await viewOf(tx, storage, scope.userId, now);
    const page =
      notebook !== undefined
        ? pageOn(view, id, notebookKey(notebook ?? "scratchpad"))
        : (() => {
            const found = uniquePage(view, id);
            if (found.deleted) throw new NotFound("page not found");
            return found;
          })();
    const list = listOf(view, page.log_id);
    const index = list.findIndex((row) => row.id === id);
    const already = after === id || (after === null ? index === 0 : index > 0 && list[index - 1]?.id === after);
    if (already) {
      await clearUndo(tx, scope.userId, false);
      return { ok: true, page_id: id, after_id: after, order: list.map((row) => row.id) };
    }
    requireEditable(view, id, [page.log_id, page.home_log]);
    if (after && !list.some((row) => row.id === after)) throw new NotFound("after page not found");
    const without = list.filter((row) => row.id !== id);
    const at = after === null ? 0 : without.findIndex((row) => row.id === after) + 1;
    const next = without.slice();
    next.splice(at, 0, page);
    const order = next.map((row) => row.id);
    const left = at > 0 ? next[at - 1].position : null;
    const right = at + 1 < next.length ? next[at + 1].position : null;
    await upsertPlace(tx, scope.userId, page, view.logs, {
      log_id: page.log_id,
      position: positionBetween(left, right),
      deleted_at: null,
    });
    await clearUndo(tx, scope.userId, true);
    await audit(tx, scope.userId, "reorder", id, { after_id: after, order }, now);
    return { ok: true, page_id: id, after_id: after, order };
  });
}

/** File one page under another notebook. Ink stays in the home log. */
export async function movePage(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawPageId: string,
  destNotebook: string,
  beforeId: string | null,
  now = Date.now(),
  sourceNotebook?: string | null,
): Promise<{ ok: true; page_id: string; notebook_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  const scratch = destNotebook === "scratchpad";
  if (!scratch && !UUID.test(destNotebook)) throw new NotFound("notebook not found");
  const destId = scratch ? null : destNotebook.toLowerCase();
  const before = beforeId && UUID.test(beforeId) ? beforeId.toLowerCase() : null;
  if (beforeId && !before) throw new BadRequest("before_id must be a page id or null");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const view = await viewOf(tx, storage, scope.userId, now);
    const dest = readyOf(view.logs, destId);
    if (sourceNotebook !== undefined) {
      const sourceId = notebookKey(sourceNotebook ?? "scratchpad");
      const source = readyOf(view.logs, sourceId);
      const onDest = listOf(view, dest.id).some((row) => row.id === id);
      const onSource = listOf(view, source.id).some((row) => row.id === id);
      if (onDest && !onSource) return { ok: true, page_id: id, notebook_id: destId ?? "scratchpad" };
    }
    const page =
      sourceNotebook !== undefined
        ? pageOn(view, id, notebookKey(sourceNotebook ?? "scratchpad"))
        : (() => {
            const found = uniquePage(view, id);
            if (found.deleted) throw new NotFound("page not found");
            return found;
          })();
    requireEditable(view, id, [page.log_id, page.home_log, dest.id]);
    if (page.notebook_id === destId) throw new BadRequest("Move needs a different notebook.");
    const destList = listOf(view, dest.id);
    if (before && !destList.some((row) => row.id === before)) throw new NotFound("before page not found");
    const at = before == null ? destList.length : destList.findIndex((row) => row.id === before);
    const left = at > 0 ? destList[at - 1].position : null;
    const right = at < destList.length ? destList[at].position : null;
    await upsertPlace(tx, scope.userId, page, view.logs, {
      log_id: dest.id,
      position: positionBetween(left, right),
      deleted_at: null,
    });
    await clearUndo(tx, scope.userId, true);
    await audit(tx, scope.userId, "move", id, { from: page.notebook_id, to: destId, before_id: before }, now);
    return { ok: true, page_id: id, notebook_id: destId ?? "scratchpad" };
  });
}

/** Place a notebook under parentId, before beforeId. Null beforeId appends. */
export async function placeNotebook(
  db: SqlRunner,
  scope: SyncScope,
  rawNotebookId: string,
  parentId: string | null,
  beforeId: string | null,
  now = Date.now(),
): Promise<{ ok: true; notebook_id: string; parent_id: string | null; position: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawNotebookId, "notebook");
  const parent = parentId && UUID.test(parentId) ? parentId.toLowerCase() : null;
  if (parentId && !parent) throw new BadRequest("parent_id must be a notebook id or null");
  const before = beforeId && UUID.test(beforeId) ? beforeId.toLowerCase() : null;
  if (beforeId && !before) throw new BadRequest("before_id must be a notebook id or null");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const own = ownedByUserSql("notebooks", "n", 1);
    const all = await tx.query<{ id: string; parent_id: string | null; position: string }>(
      `SELECT n.id, n.parent_id, n.position FROM notebooks n WHERE n.deleted_at IS NULL AND ${own} ORDER BY n.position, n.id`,
      [scope.userId],
    );
    const rows = new Map(all.rows.map((r) => [r.id, r]));
    const row = rows.get(id);
    if (!row) throw new NotFound("notebook not found");
    if (parent && !rows.has(parent)) throw new NotFound("parent notebook not found");
    if (parent === id) throw new BadRequest("A notebook cannot be placed under itself.");
    for (let up = parent; up; up = shownParent(rows, up)) {
      if (up === id) throw new BadRequest("A notebook cannot be placed under its own child.");
    }
    const siblings = all.rows
      .filter((r) => shownParent(rows, r.id) === parent && r.id !== id)
      .sort((a, b) => (a.position < b.position ? -1 : a.position > b.position ? 1 : a.id < b.id ? -1 : 1));
    const at = before == null ? siblings.length : siblings.findIndex((r) => r.id === before);
    if (before && at < 0) throw new NotFound("before notebook not found");
    const left = at > 0 ? siblings[at - 1].position : null;
    const right = at < siblings.length ? siblings[at].position : null;
    if (left != null && right != null && left >= right) {
      throw new BadRequest("No position between those notebooks.");
    }
    if (
      shownParent(rows, id) === parent &&
      (left == null || left < row.position) &&
      (right == null || row.position < right)
    ) {
      return { ok: true, notebook_id: id, parent_id: parent, position: row.position };
    }
    const position = positionBetween(left, right);
    if (parent && isAbove(rows, id, parent)) {
      let loop = rows.get(parent)!;
      while (shownParent(rows, loop.id)) loop = rows.get(loop.parent_id!)!;
      await tx.query(
        `UPDATE notebooks SET parent_id = NULL, updated_at = $2, rev = nextval('sync_rev') WHERE id = $1`,
        [loop.id, now],
      );
    }
    await tx.query(
      `UPDATE notebooks SET parent_id = $2, position = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
      [id, parent, position, now],
    );
    await tx.query(
      `UPDATE live_writers SET cloud_edit_count = cloud_edit_count + 1 WHERE user_id = $1`,
      [scope.userId],
    );
    await audit(tx, scope.userId, "place_notebook", id, { parent_id: parent, before_id: before }, now);
    return { ok: true, notebook_id: id, parent_id: parent, position };
  });
}

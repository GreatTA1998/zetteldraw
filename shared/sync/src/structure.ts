/**
 * Shared cloud-live structure mutations (delete, undo, reorder, cross-notebook move, notebook place).
 * Serialized on the same per-user lock as lease & push (I-1), records replaced
 * log hashes in notebook_log_versions (I-5), and uses storage.size() on undo
 * to avoid buffering large blobs in Worker isolate RAM.
 */

import {
  encodeCompact,
  insertSlice,
  materializePages,
  paperSlice,
  readSliceIndex,
  replayZdl,
  type ZdlPaper,
} from "../../zdl/dist/zdl.js";
import { requireCloudWriterTx, withUserLock } from "./lease.js";
import { positionBetween } from "./order.js";
import { recordLogVersionTx } from "./sync-core.js";
import {
  BadRequest,
  NotFound,
  NotLiveWriter,
  ownedByUserSql,
  sha256Hex,
  UUID,
  type BlobStore,
  type SqlClient,
  type SqlRunner,
  type SyncScope,
} from "./types.js";

interface ReadyLog {
  logId: string;
  hash: string;
  bytes: number;
  rev: number;
  ids: string[];
  notebookId: string | null;
}

const CLEAR_UNDO_SQL = `cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL,
  cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL,
  cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL,
  cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL`;

function parseUuid(raw: string, label: string): string {
  if (!UUID.test(raw)) throw new NotFound(`${label} not found`);
  return raw.toLowerCase();
}

async function findLog(tx: SqlClient, storage: BlobStore, userId: string, pageId: string): Promise<ReadyLog> {
  const own = ownedByUserSql("notebook_logs", "l", 1);
  const logs = await tx.query<{
    id: string;
    notebook_id: string | null;
    ink_hash: string;
    ink_bytes: number;
    rev: number;
  }>(
    `SELECT l.id, l.notebook_id, l.ink_hash, l.ink_bytes, l.rev FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${own}`,
    [userId],
  );
  for (const log of logs.rows) {
    const ids = readSliceIndex(await storage.get(log.ink_hash)).map((s) => s.id);
    if (ids.includes(pageId)) {
      return {
        logId: log.id,
        hash: log.ink_hash,
        bytes: Number(log.ink_bytes ?? 0),
        rev: Number(log.rev),
        ids,
        notebookId: log.notebook_id,
      };
    }
  }
  throw new NotFound("page not found");
}

async function logForNotebook(
  tx: SqlClient,
  storage: BlobStore,
  userId: string,
  notebookId: string | null,
): Promise<ReadyLog> {
  const own = ownedByUserSql("notebook_logs", "l", 1);
  const logs = await tx.query<{
    id: string;
    notebook_id: string | null;
    ink_hash: string;
    ink_bytes: number;
    rev: number;
  }>(
    notebookId === null
      ? `SELECT l.id, l.notebook_id, l.ink_hash, l.ink_bytes, l.rev FROM notebook_logs l
         WHERE l.notebook_id IS NULL AND l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${own}
         ORDER BY l.updated_at DESC, l.rev DESC`
      : `SELECT l.id, l.notebook_id, l.ink_hash, l.ink_bytes, l.rev FROM notebook_logs l
         WHERE l.notebook_id = $2 AND l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${own}
         ORDER BY l.updated_at DESC, l.rev DESC`,
    notebookId === null ? [userId] : [userId, notebookId],
  );
  const log = logs.rows[0];
  if (!log) throw new NotFound("notebook log not found");
  const ids = readSliceIndex(await storage.get(log.ink_hash)).map((s) => s.id);
  return {
    logId: log.id,
    hash: log.ink_hash,
    bytes: Number(log.ink_bytes ?? 0),
    rev: Number(log.rev),
    ids,
    notebookId: log.notebook_id,
  };
}

async function putPaper(
  tx: SqlClient,
  storage: BlobStore,
  userId: string,
  ready: ReadyLog,
  paper: ZdlPaper,
  source: "cloud_move_dest" | "cloud_move_src" | "cloud_structure",
  now: number,
): Promise<{ hash: string; out: Uint8Array }> {
  const out = encodeCompact(paper);
  const hash = await sha256Hex(out);
  await storage.put(hash, out);
  await recordLogVersionTx(tx, {
    logId: ready.logId,
    userId,
    inkHash: ready.hash,
    inkBytes: ready.bytes,
    replacedByHash: hash,
    source,
    rev: ready.rev,
    now,
  });
  await tx.query(
    `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
    [ready.logId, hash, out.byteLength, now],
  );
  return { hash, out };
}

async function rewriteLog(
  tx: SqlClient,
  storage: BlobStore,
  userId: string,
  ready: ReadyLog,
  live: string[],
  now: number,
): Promise<string> {
  if (live.length === 0) throw new BadRequest("A notebook must keep at least one page.");
  if (live.length !== new Set(live).size || live.some((id) => !ready.ids.includes(id))) {
    throw new BadRequest("structure write refused: page set would change");
  }
  if (live.length === ready.ids.length && live.every((id, i) => id === ready.ids[i])) return ready.hash;
  const nextPaper = materializePages(replayZdl(await storage.get(ready.hash)), live);
  const out = encodeCompact(nextPaper);
  const ids = readSliceIndex(out).map((s) => s.id);
  if (ids.length !== live.length || ids.some((id, i) => id !== live[i])) {
    throw new BadRequest("structure write refused: compacted log page set mismatch");
  }
  const hash = await sha256Hex(out);
  await storage.put(hash, out);
  await recordLogVersionTx(tx, {
    logId: ready.logId,
    userId,
    inkHash: ready.hash,
    inkBytes: ready.bytes,
    replacedByHash: hash,
    source: "cloud_structure",
    rev: ready.rev,
    now,
  });
  await tx.query(
    `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
    [ready.logId, hash, out.byteLength, now],
  );
  return hash;
}

async function restoreLogTx(
  tx: SqlClient,
  storage: BlobStore,
  userId: string,
  logId: string,
  expectedAfter: string | null,
  prevHash: string,
  refusedMsg: string,
  now: number,
): Promise<void> {
  const log = (
    await tx.query<{ ink_hash: string | null; ink_bytes: number; rev: number }>(
      "SELECT ink_hash, ink_bytes, rev FROM notebook_logs WHERE id = $1",
      [logId],
    )
  ).rows[0];
  if (log?.ink_hash !== expectedAfter) throw new BadRequest(refusedMsg);
  const prevBytes = storage.size
    ? await storage.size(prevHash)
    : (await storage.get(prevHash)).byteLength;
  if (prevBytes === null) {
    throw new BadRequest("Undo refused: previous ink blob missing from storage.");
  }
  await recordLogVersionTx(tx, {
    logId,
    userId,
    inkHash: log.ink_hash!,
    inkBytes: Number(log.ink_bytes ?? 0),
    replacedByHash: prevHash,
    source: "cloud_undo",
    rev: Number(log.rev),
    now,
  });
  await tx.query(
    `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
    [logId, prevHash, prevBytes, now],
  );
}

async function audit(tx: SqlClient, userId: string, kind: string, pageId: string, payload: unknown, now: number) {
  await tx.query(
    `INSERT INTO structure_ops (id, user_id, kind, page_id, payload, created_at)
     VALUES ($1, $2, $3, $4, $5::jsonb, $6)`,
    [crypto.randomUUID(), userId, kind, pageId, JSON.stringify(payload), now],
  );
}

export async function deletePage(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawPageId: string,
  now = Date.now(),
): Promise<{ ok: true; deleted: boolean; page_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  return withUserLock(db, scope, async (tx) => {
    const writer = await requireCloudWriterTx(tx, scope.userId, now);
    try {
      const ready = await findLog(tx, storage, scope.userId, id);
      const after = await rewriteLog(tx, storage, scope.userId, ready, ready.ids.filter((x) => x !== id), now);
      await tx.query(
        `UPDATE live_writers
         SET cloud_undo_log = $2, cloud_undo_prev = $3, cloud_undo_after = $4, cloud_undo_page = $5,
             cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL,
             cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL,
             cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL,
             cloud_edit_count = cloud_edit_count + 1
         WHERE user_id = $1`,
        [scope.userId, ready.logId, ready.hash, after, id],
      );
      await audit(tx, scope.userId, "delete", id, { notebook_id: ready.notebookId }, now);
      return { ok: true, deleted: true, page_id: id };
    } catch (err) {
      if (err instanceof NotFound && writer.cloud_undo_page === id && !writer.cloud_undo_dest_log) {
        return { ok: true, deleted: false, page_id: id };
      }
      throw err;
    }
  });
}

/** Undo the single most recent cloud structure edit (page delete, page move, or notebook place). */
export async function undoDelete(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawId: string,
  now = Date.now(),
): Promise<{ ok: true; restored: boolean; page_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawId, "page");
  return withUserLock(db, scope, async (tx) => {
    const undo = await requireCloudWriterTx(tx, scope.userId, now);
    if (undo.cloud_undo_page !== id) throw new NotFound("page not found");

    if (undo.cloud_undo_nb_position != null || undo.cloud_undo_nb_after_position != null) {
      const nb = (
        await tx.query<{ parent_id: string | null; position: string }>(
          "SELECT parent_id, position FROM notebooks WHERE id = $1",
          [id],
        )
      ).rows[0];
      if (!nb) throw new NotFound("notebook not found");
      if (
        nb.position === undo.cloud_undo_nb_position &&
        (nb.parent_id ?? null) === (undo.cloud_undo_nb_parent ?? null)
      ) {
        return { ok: true, restored: false, page_id: id };
      }
      if (
        nb.position !== undo.cloud_undo_nb_after_position ||
        (nb.parent_id ?? null) !== (undo.cloud_undo_nb_after_parent ?? null)
      ) {
        throw new BadRequest("Undo refused: the notebook changed after this place.");
      }
      await tx.query(
        `UPDATE notebooks SET parent_id = $2, position = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
        [id, undo.cloud_undo_nb_parent ?? null, undo.cloud_undo_nb_position, now],
      );
    } else {
      if (!undo.cloud_undo_log || !undo.cloud_undo_prev) throw new NotFound("page not found");
      const src = (
        await tx.query<{ ink_hash: string | null; ink_bytes: number; rev: number }>(
          "SELECT ink_hash, ink_bytes, rev FROM notebook_logs WHERE id = $1",
          [undo.cloud_undo_log],
        )
      ).rows[0];
      if (src?.ink_hash === undo.cloud_undo_prev && !undo.cloud_undo_dest_log) {
        return { ok: true, restored: false, page_id: id };
      }
      if (src?.ink_hash !== undo.cloud_undo_after) {
        throw new BadRequest("Undo refused: the notebook changed after this edit.");
      }
      if (undo.cloud_undo_dest_log) {
        if (!undo.cloud_undo_dest_prev) {
          throw new BadRequest("Undo refused: destination snapshot missing.");
        }
        await restoreLogTx(
          tx,
          storage,
          scope.userId,
          undo.cloud_undo_dest_log,
          undo.cloud_undo_dest_after ?? null,
          undo.cloud_undo_dest_prev,
          "Undo refused: the destination changed after this move.",
          now,
        );
      }
      await restoreLogTx(
        tx,
        storage,
        scope.userId,
        undo.cloud_undo_log,
        undo.cloud_undo_after ?? null,
        undo.cloud_undo_prev,
        "Undo refused: the notebook changed after this edit.",
        now,
      );
    }

    await tx.query(`UPDATE live_writers SET ${CLEAR_UNDO_SQL} WHERE user_id = $1`, [scope.userId]);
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
): Promise<{ ok: true; page_id: string; after_id: string | null; order: string[] }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  const after = afterId && UUID.test(afterId) ? afterId.toLowerCase() : null;
  if (afterId && !after) throw new BadRequest("after_id must be a page id or null");
  return withUserLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const ready = await findLog(tx, storage, scope.userId, id);
    if (after && !ready.ids.includes(after)) throw new NotFound("after page not found");
    if (after === id) return { ok: true, page_id: id, after_id: after, order: ready.ids };
    const without = ready.ids.filter((x) => x !== id);
    const at = after === null ? 0 : without.indexOf(after) + 1;
    const next = without.slice();
    next.splice(at, 0, id);
    if (next.join() === ready.ids.join()) return { ok: true, page_id: id, after_id: after, order: ready.ids };
    await rewriteLog(tx, storage, scope.userId, ready, next, now);
    await tx.query(
      `UPDATE live_writers
       SET ${CLEAR_UNDO_SQL},
           cloud_edit_count = cloud_edit_count + 1
       WHERE user_id = $1`,
      [scope.userId],
    );
    await audit(tx, scope.userId, "reorder", id, { after_id: after, order: next }, now);
    return { ok: true, page_id: id, after_id: after, order: next };
  });
}

/** Move one page to another notebook. Destination is written before source loses the page; undo restores both. */
export async function movePage(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawPageId: string,
  destNotebook: string,
  beforeId: string | null,
  now = Date.now(),
): Promise<{ ok: true; page_id: string; notebook_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  const scratch = destNotebook === "scratchpad";
  if (!scratch && !UUID.test(destNotebook)) throw new NotFound("notebook not found");
  const destId = scratch ? null : destNotebook.toLowerCase();
  const before = beforeId && UUID.test(beforeId) ? beforeId.toLowerCase() : null;
  if (beforeId && !before) throw new BadRequest("before_id must be a page id or null");
  return withUserLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const source = await findLog(tx, storage, scope.userId, id);
    if (source.notebookId === destId) throw new BadRequest("Move needs a different notebook.");
    const dest = await logForNotebook(tx, storage, scope.userId, destId);
    if (before && !dest.ids.includes(before)) throw new NotFound("before page not found");

    const sourcePaper = replayZdl(await storage.get(source.hash));
    const destPaper = replayZdl(await storage.get(dest.hash));
    const piece = paperSlice(sourcePaper, id);
    const nextDest = insertSlice(destPaper, piece, before);
    const left = source.ids.filter((x) => x !== id);
    const nextSource: ZdlPaper =
      left.length === 0 ? { ...sourcePaper, slices: [], strokes: [] } : materializePages(sourcePaper, left);

    const destPut = await putPaper(tx, storage, scope.userId, dest, nextDest, "cloud_move_dest", now);
    const sourcePut = await putPaper(tx, storage, scope.userId, source, nextSource, "cloud_move_src", now);
    const destIds = readSliceIndex(destPut.out).map((s) => s.id);
    const sourceIds = readSliceIndex(sourcePut.out).map((s) => s.id);
    if (!destIds.includes(id) || sourceIds.includes(id)) {
      throw new BadRequest("Move refused: page did not land in the destination.");
    }

    await tx.query(
      `UPDATE live_writers
       SET cloud_undo_log = $2, cloud_undo_prev = $3, cloud_undo_after = $4, cloud_undo_page = $5,
           cloud_undo_dest_log = $6, cloud_undo_dest_prev = $7, cloud_undo_dest_after = $8,
           cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL,
           cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL,
           cloud_edit_count = cloud_edit_count + 1
       WHERE user_id = $1`,
      [scope.userId, source.logId, source.hash, sourcePut.hash, id, dest.logId, dest.hash, destPut.hash],
    );
    await audit(tx, scope.userId, "move", id, { from: source.notebookId, to: destId, before_id: before }, now);
    return { ok: true, page_id: id, notebook_id: destId ?? "scratchpad" };
  });
}

function isAbove(rows: Map<string, { id: string; parent_id: string | null }>, id: string, from: string): boolean {
  const seen = new Set<string>();
  let cursor: string | null = from;
  while (cursor && rows.has(cursor) && !seen.has(cursor)) {
    seen.add(cursor);
    if (cursor === id) return true;
    cursor = rows.get(cursor)?.parent_id ?? null;
  }
  return false;
}

function shownParent(rows: Map<string, { id: string; parent_id: string | null }>, id: string): string | null {
  const row = rows.get(id);
  if (!row?.parent_id || !rows.has(row.parent_id) || isAbove(rows, id, row.parent_id)) return null;
  return row.parent_id;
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
  return withUserLock(db, scope, async (tx) => {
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
    await tx.query(
      `UPDATE notebooks SET parent_id = $2, position = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
      [id, parent, position, now],
    );
    await tx.query(
      `UPDATE live_writers
       SET cloud_undo_page = $2, cloud_undo_nb_parent = $3, cloud_undo_nb_position = $4,
           cloud_undo_nb_after_parent = $5, cloud_undo_nb_after_position = $6,
           cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL,
           cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL,
           cloud_edit_count = cloud_edit_count + 1
       WHERE user_id = $1`,
      [scope.userId, id, row.parent_id, row.position, parent, position],
    );
    await audit(tx, scope.userId, "place_notebook", id, { parent_id: parent, before_id: before }, now);
    return { ok: true, notebook_id: id, parent_id: parent, position };
  });
}

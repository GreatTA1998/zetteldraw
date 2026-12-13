/**
 * Shared cloud-live structure mutations (delete, undo, reorder, cross-notebook move, notebook place).
 * Serialized on the same per-user lock as lease & push (I-1), records replaced
 * log hashes in notebook_log_versions (I-5), and uses storage.size() on undo
 * to avoid buffering large blobs in Worker isolate RAM.
 */

import { encodeCompact, movePageLogs, PAGE_WIDTH_PX, pageDeleteTear, readSliceIndex, reorderPageLog } from "../../zdl/dist/zdl.js";
import { requireCloudWriterTx, withUserTryLock } from "./lease.js";
import { assertWritablePosition, lastOrderKey, orderNeighbor, positionBetween } from "./order.js";
import { cleanNotebookTitle, isAbove, shownParent } from "./tree.js";
import { listPages } from "./web-reads.js";
import { insertOwnedRow, recordLogVersionTx } from "./sync-core.js";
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

/** One Ready log. The free sync instance OOMs if a write downloads the whole library. */
export const STRUCTURE_LOG_BUDGET = 48 * 1024 * 1024;

interface ReadyLog {
  logId: string;
  hash: string;
  bytes: number;
  rev: number;
  ids: string[];
  notebookId: string | null;
  log: Uint8Array;
}

const CLEAR_UNDO_SQL = `cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL,
  cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL,
  cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL,
  cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL`;

function parseUuid(raw: string, label: string): string {
  if (!UUID.test(raw)) throw new NotFound(`${label} not found`);
  return raw.toLowerCase();
}

function notebookKey(raw: string): string | null {
  if (raw === "scratchpad") return null;
  return parseUuid(raw, "notebook");
}

function assertLogBudget(bytes: number): void {
  if (bytes > STRUCTURE_LOG_BUDGET) {
    throw new BadRequest("Notebook log is too large to rewrite on this server.");
  }
}

async function findLog(
  tx: SqlClient,
  storage: BlobStore,
  userId: string,
  pageId: string,
  notebook?: string | null,
): Promise<ReadyLog> {
  if (notebook !== undefined) {
    const ready = await logForNotebook(tx, storage, userId, notebookKey(notebook ?? "scratchpad"));
    if (!ready.ids.includes(pageId)) throw new NotFound("page not found");
    return ready;
  }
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
    assertLogBudget(Number(log.ink_bytes ?? 0));
    const bytes = await storage.get(log.ink_hash);
    const ids = readSliceIndex(bytes).map((s) => s.id);
    if (ids.includes(pageId)) {
      return {
        logId: log.id,
        hash: log.ink_hash,
        bytes: Number(log.ink_bytes ?? 0),
        rev: Number(log.rev),
        ids,
        notebookId: log.notebook_id,
        log: bytes,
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
  assertLogBudget(Number(log.ink_bytes ?? 0));
  const logBytes = await storage.get(log.ink_hash);
  const ids = readSliceIndex(logBytes).map((s) => s.id);
  return {
    logId: log.id,
    hash: log.ink_hash,
    bytes: Number(log.ink_bytes ?? 0),
    rev: Number(log.rev),
    ids,
    notebookId: log.notebook_id,
    log: logBytes,
  };
}

async function putLog(
  tx: SqlClient,
  storage: BlobStore,
  userId: string,
  ready: ReadyLog,
  out: Uint8Array,
  source: "cloud_move_dest" | "cloud_move_src" | "cloud_structure",
  now: number,
): Promise<{ hash: string; out: Uint8Array }> {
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

async function sha256Joined(head: Uint8Array, tail: Uint8Array): Promise<string> {
  const Digest = (globalThis as { DigestStream?: new (algorithm: string) => {
    digest: Promise<ArrayBuffer>;
    getWriter(): { write(chunk: Uint8Array): Promise<void>; close(): Promise<void> };
  } }).DigestStream;
  if (!Digest) {
    const out = new Uint8Array(head.byteLength + tail.byteLength);
    out.set(head, 0);
    out.set(tail, head.byteLength);
    return sha256Hex(out);
  }
  const digest = new Digest("SHA-256");
  const writer = digest.getWriter();
  await writer.write(head);
  await writer.write(tail);
  await writer.close();
  return [...new Uint8Array(await digest.digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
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
  notebook?: string | null,
): Promise<{ ok: true; deleted: boolean; page_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  return withUserTryLock(db, scope, async (tx) => {
    const writer = await requireCloudWriterTx(tx, scope.userId, now);
    try {
      const ready = await findLog(tx, storage, scope.userId, id, notebook);
      const live = ready.ids.filter((x) => x !== id);
      const tear = pageDeleteTear(ready.log, id);
      if (live.length !== ready.ids.length - 1) {
        throw new BadRequest("structure write refused: torn log page set mismatch");
      }
      const after = await sha256Joined(ready.log, tear);
      if (storage.putJoined) await storage.putJoined(after, ready.log, tear);
      else {
        const out = new Uint8Array(ready.log.byteLength + tear.byteLength);
        out.set(ready.log, 0);
        out.set(tear, ready.log.byteLength);
        await storage.put(after, out);
      }
      const outBytes = ready.log.byteLength + tear.byteLength;
      ready.log = tear.subarray(0, 0);
      await recordLogVersionTx(tx, {
        logId: ready.logId,
        userId: scope.userId,
        inkHash: ready.hash,
        inkBytes: ready.bytes,
        replacedByHash: after,
        source: "cloud_structure",
        rev: ready.rev,
        now,
      });
      await tx.query(
        `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
        [ready.logId, after, outBytes, now],
      );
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

/** Undo the open page-delete slot. Move, reorder, and place do not leave an undo. */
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
    if (undo.cloud_undo_page !== id) throw new NotFound("page not found");
    if (undo.cloud_undo_dest_log || undo.cloud_undo_nb_position != null || undo.cloud_undo_nb_after_position != null) {
      throw new NotFound("page not found");
    }
    if (!undo.cloud_undo_log || !undo.cloud_undo_prev) throw new NotFound("page not found");
    const src = (
      await tx.query<{ ink_hash: string | null; ink_bytes: number; rev: number }>(
        "SELECT ink_hash, ink_bytes, rev FROM notebook_logs WHERE id = $1",
        [undo.cloud_undo_log],
      )
    ).rows[0];
    if (src?.ink_hash === undo.cloud_undo_prev) {
      return { ok: true, restored: false, page_id: id };
    }
    if (src?.ink_hash !== undo.cloud_undo_after) {
      throw new BadRequest("Undo refused: the notebook changed after this delete.");
    }
    await restoreLogTx(
      tx,
      storage,
      scope.userId,
      undo.cloud_undo_log,
      undo.cloud_undo_after ?? null,
      undo.cloud_undo_prev,
      "Undo refused: the notebook changed after this delete.",
      now,
    );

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
  notebook?: string | null,
): Promise<{ ok: true; page_id: string; after_id: string | null; order: string[] }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  const after = afterId && UUID.test(afterId) ? afterId.toLowerCase() : null;
  if (afterId && !after) throw new BadRequest("after_id must be a page id or null");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const ready = await findLog(tx, storage, scope.userId, id, notebook);
    if (after && !ready.ids.includes(after)) throw new NotFound("after page not found");
    if (after === id) {
      await tx.query(`UPDATE live_writers SET ${CLEAR_UNDO_SQL} WHERE user_id = $1`, [scope.userId]);
      return { ok: true, page_id: id, after_id: after, order: ready.ids };
    }
    const without = ready.ids.filter((x) => x !== id);
    const at = after === null ? 0 : without.indexOf(after) + 1;
    const next = without.slice();
    next.splice(at, 0, id);
    if (next.join() === ready.ids.join()) {
      await tx.query(`UPDATE live_writers SET ${CLEAR_UNDO_SQL} WHERE user_id = $1`, [scope.userId]);
      return { ok: true, page_id: id, after_id: after, order: ready.ids };
    }
    const out = reorderPageLog(ready.log, id, next.indexOf(id));
    ready.log = out.subarray(0, 0);
    const ids = readSliceIndex(out).map((s) => s.id);
    if (ids.length !== next.length || ids.some((page, i) => page !== next[i])) {
      throw new BadRequest("structure write refused: torn log page set mismatch");
    }
    await putLog(tx, storage, scope.userId, ready, out, "cloud_structure", now);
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

/** Move one page to another notebook. Destination is written before source loses the page. */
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
    const source = await findLog(tx, storage, scope.userId, id, sourceNotebook);
    if (source.notebookId === destId) throw new BadRequest("Move needs a different notebook.");
    const dest = await logForNotebook(tx, storage, scope.userId, destId);
    if (before && !dest.ids.includes(before)) throw new NotFound("before page not found");

    const moved = movePageLogs(source.log, dest.log, id, before);
    source.log = moved.source.subarray(0, 0);
    dest.log = moved.dest.subarray(0, 0);
    const destPut = await putLog(tx, storage, scope.userId, dest, moved.dest, "cloud_move_dest", now);
    const sourcePut = await putLog(tx, storage, scope.userId, source, moved.source, "cloud_move_src", now);
    const destIds = readSliceIndex(destPut.out).map((s) => s.id);
    const sourceIds = readSliceIndex(sourcePut.out).map((s) => s.id);
    if (!destIds.includes(id) || sourceIds.includes(id)) {
      throw new BadRequest("Move refused: page did not land in the destination.");
    }

    await tx.query(
      `UPDATE live_writers
       SET ${CLEAR_UNDO_SQL},
           cloud_edit_count = cloud_edit_count + 1
       WHERE user_id = $1`,
      [scope.userId],
    );
    await audit(tx, scope.userId, "move", id, { from: source.notebookId, to: destId, before_id: before }, now);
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
    const positions = siblings.map((r) => r.position);
    const left = at > 0 ? orderNeighbor(positions, at - 1, -1) : null;
    const right = at < siblings.length ? orderNeighbor(positions, at, 1) : null;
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
    assertWritablePosition(position);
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

function paperSize(bytes: Uint8Array): { pageWidth: number; sliceHeight: number } {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  if (view.byteLength < 12) return { pageWidth: PAGE_WIDTH_PX, sliceHeight: 1420 };
  if (view.getUint8(3) === 2) return { pageWidth: view.getInt32(4), sliceHeight: view.getInt32(8) };
  return { pageWidth: PAGE_WIDTH_PX, sliceHeight: view.getInt32(4) };
}

async function bumpWriter(tx: SqlClient, userId: string) {
  await tx.query(`UPDATE live_writers SET cloud_edit_count = cloud_edit_count + 1 WHERE user_id = $1`, [userId]);
}

/** One notebook write for the web doors. Place stays the existing tree op. */
export async function applyNotebookWrite(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  action: string,
  id: string | null,
  body: Record<string, unknown>,
) {
  if (action === "create") {
    if (typeof body.title !== "string") throw new BadRequest("title is required");
    if (body.parent_id != null && typeof body.parent_id !== "string") {
      throw new BadRequest("parent_id must be a notebook id or null");
    }
    return createNotebook(db, storage, scope, body.title, typeof body.parent_id === "string" ? body.parent_id : null);
  }
  if (!id) throw new NotFound("notebook not found");
  if (action === "place") {
    if (body.parent_id != null && typeof body.parent_id !== "string") {
      throw new BadRequest("parent_id must be a notebook id or null");
    }
    if (body.before_id != null && typeof body.before_id !== "string") {
      throw new BadRequest("before_id must be a notebook id or null");
    }
    return placeNotebook(
      db,
      scope,
      id,
      typeof body.parent_id === "string" ? body.parent_id : null,
      typeof body.before_id === "string" ? body.before_id : null,
    );
  }
  if (action === "rename") {
    if (typeof body.title !== "string") throw new BadRequest("title is required");
    return renameNotebook(db, scope, id, body.title);
  }
  if (action === "archive") {
    if (typeof body.archived !== "boolean") throw new BadRequest("archived must be true or false");
    return setNotebookArchived(db, scope, id, body.archived);
  }
  if (action === "delete") return deleteNotebook(db, storage, scope, id);
  throw new NotFound("notebook write not found");
}

/** Create a notebook and an empty Ready log so the web can list it and move pages into it. */
export async function createNotebook(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  title: string,
  parentId: string | null,
  now = Date.now(),
): Promise<{ ok: true; notebook_id: string; title: string; parent_id: string | null }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const clean = cleanNotebookTitle(title);
  if (!clean) throw new BadRequest("Notebook name is required.");
  const parent = parentId && UUID.test(parentId) ? parentId.toLowerCase() : null;
  if (parentId && !parent) throw new BadRequest("parent_id must be a notebook id or null");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const own = ownedByUserSql("notebooks", "n", 1);
    const all = await tx.query<{ id: string; parent_id: string | null; position: string }>(
      `SELECT n.id, n.parent_id, n.position FROM notebooks n WHERE n.deleted_at IS NULL AND ${own} ORDER BY n.position, n.id`,
      [scope.userId],
    );
    if (parent && !all.rows.some((r) => r.id === parent)) throw new NotFound("parent notebook not found");
    const last = lastOrderKey(all.rows.map((row) => row.position));
    const id = crypto.randomUUID();
    const position = positionBetween(last, null);
    await insertOwnedRow(tx, "notebooks", { id, title: clean, position, parent_id: parent, created_at: now, updated_at: now, deleted_at: null, archived: false }, scope);
    let size = { pageWidth: PAGE_WIDTH_PX, sliceHeight: 1420 };
    try {
      size = paperSize((await logForNotebook(tx, storage, scope.userId, null)).log);
    } catch (err) {
      if (!(err instanceof NotFound)) throw err;
    }
    const bytes = encodeCompact({ pageWidth: size.pageWidth, sliceHeight: size.sliceHeight, slices: [], strokes: [] });
    const hash = await sha256Hex(bytes);
    await storage.put(hash, bytes);
    const logId = crypto.randomUUID();
    await insertOwnedRow(tx, "notebook_logs", { id: logId, notebook_id: id, ink_hash: hash, ink_bytes: bytes.byteLength, slice_height: size.sliceHeight, conflict_of: null, created_at: now, updated_at: now, deleted_at: null }, scope);
    await bumpWriter(tx, scope.userId);
    await audit(tx, scope.userId, "create_notebook", id, { title: clean, parent_id: parent }, now);
    return { ok: true, notebook_id: id, title: clean, parent_id: parent };
  });
}

export async function renameNotebook(
  db: SqlRunner,
  scope: SyncScope,
  rawNotebookId: string,
  title: string,
  now = Date.now(),
): Promise<{ ok: true; notebook_id: string; title: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawNotebookId, "notebook");
  const clean = cleanNotebookTitle(title);
  if (!clean) throw new BadRequest("Notebook name is required.");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const own = ownedByUserSql("notebooks", "n", 1);
    const row = (
      await tx.query<{ id: string; title: string }>(
        `SELECT n.id, n.title FROM notebooks n WHERE n.id = $2 AND n.deleted_at IS NULL AND ${own}`,
        [scope.userId, id],
      )
    ).rows[0];
    if (!row) throw new NotFound("notebook not found");
    if (row.title !== clean) {
      await tx.query(
        `UPDATE notebooks SET title = $2, updated_at = $3, rev = nextval('sync_rev') WHERE id = $1`,
        [id, clean, now],
      );
      await bumpWriter(tx, scope.userId);
      await audit(tx, scope.userId, "rename_notebook", id, { title: clean }, now);
    }
    return { ok: true, notebook_id: id, title: clean };
  });
}

export async function setNotebookArchived(
  db: SqlRunner,
  scope: SyncScope,
  rawNotebookId: string,
  archived: boolean,
  now = Date.now(),
): Promise<{ ok: true; notebook_id: string; archived: boolean }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawNotebookId, "notebook");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const own = ownedByUserSql("notebooks", "n", 1);
    const row = (
      await tx.query<{ id: string; archived: boolean }>(
        `SELECT n.id, n.archived FROM notebooks n WHERE n.id = $2 AND n.deleted_at IS NULL AND ${own}`,
        [scope.userId, id],
      )
    ).rows[0];
    if (!row) throw new NotFound("notebook not found");
    if (Boolean(row.archived) !== archived) {
      await tx.query(
        `UPDATE notebooks SET archived = $2, updated_at = $3, rev = nextval('sync_rev') WHERE id = $1`,
        [id, archived, now],
      );
      await bumpWriter(tx, scope.userId);
      await audit(tx, scope.userId, archived ? "archive_notebook" : "unarchive_notebook", id, { archived }, now);
    }
    return { ok: true, notebook_id: id, archived };
  });
}

/** Return every Ready page to Scratchpad, then tombstone. Refuse the tombstone if any page is still here. */
export async function deleteNotebook(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawNotebookId: string,
  now = Date.now(),
): Promise<{ ok: true; notebook_id: string; moved: number }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawNotebookId, "notebook");
  const pages = await listPages(db, id, scope, storage, false);
  for (const page of pages) {
    await movePage(db, storage, scope, page.id, "scratchpad", null, now, id);
  }
  const left = await listPages(db, id, scope, storage, false);
  if (left.length > 0) throw new BadRequest("Delete refused: pages were not returned to Scratchpad.");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const own = ownedByUserSql("notebooks", "n", 1);
    const row = (
      await tx.query<{ id: string; parent_id: string | null }>(
        `SELECT n.id, n.parent_id FROM notebooks n WHERE n.id = $2 AND n.deleted_at IS NULL AND ${own}`,
        [scope.userId, id],
      )
    ).rows[0];
    if (!row) throw new NotFound("notebook not found");
    await tx.query(
      `UPDATE notebooks SET deleted_at = $2, updated_at = $2, rev = nextval('sync_rev') WHERE id = $1`,
      [id, now],
    );
    await tx.query(
      `UPDATE notebooks SET parent_id = $2, updated_at = $3, rev = nextval('sync_rev') WHERE parent_id = $1 AND deleted_at IS NULL`,
      [id, row.parent_id, now],
    );
    await bumpWriter(tx, scope.userId);
    await audit(tx, scope.userId, "delete_notebook", id, { moved: pages.length }, now);
    return { ok: true, notebook_id: id, moved: pages.length };
  });
}

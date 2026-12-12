/**
 * Shared cloud-live structure mutations (delete, undo, reorder).
 * Serialized on the same per-user lock as lease & push (I-1), records replaced
 * log hashes in notebook_log_versions (I-5), and uses storage.size() on undo
 * to avoid buffering large blobs in Worker isolate RAM.
 */

import { encodeCompact, materializePages, readSliceIndex, replayZdl } from "../../zdl/dist/zdl.js";
import { requireCloudWriterTx, withUserLock } from "./lease.js";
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

function parsePageId(raw: string): string {
  if (!UUID.test(raw)) throw new NotFound("page not found");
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
  const out = encodeCompact(materializePages(replayZdl(await storage.get(ready.hash)), live));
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
  const id = parsePageId(rawPageId);
  return withUserLock(db, scope, async (tx) => {
    const writer = await requireCloudWriterTx(tx, scope.userId, now);
    try {
      const ready = await findLog(tx, storage, scope.userId, id);
      const after = await rewriteLog(tx, storage, scope.userId, ready, ready.ids.filter((x) => x !== id), now);
      await tx.query(
        `UPDATE live_writers
         SET cloud_undo_log = $2, cloud_undo_prev = $3, cloud_undo_after = $4, cloud_undo_page = $5,
             cloud_edit_count = cloud_edit_count + 1
         WHERE user_id = $1`,
        [scope.userId, ready.logId, ready.hash, after, id],
      );
      await audit(tx, scope.userId, "delete", id, { notebook_id: ready.notebookId }, now);
      return { ok: true, deleted: true, page_id: id };
    } catch (err) {
      if (err instanceof NotFound && writer.cloud_undo_page === id) {
        return { ok: true, deleted: false, page_id: id };
      }
      throw err;
    }
  });
}

export async function undoDelete(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawPageId: string,
  now = Date.now(),
): Promise<{ ok: true; restored: boolean; page_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parsePageId(rawPageId);
  return withUserLock(db, scope, async (tx) => {
    const undo = await requireCloudWriterTx(tx, scope.userId, now);
    if (!undo.cloud_undo_log || !undo.cloud_undo_prev || undo.cloud_undo_page !== id) {
      throw new NotFound("page not found");
    }
    const log = (
      await tx.query<{ ink_hash: string | null; ink_bytes: number; rev: number }>(
        "SELECT ink_hash, ink_bytes, rev FROM notebook_logs WHERE id = $1",
        [undo.cloud_undo_log],
      )
    ).rows[0];
    if (log?.ink_hash === undo.cloud_undo_prev) return { ok: true, restored: false, page_id: id };
    if (log?.ink_hash !== undo.cloud_undo_after) {
      throw new BadRequest("Undo refused: the notebook changed after this delete.");
    }
    const prevBytes = storage.size
      ? await storage.size(undo.cloud_undo_prev)
      : (await storage.get(undo.cloud_undo_prev)).byteLength;
    if (prevBytes === null) {
      throw new BadRequest("Undo refused: previous ink blob missing from storage.");
    }
    await recordLogVersionTx(tx, {
      logId: undo.cloud_undo_log,
      userId: scope.userId,
      inkHash: log.ink_hash!,
      inkBytes: Number(log.ink_bytes ?? 0),
      replacedByHash: undo.cloud_undo_prev,
      source: "cloud_undo",
      rev: Number(log.rev),
      now,
    });
    await tx.query(
      `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
      [undo.cloud_undo_log, undo.cloud_undo_prev, prevBytes, now],
    );
    await tx.query(
      `UPDATE live_writers
       SET cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL
       WHERE user_id = $1`,
      [scope.userId],
    );
    await audit(tx, scope.userId, "undo_delete", id, {}, now);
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
  const id = parsePageId(rawPageId);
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
       SET cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL,
           cloud_edit_count = cloud_edit_count + 1
       WHERE user_id = $1`,
      [scope.userId],
    );
    await audit(tx, scope.userId, "reorder", id, { after_id: after, order: next }, now);
    return { ok: true, page_id: id, after_id: after, order: next };
  });
}

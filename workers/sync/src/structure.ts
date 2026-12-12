import type postgres from "postgres";
import { encodeCompact, materializePages, readSliceIndex, replayZdl } from "../../../shared/zdl/dist/zdl.js";
import { sha256Hex, type InkStore } from "./ink";
import { assertCloudLive, NotLiveWriter } from "./writer";

type Sql = ReturnType<typeof postgres>;
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export class NotFound extends Error {
  constructor(message: string) {
    super(message);
    this.name = "NotFound";
  }
}

interface Ready {
  logId: string;
  hash: string;
  ids: string[];
  notebookId: string | null;
}

async function withCloud<T>(sql: Sql, userId: string, fn: (tx: Sql) => Promise<T>): Promise<T> {
  return sql.begin(async (tx) => {
    await tx`SELECT pg_advisory_xact_lock(7144)`;
    await assertCloudLive(tx as unknown as Sql, userId);
    return fn(tx as unknown as Sql);
  }) as Promise<T>;
}

async function findLog(sql: Sql, ink: InkStore, userId: string, pageId: string): Promise<Ready> {
  const logs = await sql<{ id: string; notebook_id: string | null; ink_hash: string }[]>`
    SELECT l.id, l.notebook_id, l.ink_hash FROM notebook_logs l
    WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL
      AND EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = 'notebook_logs' AND o.row_id = l.id AND o.user_id = ${userId})`;
  for (const log of logs) {
    const ids = readSliceIndex(await ink.get(log.ink_hash)).map((s) => s.id);
    if (ids.includes(pageId)) return { logId: log.id, hash: log.ink_hash, ids, notebookId: log.notebook_id };
  }
  throw new NotFound("page not found");
}

async function rewrite(sql: Sql, ink: InkStore, ready: Ready, live: string[], now: number): Promise<string> {
  if (live.length === 0) throw new Error("A notebook must keep at least one page.");
  if (live.length !== new Set(live).size || live.some((id) => !ready.ids.includes(id))) {
    throw new Error("structure write refused: page set would change");
  }
  if (live.length === ready.ids.length && live.every((id, i) => id === ready.ids[i])) return ready.hash;
  const out = encodeCompact(materializePages(replayZdl(await ink.get(ready.hash)), live));
  const ids = readSliceIndex(out).map((s) => s.id);
  if (ids.length !== live.length || ids.some((id, i) => id !== live[i])) {
    throw new Error("structure write refused: compacted log page set mismatch");
  }
  const hash = await sha256Hex(out);
  await ink.put(hash, out);
  await sql`
    UPDATE notebook_logs SET ink_hash = ${hash}, ink_bytes = ${out.byteLength}, updated_at = ${now}, rev = nextval('sync_rev')
    WHERE id = ${ready.logId}`;
  return hash;
}

async function audit(sql: Sql, userId: string, kind: string, pageId: string, payload: unknown, now: number) {
  await sql`
    INSERT INTO structure_ops (id, user_id, kind, page_id, payload, created_at)
    VALUES (${crypto.randomUUID()}, ${userId}, ${kind}, ${pageId}, ${sql.json(payload as never)}, ${now})`;
}

function pageId(raw: string): string {
  if (!UUID.test(raw)) throw new NotFound("page not found");
  return raw.toLowerCase();
}

export async function deletePage(sql: Sql, ink: InkStore, userId: string, raw: string, now = Date.now()) {
  const id = pageId(raw);
  return withCloud(sql, userId, async (tx) => {
    const undo = await tx<{ cloud_undo_page: string | null }[]>`SELECT cloud_undo_page FROM live_writers WHERE user_id = ${userId}`;
    try {
      const ready = await findLog(tx, ink, userId, id);
      const after = await rewrite(tx, ink, ready, ready.ids.filter((x) => x !== id), now);
      await tx`UPDATE live_writers SET cloud_undo_log = ${ready.logId}, cloud_undo_prev = ${ready.hash},
        cloud_undo_after = ${after}, cloud_undo_page = ${id} WHERE user_id = ${userId}`;
      await tx`UPDATE live_writers SET cloud_edit_count = cloud_edit_count + 1 WHERE user_id = ${userId}`;
      await audit(tx, userId, "delete", id, { notebook_id: ready.notebookId }, now);
      return { ok: true, deleted: true, page_id: id };
    } catch (err) {
      if (err instanceof NotFound && undo[0]?.cloud_undo_page === id) return { ok: true, deleted: false, page_id: id };
      throw err;
    }
  });
}

export async function undoDelete(sql: Sql, ink: InkStore, userId: string, raw: string, now = Date.now()) {
  const id = pageId(raw);
  return withCloud(sql, userId, async (tx) => {
    const rows = await tx<{
      cloud_undo_log: string | null;
      cloud_undo_prev: string | null;
      cloud_undo_after: string | null;
      cloud_undo_page: string | null;
    }[]>`SELECT cloud_undo_log, cloud_undo_prev, cloud_undo_after, cloud_undo_page FROM live_writers WHERE user_id = ${userId}`;
    const undo = rows[0];
    if (!undo?.cloud_undo_log || !undo.cloud_undo_prev || undo.cloud_undo_page !== id) throw new NotFound("page not found");
    const log = await tx<{ ink_hash: string | null }[]>`SELECT ink_hash FROM notebook_logs WHERE id = ${undo.cloud_undo_log}`;
    if (log[0]?.ink_hash === undo.cloud_undo_prev) return { ok: true, restored: false, page_id: id };
    if (log[0]?.ink_hash !== undo.cloud_undo_after) throw new Error("Undo refused: the notebook changed after this delete.");
    const bytes = await ink.get(undo.cloud_undo_prev);
    await tx`UPDATE notebook_logs SET ink_hash = ${undo.cloud_undo_prev}, ink_bytes = ${bytes.byteLength},
      updated_at = ${now}, rev = nextval('sync_rev') WHERE id = ${undo.cloud_undo_log}`;
    await tx`UPDATE live_writers SET cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL
      WHERE user_id = ${userId}`;
    await audit(tx, userId, "undo_delete", id, {}, now);
    return { ok: true, restored: true, page_id: id };
  });
}

export async function reorderPage(sql: Sql, ink: InkStore, userId: string, raw: string, afterId: string | null, now = Date.now()) {
  const id = pageId(raw);
  const after = afterId && UUID.test(afterId) ? afterId.toLowerCase() : null;
  if (afterId && !after) throw new Error("after_id must be a page id or null");
  return withCloud(sql, userId, async (tx) => {
    const ready = await findLog(tx, ink, userId, id);
    if (after && !ready.ids.includes(after)) throw new NotFound("after page not found");
    if (after === id) return { ok: true, page_id: id, after_id: after, order: ready.ids };
    const without = ready.ids.filter((x) => x !== id);
    const at = after === null ? 0 : without.indexOf(after) + 1;
    const next = without.slice();
    next.splice(at, 0, id);
    if (next.join() === ready.ids.join()) return { ok: true, page_id: id, after_id: after, order: ready.ids };
    await rewrite(tx, ink, ready, next, now);
    await tx`UPDATE live_writers SET cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL
      WHERE user_id = ${userId}`;
    await tx`UPDATE live_writers SET cloud_edit_count = cloud_edit_count + 1 WHERE user_id = ${userId}`;
    await audit(tx, userId, "reorder", id, { after_id: after, order: next }, now);
    return { ok: true, page_id: id, after_id: after, order: next };
  });
}

export { NotLiveWriter };

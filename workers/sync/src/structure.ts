import { generateKeyBetween } from "fractional-indexing";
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

function between(a: string | null, b: string | null): string {
  return generateKeyBetween(a, b);
}

async function readyLog(sql: Sql, ink: InkStore, userId: string, notebookId: string | null) {
  const rows = notebookId === null
    ? await sql<{ id: string; ink_hash: string | null }[]>`
        SELECT l.id, l.ink_hash FROM notebook_logs l
        WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.notebook_id IS NULL
          AND EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = 'notebook_logs' AND o.row_id = l.id AND o.user_id = ${userId})
        ORDER BY l.updated_at DESC, l.rev DESC LIMIT 1`
    : await sql<{ id: string; ink_hash: string | null }[]>`
        SELECT l.id, l.ink_hash FROM notebook_logs l
        WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.notebook_id = ${notebookId}
          AND EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = 'notebook_logs' AND o.row_id = l.id AND o.user_id = ${userId})
        ORDER BY l.updated_at DESC, l.rev DESC LIMIT 1`;
  const log = rows[0];
  if (!log?.ink_hash) return null;
  const bytes = await ink.get(log.ink_hash);
  const ids = readSliceIndex(bytes).map((s) => s.id);
  return { id: log.id, hash: log.ink_hash, ids };
}

async function placements(sql: Sql, userId: string, notebookId: string | null) {
  return notebookId === null
    ? sql<{ page_id: string; position: string; deleted_at: number | null }[]>`
        SELECT page_id, position, deleted_at FROM page_placements
        WHERE user_id = ${userId} AND notebook_id IS NULL`
    : sql<{ page_id: string; position: string; deleted_at: number | null }[]>`
        SELECT page_id, position, deleted_at FROM page_placements
        WHERE user_id = ${userId} AND notebook_id = ${notebookId}`;
}

async function ensure(sql: Sql, ink: InkStore, userId: string, notebookId: string | null, now: number) {
  const ready = await readyLog(sql, ink, userId, notebookId);
  if (!ready) throw new NotFound("notebook has no Ready log");
  const existing = await placements(sql, userId, notebookId);
  if (existing.length === 0) {
    let prev: string | null = null;
    for (const id of ready.ids) {
      const pos = between(prev, null);
      await sql`
        INSERT INTO page_placements (user_id, page_id, notebook_id, position, deleted_at, updated_at)
        VALUES (${userId}, ${id}, ${notebookId}, ${pos}, NULL, ${now})
        ON CONFLICT (user_id, page_id) DO NOTHING`;
      prev = pos;
    }
  }
}

async function liveIds(sql: Sql, userId: string, notebookId: string | null): Promise<string[]> {
  const rows = notebookId === null
    ? await sql<{ page_id: string }[]>`
        SELECT page_id FROM page_placements
        WHERE user_id = ${userId} AND notebook_id IS NULL AND deleted_at IS NULL
        ORDER BY position, page_id`
    : await sql<{ page_id: string }[]>`
        SELECT page_id FROM page_placements
        WHERE user_id = ${userId} AND notebook_id = ${notebookId} AND deleted_at IS NULL
        ORDER BY position, page_id`;
  return rows.map((r) => r.page_id);
}

async function locate(sql: Sql, ink: InkStore, userId: string, pageId: string): Promise<string | null> {
  const placed = await sql<{ notebook_id: string | null }[]>`
    SELECT notebook_id FROM page_placements WHERE user_id = ${userId} AND page_id = ${pageId}`;
  if (placed[0]) return placed[0].notebook_id;
  const logs = await sql<{ notebook_id: string | null; ink_hash: string | null }[]>`
    SELECT l.notebook_id, l.ink_hash FROM notebook_logs l
    WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL
      AND EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = 'notebook_logs' AND o.row_id = l.id AND o.user_id = ${userId})`;
  for (const log of logs) {
    if (!log.ink_hash) continue;
    const ids = readSliceIndex(await ink.get(log.ink_hash)).map((s) => s.id);
    if (ids.includes(pageId)) return log.notebook_id;
  }
  throw new NotFound("page not found");
}

async function withCloud<T>(sql: Sql, userId: string, fn: (tx: Sql) => Promise<T>): Promise<T> {
  return sql.begin(async (tx) => {
    await tx`SELECT pg_advisory_xact_lock(7144)`;
    await assertCloudLive(tx as unknown as Sql, userId);
    return fn(tx as unknown as Sql);
  }) as Promise<T>;
}

async function audit(sql: Sql, userId: string, kind: string, pageId: string, payload: unknown, now: number) {
  await sql`
    INSERT INTO structure_ops (id, user_id, kind, page_id, payload, created_at)
    VALUES (${crypto.randomUUID()}, ${userId}, ${kind}, ${pageId}, ${sql.json(payload as never)}, ${now})`;
}

export async function deletePage(sql: Sql, ink: InkStore, userId: string, pageId: string, now = Date.now()) {
  if (!UUID.test(pageId)) throw new NotFound("page not found");
  const id = pageId.toLowerCase();
  return withCloud(sql, userId, async (tx) => {
    const notebookId = await locate(tx, ink, userId, id);
    await ensure(tx, ink, userId, notebookId, now);
    const live = await liveIds(tx, userId, notebookId);
    if (!live.includes(id)) {
      const row = await tx<{ deleted_at: number | null }[]>`
        SELECT deleted_at FROM page_placements WHERE user_id = ${userId} AND page_id = ${id}`;
      if (row[0]?.deleted_at != null) return { ok: true, deleted: false, page_id: id };
      throw new NotFound("page not found");
    }
    if (live.length <= 1) throw new Error("A notebook must keep at least one page.");
    await tx`UPDATE page_placements SET deleted_at = ${now}, updated_at = ${now} WHERE user_id = ${userId} AND page_id = ${id}`;
    await tx`UPDATE live_writers SET cloud_edit_count = cloud_edit_count + 1 WHERE user_id = ${userId}`;
    await audit(tx, userId, "delete", id, { notebook_id: notebookId }, now);
    return { ok: true, deleted: true, page_id: id };
  });
}

export async function undoDelete(sql: Sql, userId: string, pageId: string, now = Date.now()) {
  if (!UUID.test(pageId)) throw new NotFound("page not found");
  const id = pageId.toLowerCase();
  return withCloud(sql, userId, async (tx) => {
    const row = await tx<{ deleted_at: number | null }[]>`
      SELECT deleted_at FROM page_placements WHERE user_id = ${userId} AND page_id = ${id}`;
    if (!row[0]) throw new NotFound("page not found");
    if (row[0].deleted_at == null) return { ok: true, restored: false, page_id: id };
    await tx`UPDATE page_placements SET deleted_at = NULL, updated_at = ${now} WHERE user_id = ${userId} AND page_id = ${id}`;
    await audit(tx, userId, "undo_delete", id, {}, now);
    return { ok: true, restored: true, page_id: id };
  });
}

export async function reorderPage(
  sql: Sql,
  ink: InkStore,
  userId: string,
  pageId: string,
  afterId: string | null,
  now = Date.now(),
) {
  if (!UUID.test(pageId)) throw new NotFound("page not found");
  const id = pageId.toLowerCase();
  const after = afterId && UUID.test(afterId) ? afterId.toLowerCase() : null;
  if (afterId && !after) throw new Error("after_id must be a page id or null");
  return withCloud(sql, userId, async (tx) => {
    const notebookId = await locate(tx, ink, userId, id);
    await ensure(tx, ink, userId, notebookId, now);
    const live = await liveIds(tx, userId, notebookId);
    if (!live.includes(id)) throw new NotFound("page not found");
    if (after && !live.includes(after)) throw new NotFound("after page not found");
    if (after === id) return { ok: true, page_id: id, after_id: after, order: live };
    const without = live.filter((x) => x !== id);
    const at = after === null ? 0 : without.indexOf(after) + 1;
    const next = without.slice();
    next.splice(at, 0, id);
    if (next.length !== live.length || new Set(next).size !== live.length) {
      throw new Error("reorder refused: page set would change");
    }
    const prev = at === 0 ? null : next[at - 1];
    const following = next[at + 1] ?? null;
    const posRows = await tx<{ page_id: string; position: string }[]>`
      SELECT page_id, position FROM page_placements
      WHERE user_id = ${userId} AND page_id IN ${tx([prev, following].filter((x): x is string => !!x))}`;
    const pos = new Map(posRows.map((r) => [r.page_id, r.position]));
    const position = between(prev ? pos.get(prev) ?? null : null, following ? pos.get(following) ?? null : null);
    await tx`UPDATE page_placements SET position = ${position}, updated_at = ${now} WHERE user_id = ${userId} AND page_id = ${id}`;
    const order = await liveIds(tx, userId, notebookId);
    if (order.join() !== next.join()) throw new Error("reorder refused: order did not match");
    await tx`UPDATE live_writers SET cloud_edit_count = cloud_edit_count + 1 WHERE user_id = ${userId}`;
    await audit(tx, userId, "reorder", id, { after_id: after, order }, now);
    return { ok: true, page_id: id, after_id: after, order };
  });
}

export async function materializeCloud(sql: Sql, ink: InkStore, userId: string, now = Date.now()): Promise<void> {
  const places = await sql<{ notebook_id: string | null }[]>`
    SELECT DISTINCT notebook_id FROM page_placements WHERE user_id = ${userId}`;
  for (const place of places) {
    const notebookId = place.notebook_id;
    const ready = await readyLog(sql, ink, userId, notebookId);
    if (!ready) throw new Error("materialize refused: Ready log missing");
    const live = await liveIds(sql, userId, notebookId);
    if (live.length === 0) throw new Error("materialize refused: notebook would have no pages");
    const same = live.length === ready.ids.length && live.every((id, i) => id === ready.ids[i]);
    if (!same) {
      const paper = replayZdl(await ink.get(ready.hash));
      const out = encodeCompact(materializePages(paper, live));
      const replayed = readSliceIndex(out);
      if (replayed.length !== live.length || replayed.some((s, i) => s.id !== live[i])) {
        throw new Error("materialize refused: compacted log page set mismatch");
      }
      const hash = await sha256Hex(out);
      await ink.put(hash, out);
      await sql`
        UPDATE notebook_logs
        SET ink_hash = ${hash}, ink_bytes = ${out.byteLength}, updated_at = ${now}, rev = nextval('sync_rev')
        WHERE id = ${ready.id}`;
    }
    if (notebookId === null) {
      await sql`DELETE FROM page_placements WHERE user_id = ${userId} AND notebook_id IS NULL`;
    } else {
      await sql`DELETE FROM page_placements WHERE user_id = ${userId} AND notebook_id = ${notebookId}`;
    }
  }
}

export { NotLiveWriter };

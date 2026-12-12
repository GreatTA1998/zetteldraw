import { randomUUID } from "node:crypto";
import type pg from "pg";
import { encodeCompact, insertSlice, materializePages, paperSlice, readSliceIndex, replayZdl } from "@zetteldraw/zdl";
import { positionBetween } from "./order.js";
import { ownedByUser } from "./accounts.js";
import { sha256Hex, type SyncScope } from "./sync.js";
import type { InkStorage } from "./storage.js";
import { assertCloudLive, bumpCloudEdits, NotLiveWriter } from "./writer.js";

export class NotFound extends Error {
  constructor(message: string) {
    super(message);
    this.name = "NotFound";
  }
}

const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

interface Ready {
  logId: string;
  hash: string;
  ids: string[];
  notebookId: string | null;
}

async function withCloud<T>(pool: pg.Pool, userId: string, fn: (client: pg.PoolClient) => Promise<T>): Promise<T> {
  const client = await pool.connect();
  try {
    await client.query("BEGIN");
    await client.query("SELECT pg_advisory_xact_lock(7144)");
    await assertCloudLive(client, userId);
    const out = await fn(client);
    await client.query("COMMIT");
    return out;
  } catch (err) {
    await client.query("ROLLBACK").catch(() => {});
    throw err;
  } finally {
    client.release();
  }
}

async function findLog(client: pg.PoolClient, storage: InkStorage, userId: string, pageId: string): Promise<Ready> {
  const own = ownedByUser("notebook_logs", "l", 1);
  const logs = await client.query<{ id: string; notebook_id: string | null; ink_hash: string }>(
    `SELECT l.id, l.notebook_id, l.ink_hash FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${own}`,
    [userId],
  );
  for (const log of logs.rows) {
    const ids = readSliceIndex(await storage.get(log.ink_hash)).map((s) => s.id);
    if (ids.includes(pageId)) return { logId: log.id, hash: log.ink_hash, ids, notebookId: log.notebook_id };
  }
  throw new NotFound("page not found");
}

async function rewrite(
  client: pg.PoolClient,
  storage: InkStorage,
  ready: Ready,
  live: string[],
  now: number,
): Promise<string> {
  if (live.length === 0) throw new Error("A notebook must keep at least one page.");
  if (live.length !== new Set(live).size || live.some((id) => !ready.ids.includes(id))) {
    throw new Error("structure write refused: page set would change");
  }
  if (live.length === ready.ids.length && live.every((id, i) => id === ready.ids[i])) return ready.hash;
  const next = materializePages(replayZdl(await storage.get(ready.hash)), live);
  const out = Buffer.from(encodeCompact(next));
  const ids = readSliceIndex(out).map((s) => s.id);
  if (ids.length !== live.length || ids.some((id, i) => id !== live[i])) {
    throw new Error("structure write refused: compacted log page set mismatch");
  }
  const hash = sha256Hex(out);
  await storage.put(hash, out);
  await client.query(
    `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
    [ready.logId, hash, out.length, now],
  );
  return hash;
}

async function audit(client: pg.PoolClient, userId: string, kind: string, pageId: string, payload: unknown, now: number) {
  await client.query(
    `INSERT INTO structure_ops (id, user_id, kind, page_id, payload, created_at) VALUES ($1, $2, $3, $4, $5::jsonb, $6)`,
    [randomUUID(), userId, kind, pageId, JSON.stringify(payload), now],
  );
}

function pageId(raw: string): string {
  if (!UUID.test(raw)) throw new NotFound("page not found");
  return raw.toLowerCase();
}

export async function deletePage(pool: pg.Pool, storage: InkStorage, scope: SyncScope, raw: string, now = Date.now()) {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = pageId(raw);
  return withCloud(pool, scope.userId, async (client) => {
    const undo = await client.query<{ cloud_undo_page: string | null }>(
      `SELECT cloud_undo_page FROM live_writers WHERE user_id = $1`,
      [scope.userId],
    );
    try {
      const ready = await findLog(client, storage, scope.userId, id);
      const live = ready.ids.filter((x) => x !== id);
      const after = await rewrite(client, storage, ready, live, now);
      await client.query(
        `UPDATE live_writers SET cloud_undo_log = $2, cloud_undo_prev = $3, cloud_undo_after = $4, cloud_undo_page = $5,
            cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL,
            cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL, cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL
         WHERE user_id = $1`,
        [scope.userId, ready.logId, ready.hash, after, id],
      );
      await bumpCloudEdits(client, scope.userId);
      await audit(client, scope.userId, "delete", id, { notebook_id: ready.notebookId }, now);
      return { ok: true, deleted: true, page_id: id };
    } catch (err) {
      if (err instanceof NotFound && undo.rows[0]?.cloud_undo_page === id) {
        return { ok: true, deleted: false, page_id: id };
      }
      throw err;
    }
  });
}

export async function undoDelete(pool: pg.Pool, storage: InkStorage, scope: SyncScope, raw: string, now = Date.now()) {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = pageId(raw);
  return withCloud(pool, scope.userId, async (client) => {
    const row = await client.query<{
      cloud_undo_log: string | null;
      cloud_undo_prev: string | null;
      cloud_undo_after: string | null;
      cloud_undo_page: string | null;
      cloud_undo_dest_log: string | null;
      cloud_undo_dest_prev: string | null;
      cloud_undo_dest_after: string | null;
      cloud_undo_nb_parent: string | null;
      cloud_undo_nb_position: string | null;
      cloud_undo_nb_after_parent: string | null;
      cloud_undo_nb_after_position: string | null;
    }>(
      `SELECT cloud_undo_log, cloud_undo_prev, cloud_undo_after, cloud_undo_page,
              cloud_undo_dest_log, cloud_undo_dest_prev, cloud_undo_dest_after,
              cloud_undo_nb_parent, cloud_undo_nb_position, cloud_undo_nb_after_parent, cloud_undo_nb_after_position
       FROM live_writers WHERE user_id = $1`,
      [scope.userId],
    );
    const undo = row.rows[0];
    if (undo?.cloud_undo_page !== id) throw new NotFound("page not found");
    if (undo.cloud_undo_nb_position != null || undo.cloud_undo_nb_after_position != null) {
      const nb = await client.query<{ parent_id: string | null; position: string }>(
        `SELECT parent_id, position FROM notebooks WHERE id = $1`,
        [id],
      );
      const row = nb.rows[0];
      if (!row) throw new NotFound("notebook not found");
      if (row.position === undo.cloud_undo_nb_position && (row.parent_id ?? null) === (undo.cloud_undo_nb_parent ?? null)) {
        return { ok: true, restored: false, page_id: id };
      }
      if (row.position !== undo.cloud_undo_nb_after_position || (row.parent_id ?? null) !== (undo.cloud_undo_nb_after_parent ?? null)) {
        throw new Error("Undo refused: the notebook changed after this place.");
      }
      await client.query(
        `UPDATE notebooks SET parent_id = $2, position = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
        [id, undo.cloud_undo_nb_parent, undo.cloud_undo_nb_position, now],
      );
    } else {
      if (!undo.cloud_undo_log || !undo.cloud_undo_prev) throw new NotFound("page not found");
      const log = await client.query<{ ink_hash: string | null }>(`SELECT ink_hash FROM notebook_logs WHERE id = $1`, [undo.cloud_undo_log]);
      if (log.rows[0]?.ink_hash === undo.cloud_undo_prev && !undo.cloud_undo_dest_log) {
        return { ok: true, restored: false, page_id: id };
      }
      if (log.rows[0]?.ink_hash !== undo.cloud_undo_after) {
        throw new Error("Undo refused: the notebook changed after this edit.");
      }
      if (undo.cloud_undo_dest_log) {
        const dest = await client.query<{ ink_hash: string | null }>(`SELECT ink_hash FROM notebook_logs WHERE id = $1`, [undo.cloud_undo_dest_log]);
        if (dest.rows[0]?.ink_hash !== undo.cloud_undo_dest_after) {
          throw new Error("Undo refused: the destination changed after this move.");
        }
        const destBytes = await storage.get(undo.cloud_undo_dest_prev!);
        await client.query(
          `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
          [undo.cloud_undo_dest_log, undo.cloud_undo_dest_prev, destBytes.length, now],
        );
      }
      const bytes = await storage.get(undo.cloud_undo_prev);
      await client.query(
        `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
        [undo.cloud_undo_log, undo.cloud_undo_prev, bytes.length, now],
      );
    }
    await client.query(
      `UPDATE live_writers SET cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL,
          cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL,
          cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL, cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL
       WHERE user_id = $1`,
      [scope.userId],
    );
    await audit(client, scope.userId, "undo", id, {}, now);
    return { ok: true, restored: true, page_id: id };
  });
}

export async function reorderPage(
  pool: pg.Pool,
  storage: InkStorage,
  scope: SyncScope,
  raw: string,
  afterId: string | null,
  now = Date.now(),
) {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = pageId(raw);
  const after = afterId && UUID.test(afterId) ? afterId.toLowerCase() : null;
  if (afterId && !after) throw new Error("after_id must be a page id or null");
  return withCloud(pool, scope.userId, async (client) => {
    const ready = await findLog(client, storage, scope.userId, id);
    if (after && !ready.ids.includes(after)) throw new NotFound("after page not found");
    if (after === id) return { ok: true, page_id: id, after_id: after, order: ready.ids };
    const without = ready.ids.filter((x) => x !== id);
    const at = after === null ? 0 : without.indexOf(after) + 1;
    const next = without.slice();
    next.splice(at, 0, id);
    if (next.join() === ready.ids.join()) return { ok: true, page_id: id, after_id: after, order: ready.ids };
    await rewrite(client, storage, ready, next, now);
    await client.query(
      `UPDATE live_writers SET cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL,
          cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL,
          cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL, cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL
       WHERE user_id = $1`,
      [scope.userId],
    );
    await bumpCloudEdits(client, scope.userId);
    await audit(client, scope.userId, "reorder", id, { after_id: after, order: next }, now);
    return { ok: true, page_id: id, after_id: after, order: next };
  });
}

async function logForNotebook(client: pg.PoolClient, storage: InkStorage, userId: string, notebookId: string | null): Promise<Ready> {
  const own = ownedByUser("notebook_logs", "l", 1);
  const logs = await client.query<{ id: string; notebook_id: string | null; ink_hash: string }>(
    notebookId === null
      ? `SELECT l.id, l.notebook_id, l.ink_hash FROM notebook_logs l
         WHERE l.notebook_id IS NULL AND l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${own}
         ORDER BY l.updated_at DESC, l.rev DESC`
      : `SELECT l.id, l.notebook_id, l.ink_hash FROM notebook_logs l
         WHERE l.notebook_id = $2 AND l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${own}
         ORDER BY l.updated_at DESC, l.rev DESC`,
    notebookId === null ? [userId] : [userId, notebookId],
  );
  const log = logs.rows[0];
  if (!log) throw new NotFound("notebook log not found");
  const ids = readSliceIndex(await storage.get(log.ink_hash)).map((s) => s.id);
  return { logId: log.id, hash: log.ink_hash, ids, notebookId: log.notebook_id };
}

async function putPaper(client: pg.PoolClient, storage: InkStorage, logId: string, paper: ReturnType<typeof replayZdl>, now: number) {
  const out = Buffer.from(encodeCompact(paper));
  const hash = sha256Hex(out);
  await storage.put(hash, out);
  await client.query(
    `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
    [logId, hash, out.length, now],
  );
  return hash;
}

/** Move one page to another notebook. Destination is written before the source loses the page. */
export async function movePage(
  pool: pg.Pool,
  storage: InkStorage,
  scope: SyncScope,
  raw: string,
  destNotebook: string,
  beforeId: string | null,
  now = Date.now(),
) {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = pageId(raw);
  const scratch = destNotebook === "scratchpad";
  if (!scratch && !UUID.test(destNotebook)) throw new NotFound("notebook not found");
  const destId = scratch ? null : destNotebook.toLowerCase();
  const before = beforeId && UUID.test(beforeId) ? beforeId.toLowerCase() : null;
  if (beforeId && !before) throw new Error("before_id must be a page id or null");
  return withCloud(pool, scope.userId, async (client) => {
    const source = await findLog(client, storage, scope.userId, id);
    if (source.notebookId === destId) throw new Error("Move needs a different notebook.");
    const dest = await logForNotebook(client, storage, scope.userId, destId);
    if (before && !dest.ids.includes(before)) throw new NotFound("before page not found");
    const sourcePaper = replayZdl(await storage.get(source.hash));
    const destPaper = replayZdl(await storage.get(dest.hash));
    const piece = paperSlice(sourcePaper, id);
    const nextDest = insertSlice(destPaper, piece, before);
    const left = source.ids.filter((x) => x !== id);
    const nextSource = left.length === 0
      ? { ...sourcePaper, slices: [], strokes: [] }
      : materializePages(sourcePaper, left);
    const destAfter = await putPaper(client, storage, dest.logId, nextDest, now);
    const sourceAfter = await putPaper(client, storage, source.logId, nextSource, now);
    const destIds = readSliceIndex(await storage.get(destAfter)).map((s) => s.id);
    const sourceIds = readSliceIndex(await storage.get(sourceAfter)).map((s) => s.id);
    if (!destIds.includes(id) || sourceIds.includes(id)) throw new Error("Move refused: page did not land in the destination.");
    await client.query(
      `UPDATE live_writers SET cloud_undo_log = $2, cloud_undo_prev = $3, cloud_undo_after = $4, cloud_undo_page = $5,
          cloud_undo_dest_log = $6, cloud_undo_dest_prev = $7, cloud_undo_dest_after = $8,
          cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL, cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL
       WHERE user_id = $1`,
      [scope.userId, source.logId, source.hash, sourceAfter, id, dest.logId, dest.hash, destAfter],
    );
    await bumpCloudEdits(client, scope.userId);
    await audit(client, scope.userId, "move", id, { from: source.notebookId, to: destId, before_id: before }, now);
    return { ok: true, page_id: id, notebook_id: destId ?? "scratchpad" };
  });
}

function isAbove(rows: Map<string, { id: string; parent_id: string | null }>, id: string, from: string): boolean {
  const seen = new Set<string>();
  let cursor: string | null = from;
  while (cursor && rows.has(cursor) && seen.add(cursor)) {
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
  pool: pg.Pool,
  scope: SyncScope,
  raw: string,
  parentId: string | null,
  beforeId: string | null,
  now = Date.now(),
) {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  if (!UUID.test(raw)) throw new NotFound("notebook not found");
  const id = raw.toLowerCase();
  const parent = parentId && UUID.test(parentId) ? parentId.toLowerCase() : null;
  if (parentId && !parent) throw new Error("parent_id must be a notebook id or null");
  const before = beforeId && UUID.test(beforeId) ? beforeId.toLowerCase() : null;
  if (beforeId && !before) throw new Error("before_id must be a notebook id or null");
  return withCloud(pool, scope.userId, async (client) => {
    const own = ownedByUser("notebooks", "n", 1);
    const all = await client.query<{ id: string; parent_id: string | null; position: string }>(
      `SELECT n.id, n.parent_id, n.position FROM notebooks n WHERE n.deleted_at IS NULL AND ${own} ORDER BY n.position, n.id`,
      [scope.userId],
    );
    const rows = new Map(all.rows.map((r) => [r.id, r]));
    const row = rows.get(id);
    if (!row) throw new NotFound("notebook not found");
    if (parent && !rows.has(parent)) throw new NotFound("parent notebook not found");
    if (parent === id) throw new Error("A notebook cannot be placed under itself.");
    for (let up = parent; up; up = shownParent(rows, up)) {
      if (up === id) throw new Error("A notebook cannot be placed under its own child.");
    }
    const siblings = all.rows
      .filter((r) => shownParent(rows, r.id) === parent && r.id !== id)
      .sort((a, b) => (a.position < b.position ? -1 : a.position > b.position ? 1 : a.id < b.id ? -1 : 1));
    const at = before == null ? siblings.length : siblings.findIndex((r) => r.id === before);
    if (before && at < 0) throw new NotFound("before notebook not found");
    const left = at > 0 ? siblings[at - 1].position : null;
    const right = at < siblings.length ? siblings[at].position : null;
    if (left != null && right != null && left >= right) throw new Error("No position between those notebooks.");
    if (
      shownParent(rows, id) === parent &&
      (left == null || left < row.position) &&
      (right == null || row.position < right)
    ) {
      return { ok: true, notebook_id: id, parent_id: parent, position: row.position };
    }
    const position = positionBetween(left, right);
    await client.query(
      `UPDATE notebooks SET parent_id = $2, position = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
      [id, parent, position, now],
    );
    await client.query(
      `UPDATE live_writers SET cloud_undo_page = $2, cloud_undo_nb_parent = $3, cloud_undo_nb_position = $4,
          cloud_undo_nb_after_parent = $5, cloud_undo_nb_after_position = $6,
          cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL,
          cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL
       WHERE user_id = $1`,
      [scope.userId, id, row.parent_id, row.position, parent, position],
    );
    await bumpCloudEdits(client, scope.userId);
    await audit(client, scope.userId, "place_notebook", id, { parent_id: parent, before_id: before }, now);
    return { ok: true, notebook_id: id, parent_id: parent, position };
  });
}

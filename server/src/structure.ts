import { randomUUID } from "node:crypto";
import type pg from "pg";
import { encodeCompact, materializePages, readSliceIndex, replayZdl } from "@zetteldraw/zdl";
import { ownedByUser } from "./accounts.js";
import { positionBetween } from "./order.js";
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

export interface PageListRow {
  id: string;
  notebook_id: string | null;
  position: string;
  ink_hash: string | null;
  ink_bytes: number;
  created_at: number;
  updated_at: number;
  rev: number;
}

interface PlaceRow {
  page_id: string;
  notebook_id: string | null;
  position: string;
  deleted_at: number | null;
}

/** Apply cloud overlay when this account has placements; otherwise Ready order stands. */
export async function applyOverlay(
  db: pg.Pool | pg.PoolClient,
  scope: SyncScope,
  notebookId: string | null,
  pages: PageListRow[],
): Promise<PageListRow[]> {
  if (scope.kind !== "user" || pages.length === 0) {
    return pages;
  }
  const nbClause = notebookId === null ? "notebook_id IS NULL" : "notebook_id = $2";
  const params = notebookId === null ? [scope.userId] : [scope.userId, notebookId];
  const res = await db.query<PlaceRow>(
    `SELECT page_id, notebook_id, position, deleted_at FROM page_placements
     WHERE user_id = $1 AND ${nbClause}`,
    params,
  );
  if (res.rows.length === 0) {
    return pages;
  }
  const byId = new Map(pages.map((p) => [p.id, p]));
  const placed = new Map(res.rows.map((r) => [r.page_id, r]));
  const live: PageListRow[] = [];
  for (const row of res.rows) {
    if (row.deleted_at != null) continue;
    const page = byId.get(row.page_id);
    if (!page) continue;
    live.push({ ...page, position: row.position });
  }
  for (const page of pages) {
    if (!placed.has(page.id)) {
      live.push(page);
    }
  }
  live.sort((a, b) => (a.position < b.position ? -1 : a.position > b.position ? 1 : a.id < b.id ? -1 : 1));
  return live;
}

async function readyIds(
  client: pg.Pool | pg.PoolClient,
  storage: InkStorage,
  userId: string,
  notebookId: string | null,
): Promise<{ logId: string; hash: string; ids: string[]; rev: number; created_at: number; updated_at: number; slice_height: number } | null> {
  const own = ownedByUser("notebook_logs", "l", 1);
  const nb = notebookId === null ? "l.notebook_id IS NULL" : "l.notebook_id = $2";
  const params = notebookId === null ? [userId] : [userId, notebookId];
  const res = await client.query<{
    id: string;
    ink_hash: string | null;
    rev: number;
    created_at: number;
    updated_at: number;
    slice_height: number;
  }>(
    `SELECT l.id, l.ink_hash, l.rev, l.created_at, l.updated_at, l.slice_height FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND ${own} AND ${nb}
     ORDER BY l.updated_at DESC, l.rev DESC LIMIT 1`,
    params,
  );
  const log = res.rows[0];
  if (!log?.ink_hash) return null;
  const bytes = await storage.get(log.ink_hash);
  const slices = readSliceIndex(bytes);
  return {
    logId: log.id,
    hash: log.ink_hash,
    ids: slices.map((s) => s.id),
    rev: log.rev,
    created_at: log.created_at,
    updated_at: log.updated_at,
    slice_height: log.slice_height,
  };
}

async function ensurePlacements(
  client: pg.PoolClient,
  storage: InkStorage,
  userId: string,
  notebookId: string | null,
  now: number,
): Promise<string[]> {
  const ready = await readyIds(client, storage, userId, notebookId);
  if (!ready) throw new NotFound("notebook has no Ready log");
  const nbClause = notebookId === null ? "notebook_id IS NULL" : "notebook_id = $2";
  const params = notebookId === null ? [userId] : [userId, notebookId];
  const existing = await client.query<PlaceRow>(
    `SELECT page_id, notebook_id, position, deleted_at FROM page_placements
     WHERE user_id = $1 AND ${nbClause}`,
    params,
  );
  if (existing.rows.length === 0) {
    let prev: string | null = null;
    for (const id of ready.ids) {
      const pos = positionBetween(prev, null);
      await client.query(
        `INSERT INTO page_placements (user_id, page_id, notebook_id, position, deleted_at, updated_at)
         VALUES ($1, $2, $3, $4, NULL, $5)
         ON CONFLICT (user_id, page_id) DO NOTHING`,
        [userId, id, notebookId, pos, now],
      );
      prev = pos;
    }
  }
  return ready.ids;
}

async function liveIds(client: pg.PoolClient, userId: string, notebookId: string | null): Promise<string[]> {
  const nbClause = notebookId === null ? "notebook_id IS NULL" : "notebook_id = $2";
  const params = notebookId === null ? [userId] : [userId, notebookId];
  const res = await client.query<{ page_id: string }>(
    `SELECT page_id FROM page_placements
     WHERE user_id = $1 AND ${nbClause} AND deleted_at IS NULL
     ORDER BY position, page_id`,
    params,
  );
  return res.rows.map((r) => r.page_id);
}

async function locatePage(
  client: pg.PoolClient,
  storage: InkStorage,
  userId: string,
  pageId: string,
): Promise<string | null> {
  const placed = await client.query<{ notebook_id: string | null }>(
    `SELECT notebook_id FROM page_placements WHERE user_id = $1 AND page_id = $2`,
    [userId, pageId],
  );
  if (placed.rows[0]) return placed.rows[0].notebook_id;
  const own = ownedByUser("notebook_logs", "l", 1);
  const logs = await client.query<{ notebook_id: string | null; ink_hash: string | null }>(
    `SELECT l.notebook_id, l.ink_hash FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${own}`,
    [userId],
  );
  for (const log of logs.rows) {
    if (!log.ink_hash) continue;
    const slices = readSliceIndex(await storage.get(log.ink_hash));
    if (slices.some((s) => s.id === pageId)) return log.notebook_id;
  }
  throw new NotFound("page not found");
}

async function audit(
  client: pg.PoolClient,
  userId: string,
  kind: string,
  pageId: string,
  payload: unknown,
  now: number,
) {
  await client.query(
    `INSERT INTO structure_ops (id, user_id, kind, page_id, payload, created_at)
     VALUES ($1, $2, $3, $4, $5::jsonb, $6)`,
    [randomUUID(), userId, kind, pageId, JSON.stringify(payload), now],
  );
}

async function withCloud<T>(
  pool: pg.Pool,
  userId: string,
  fn: (client: pg.PoolClient) => Promise<T>,
): Promise<T> {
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

export async function deletePage(
  pool: pg.Pool,
  storage: InkStorage,
  scope: SyncScope,
  pageId: string,
  now = Date.now(),
): Promise<{ ok: true; deleted: boolean; page_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  if (!UUID.test(pageId)) throw new NotFound("page not found");
  const id = pageId.toLowerCase();
  return withCloud(pool, scope.userId, async (client) => {
    const notebookId = await locatePage(client, storage, scope.userId, id);
    await ensurePlacements(client, storage, scope.userId, notebookId, now);
    const live = await liveIds(client, scope.userId, notebookId);
    if (!live.includes(id)) {
      const row = await client.query<{ deleted_at: number | null }>(
        `SELECT deleted_at FROM page_placements WHERE user_id = $1 AND page_id = $2`,
        [scope.userId, id],
      );
      if (row.rows[0]?.deleted_at != null) {
        return { ok: true, deleted: false, page_id: id };
      }
      throw new NotFound("page not found");
    }
    if (live.length <= 1) {
      throw new Error("A notebook must keep at least one page.");
    }
    await client.query(
      `UPDATE page_placements SET deleted_at = $3, updated_at = $3 WHERE user_id = $1 AND page_id = $2`,
      [scope.userId, id, now],
    );
    await bumpCloudEdits(client, scope.userId);
    await audit(client, scope.userId, "delete", id, { notebook_id: notebookId }, now);
    return { ok: true, deleted: true, page_id: id };
  });
}

export async function undoDelete(
  pool: pg.Pool,
  scope: SyncScope,
  pageId: string,
  now = Date.now(),
): Promise<{ ok: true; restored: boolean; page_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  if (!UUID.test(pageId)) throw new NotFound("page not found");
  const id = pageId.toLowerCase();
  return withCloud(pool, scope.userId, async (client) => {
    const row = await client.query<{ deleted_at: number | null }>(
      `SELECT deleted_at FROM page_placements WHERE user_id = $1 AND page_id = $2`,
      [scope.userId, id],
    );
    if (!row.rows[0]) throw new NotFound("page not found");
    if (row.rows[0].deleted_at == null) {
      return { ok: true, restored: false, page_id: id };
    }
    await client.query(
      `UPDATE page_placements SET deleted_at = NULL, updated_at = $3 WHERE user_id = $1 AND page_id = $2`,
      [scope.userId, id, now],
    );
    await audit(client, scope.userId, "undo_delete", id, {}, now);
    return { ok: true, restored: true, page_id: id };
  });
}

export async function reorderPage(
  pool: pg.Pool,
  storage: InkStorage,
  scope: SyncScope,
  pageId: string,
  afterId: string | null,
  now = Date.now(),
): Promise<{ ok: true; page_id: string; after_id: string | null; order: string[] }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  if (!UUID.test(pageId)) throw new NotFound("page not found");
  const id = pageId.toLowerCase();
  const after = afterId && UUID.test(afterId) ? afterId.toLowerCase() : null;
  if (afterId && !after) throw new Error("after_id must be a page id or null");
  return withCloud(pool, scope.userId, async (client) => {
    const notebookId = await locatePage(client, storage, scope.userId, id);
    await ensurePlacements(client, storage, scope.userId, notebookId, now);
    const live = await liveIds(client, scope.userId, notebookId);
    if (!live.includes(id)) throw new NotFound("page not found");
    if (after && !live.includes(after)) throw new NotFound("after page not found");
    if (after === id) {
      return { ok: true, page_id: id, after_id: after, order: live };
    }
    const without = live.filter((x) => x !== id);
    const at = after === null ? 0 : without.indexOf(after) + 1;
    if (after && without.indexOf(after) < 0) throw new NotFound("after page not found");
    const next = without.slice();
    next.splice(at, 0, id);
    if (next.length !== live.length || new Set(next).size !== live.length) {
      throw new Error("reorder refused: page set would change");
    }
    const prev = at === 0 ? null : next[at - 1];
    const following = next[at + 1] ?? null;
    const posRows = await client.query<{ page_id: string; position: string }>(
      `SELECT page_id, position FROM page_placements WHERE user_id = $1 AND page_id = ANY($2::uuid[])`,
      [scope.userId, [prev, following].filter(Boolean)],
    );
    const pos = new Map(posRows.rows.map((r) => [r.page_id, r.position]));
    const position = positionBetween(prev ? pos.get(prev) ?? null : null, following ? pos.get(following) ?? null : null);
    await client.query(
      `UPDATE page_placements SET position = $3, updated_at = $4 WHERE user_id = $1 AND page_id = $2`,
      [scope.userId, id, position, now],
    );
    const order = await liveIds(client, scope.userId, notebookId);
    if (order.join() !== next.join()) {
      throw new Error("reorder refused: order did not match");
    }
    await bumpCloudEdits(client, scope.userId);
    await audit(client, scope.userId, "reorder", id, { after_id: after, order }, now);
    return { ok: true, page_id: id, after_id: after, order };
  });
}

/** Fold overlay into Ready logs. Must run under the claim advisory lock, before the lease flips. */
export async function materializeCloud(
  client: pg.PoolClient,
  storage: InkStorage,
  userId: string,
  now = Date.now(),
): Promise<void> {
  const places = await client.query<{ notebook_id: string | null }>(
    `SELECT DISTINCT notebook_id FROM page_placements WHERE user_id = $1`,
    [userId],
  );
  if (places.rows.length === 0) return;
  const own = ownedByUser("notebook_logs", "l", 1);
  for (const place of places.rows) {
    const notebookId = place.notebook_id;
    const ready = await readyIds(client, storage, userId, notebookId);
    if (!ready) throw new Error("materialize refused: Ready log missing");
    const live = await liveIds(client, userId, notebookId);
    if (live.length === 0) throw new Error("materialize refused: notebook would have no pages");
    const same = live.length === ready.ids.length && live.every((id, i) => id === ready.ids[i]);
    if (!same) {
      const bytes = await storage.get(ready.hash);
      const paper = replayZdl(bytes);
      const next = materializePages(paper, live);
      const out = Buffer.from(encodeCompact(next));
      const replayed = readSliceIndex(out);
      if (replayed.length !== live.length || replayed.some((s, i) => s.id !== live[i])) {
        throw new Error("materialize refused: compacted log page set mismatch");
      }
      const hash = sha256Hex(out);
      await storage.put(hash, out);
      await client.query(
        `UPDATE notebook_logs
         SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev')
         WHERE id = $1`,
        [ready.logId, hash, out.length, now],
      );
    }
    const nbClause = notebookId === null ? "notebook_id IS NULL" : "notebook_id = $2";
    const params = notebookId === null ? [userId] : [userId, notebookId];
    await client.query(`DELETE FROM page_placements WHERE user_id = $1 AND ${nbClause}`, params);
  }
}

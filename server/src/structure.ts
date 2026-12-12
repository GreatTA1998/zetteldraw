import { randomUUID } from "node:crypto";
import type pg from "pg";
import { encodeCompact, materializePages, readSliceIndex, replayZdl } from "@zetteldraw/zdl";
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
        `UPDATE live_writers SET cloud_undo_log = $2, cloud_undo_prev = $3, cloud_undo_after = $4, cloud_undo_page = $5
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
    }>(
      `SELECT cloud_undo_log, cloud_undo_prev, cloud_undo_after, cloud_undo_page FROM live_writers WHERE user_id = $1`,
      [scope.userId],
    );
    const undo = row.rows[0];
    if (!undo?.cloud_undo_log || !undo.cloud_undo_prev || undo.cloud_undo_page !== id) {
      throw new NotFound("page not found");
    }
    const log = await client.query<{ ink_hash: string | null }>(
      `SELECT ink_hash FROM notebook_logs WHERE id = $1`,
      [undo.cloud_undo_log],
    );
    if (log.rows[0]?.ink_hash === undo.cloud_undo_prev) return { ok: true, restored: false, page_id: id };
    if (log.rows[0]?.ink_hash !== undo.cloud_undo_after) {
      throw new Error("Undo refused: the notebook changed after this delete.");
    }
    const bytes = await storage.get(undo.cloud_undo_prev);
    await client.query(
      `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
      [undo.cloud_undo_log, undo.cloud_undo_prev, bytes.length, now],
    );
    await client.query(
      `UPDATE live_writers SET cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL
       WHERE user_id = $1`,
      [scope.userId],
    );
    await audit(client, scope.userId, "undo_delete", id, {}, now);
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
      `UPDATE live_writers SET cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL
       WHERE user_id = $1`,
      [scope.userId],
    );
    await bumpCloudEdits(client, scope.userId);
    await audit(client, scope.userId, "reorder", id, { after_id: after, order: next }, now);
    return { ok: true, page_id: id, after_id: after, order: next };
  });
}

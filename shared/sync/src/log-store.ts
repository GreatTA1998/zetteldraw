/**
 * Opaque notebook logs. The client engine writes the bytes. This store checks
 * the lease, the current hash, the base rev, and the byte length, then swaps
 * the hash. It does not read the log.
 */

import { requireCloudWriterTx, withUserTryLock } from "./lease.js";
import { insertOwnedRow, recordLogVersionTx } from "./sync-core.js";
import {
  BadRequest,
  NotFound,
  NotLiveWriter,
  ownedByUserSql,
  sha256Hex,
  UUID,
  visibilitySql,
  type BlobStore,
  type SqlClient,
  type SqlRunner,
  type SyncScope,
} from "./types.js";

export const SCRATCHPAD = "scratchpad";
export const LOG_WRITE_BUDGET = 48 * 1024 * 1024;

export interface WebNotebook {
  id: string;
  kind: "scratchpad" | "notebook";
  title: string;
  position: string | null;
  parent_id: string | null;
  archived: boolean;
  page_count: number;
  last_edited_at: number | null;
  updated_at: number | null;
  rev: number | null;
  ink_hash: string | null;
  ink_bytes: number;
}

export interface NotebookLog {
  notebook_id: string;
  rev: number;
  ink_hash: string;
  ink_bytes: number;
  links: { id: string; source_id: string; target_id: string }[];
}

const CLEAR_UNDO = `cloud_undo_log = NULL, cloud_undo_prev = NULL, cloud_undo_after = NULL, cloud_undo_page = NULL,
  cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL,
  cloud_undo_nb_parent = NULL, cloud_undo_nb_position = NULL,
  cloud_undo_nb_after_parent = NULL, cloud_undo_nb_after_position = NULL`;

const DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
const ZERO = DIGITS[0];
const LAST = DIGITS[DIGITS.length - 1];
const SMALLEST_INTEGER = "A" + ZERO.repeat(26);

function scopeParams(scope: SyncScope): string[] {
  return scope.kind === "user" ? [scope.userId] : [];
}

function notebookKey(raw: string): string | null {
  if (raw === SCRATCHPAD) return null;
  if (!UUID.test(raw)) throw new NotFound("notebook not found");
  return raw.toLowerCase();
}

function cleanTitle(title: string): string | null {
  const clean = title.trim().replace(/\s+/g, " ");
  return clean.length === 0 ? null : clean;
}

function shownParent(rows: Map<string, { parent_id: string | null }>, id: string): string | null {
  const parent = rows.get(id)?.parent_id ?? null;
  if (!parent || !rows.has(parent)) return null;
  const seen = new Set<string>();
  let cursor: string | null = parent;
  while (cursor && rows.has(cursor) && !seen.has(cursor)) {
    if (cursor === id) return null;
    seen.add(cursor);
    cursor = rows.get(cursor)?.parent_id ?? null;
  }
  return parent;
}

function integerLength(head: string): number {
  const code = head.charCodeAt(0);
  if (code >= 97 && code <= 122) return code - 97 + 2;
  if (code >= 65 && code <= 90) return 90 - code + 2;
  throw new Error("invalid order key head: " + head);
}

function integerPart(key: string): string {
  const len = integerLength(key[0]);
  if (len > key.length) throw new Error("invalid order key: " + key);
  return key.slice(0, len);
}

function validateOrderKey(key: string): void {
  if (!key || key === SMALLEST_INTEGER) throw new Error("invalid order key: " + key);
  const i = integerPart(key);
  if (key.slice(i.length).endsWith(ZERO)) throw new Error("invalid order key: " + key);
  for (let k = 1; k < key.length; k++) {
    if (DIGITS.indexOf(key[k]) < 0) throw new Error("invalid order key: " + key);
  }
}

function isOrderKey(key: string | null | undefined): key is string {
  if (key == null) return false;
  try {
    validateOrderKey(key);
    return true;
  } catch {
    return false;
  }
}

/** A new key must be an order key. An already stored invalid key may stay unchanged. */
export function assertWritablePosition(position: string, stored?: string | null): void {
  if (isOrderKey(position) || (stored != null && position === stored)) return;
  throw new BadRequest(`invalid order key: ${position}`);
}

function lastOrderKey(positions: Iterable<string>): string | null {
  let last: string | null = null;
  for (const position of positions) {
    if (isOrderKey(position) && (last == null || position > last)) last = position;
  }
  return last;
}

function orderNeighbor(positions: readonly string[], from: number, dir: -1 | 1): string | null {
  for (let i = from; i >= 0 && i < positions.length; i += dir) {
    if (isOrderKey(positions[i])) return positions[i];
  }
  return null;
}

function midpoint(a: string, b: string | null): string {
  if (b != null && a >= b) throw new Error(`${a} >= ${b}`);
  if (a.endsWith(ZERO) || (b && b.endsWith(ZERO))) throw new Error("trailing zero");
  if (b) {
    let n = 0;
    while (n < b.length && (a[n] ?? ZERO) === b[n]) n++;
    if (n > 0) return b.slice(0, n) + midpoint(a.slice(n), b.slice(n));
  }
  const digitA = a ? DIGITS.indexOf(a[0]) : 0;
  const digitB = b != null ? DIGITS.indexOf(b[0]) : DIGITS.length;
  if (digitB - digitA > 1) return DIGITS[Math.round(0.5 * (digitA + digitB))];
  if (b && b.length > 1) return b[0];
  return DIGITS[digitA] + midpoint(a.slice(1), null);
}

function incrementInteger(x: string): string | null {
  const digs = x.slice(1).split("");
  let carry = true;
  for (let i = digs.length - 1; carry && i >= 0; i--) {
    const d = DIGITS.indexOf(digs[i]) + 1;
    if (d === DIGITS.length) digs[i] = ZERO;
    else {
      digs[i] = DIGITS[d];
      carry = false;
    }
  }
  if (!carry) return x[0] + digs.join("");
  if (x[0] === "Z") return "a" + ZERO;
  if (x[0] === "z") return null;
  const h = String.fromCharCode(x[0].charCodeAt(0) + 1);
  const rest = digs.join("");
  return h + (h > "a" ? rest + ZERO : rest.slice(0, -1));
}

function decrementInteger(x: string): string | null {
  const digs = x.slice(1).split("");
  let borrow = true;
  for (let i = digs.length - 1; borrow && i >= 0; i--) {
    const d = DIGITS.indexOf(digs[i]) - 1;
    if (d === -1) digs[i] = LAST;
    else {
      digs[i] = DIGITS[d];
      borrow = false;
    }
  }
  if (!borrow) return x[0] + digs.join("");
  if (x[0] === "a") return "Z" + LAST;
  if (x[0] === "A") return null;
  const h = String.fromCharCode(x[0].charCodeAt(0) - 1);
  const rest = digs.join("");
  return h + (h < "Z" ? rest + LAST : rest.slice(0, -1));
}

/** Base-62 key strictly between `a` and `b`, matching the stored notebook positions. */
export function positionBetween(a: string | null, b: string | null): string {
  if (a != null) validateOrderKey(a);
  if (b != null) validateOrderKey(b);
  if (a != null && b != null && a >= b) throw new Error(`${a} >= ${b}`);
  if (a == null) {
    if (b == null) return "a" + ZERO;
    const ib = integerPart(b);
    const fb = b.slice(ib.length);
    if (ib === SMALLEST_INTEGER) return ib + midpoint("", fb);
    if (ib < b) return ib;
    const res = decrementInteger(ib);
    if (res == null) throw new Error("cannot decrement any more");
    return res;
  }
  if (b == null) {
    const ia = integerPart(a);
    const fa = a.slice(ia.length);
    const i = incrementInteger(ia);
    return i == null ? ia + midpoint(fa, null) : i;
  }
  const ia = integerPart(a);
  const fa = a.slice(ia.length);
  const ib = integerPart(b);
  const fb = b.slice(ib.length);
  if (ia === ib) return ia + midpoint(fa, fb);
  const i = incrementInteger(ia);
  if (i == null) throw new Error("cannot increment any more");
  if (i < b) return i;
  return ia + midpoint(fa, null);
}

async function readyLog(tx: SqlClient, userId: string, notebookId: string | null) {
  const own = ownedByUserSql("notebook_logs", "l", 1);
  const rows = await tx.query<{ id: string; ink_hash: string; ink_bytes: number; rev: number }>(
    notebookId === null
      ? `SELECT l.* FROM notebook_logs l
         WHERE l.notebook_id IS NULL AND l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${own}
         ORDER BY l.updated_at DESC, l.rev DESC`
      : `SELECT l.* FROM notebook_logs l
         WHERE l.notebook_id = $2 AND l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${own}
         ORDER BY l.updated_at DESC, l.rev DESC`,
    notebookId === null ? [userId] : [userId, notebookId],
  );
  const log = rows.rows[0];
  if (!log) throw new NotFound("notebook log not found");
  return log;
}

async function bump(tx: SqlClient, userId: string) {
  await tx.query(`UPDATE live_writers SET cloud_edit_count = cloud_edit_count + 1 WHERE user_id = $1`, [userId]);
}

export async function listNotebooks(db: SqlClient, scope: SyncScope): Promise<WebNotebook[]> {
  const params = scopeParams(scope);
  const notebooks = await db.query<{
    id: string;
    title: string;
    position: string;
    parent_id: string | null;
    archived: boolean;
    updated_at: number;
    rev: number;
  }>(
    `SELECT n.* FROM notebooks n
     WHERE n.deleted_at IS NULL AND ${visibilitySql("notebooks", "n", scope, 1)}
     ORDER BY n.position, n.id`,
    params,
  );
  const logs = await db.query<{ notebook_id: string | null; ink_hash: string | null; ink_bytes: number; updated_at: number; rev: number }>(
    `SELECT DISTINCT ON (l.notebook_id) l.*
     FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND ${visibilitySql("notebook_logs", "l", scope, 1)}
     ORDER BY l.notebook_id, l.updated_at DESC, l.rev DESC`,
    params,
  );
  const ready = new Map(logs.rows.map((log) => [log.notebook_id, log]));
  const tree = new Map(notebooks.rows.map((n) => [n.id, { parent_id: n.parent_id }]));
  const scratch = ready.get(null);
  return [
    {
      id: SCRATCHPAD,
      kind: "scratchpad",
      title: "Scratchpad",
      position: null,
      parent_id: null,
      archived: false,
      page_count: scratch?.ink_hash ? -1 : 0,
      last_edited_at: scratch ? Number(scratch.updated_at) : null,
      updated_at: null,
      rev: scratch ? Number(scratch.rev) : null,
      ink_hash: scratch?.ink_hash ?? null,
      ink_bytes: scratch?.ink_hash ? Number(scratch.ink_bytes ?? 0) : 0,
    },
    ...notebooks.rows.map((n) => {
      const log = ready.get(n.id);
      return {
        id: n.id,
        kind: "notebook" as const,
        title: n.title,
        position: n.position,
        parent_id: shownParent(tree, n.id),
        archived: Boolean(n.archived),
        page_count: log?.ink_hash ? -1 : 0,
        last_edited_at: log ? Number(log.updated_at) : null,
        updated_at: Number(n.updated_at),
        rev: Number(n.rev),
        ink_hash: log?.ink_hash ?? null,
        ink_bytes: log?.ink_hash ? Number(log.ink_bytes ?? 0) : 0,
      };
    }),
  ];
}

export async function notebookLog(db: SqlClient, rawId: string, scope: SyncScope): Promise<NotebookLog> {
  const notebookId = notebookKey(rawId);
  if (notebookId !== null) {
    const params = scopeParams(scope);
    const live = await db.query(
      `SELECT n.id FROM notebooks n WHERE n.id = $${params.length + 1} AND n.deleted_at IS NULL AND ${visibilitySql("notebooks", "n", scope, 1)}`,
      [...params, notebookId],
    );
    if (live.rows.length === 0) throw new NotFound("notebook not found");
  }
  const params = scopeParams(scope);
  const log = await db.query<{ ink_hash: string | null; ink_bytes: number; rev: number }>(
    notebookId === null
      ? `SELECT l.* FROM notebook_logs l
         WHERE l.notebook_id IS NULL AND l.deleted_at IS NULL AND l.conflict_of IS NULL AND ${visibilitySql("notebook_logs", "l", scope, 1)}
         ORDER BY l.updated_at DESC, l.rev DESC LIMIT 1`
      : `SELECT l.* FROM notebook_logs l
         WHERE l.notebook_id = $${params.length + 1} AND l.deleted_at IS NULL AND l.conflict_of IS NULL AND ${visibilitySql("notebook_logs", "l", scope, 1)}
         ORDER BY l.updated_at DESC, l.rev DESC LIMIT 1`,
    notebookId === null ? params : [...params, notebookId],
  );
  const row = log.rows[0];
  if (!row?.ink_hash) throw new NotFound("ink log not found");
  const links = await db.query<{ id: string; source_id: string; target_id: string }>(
    `SELECT k.id, k.source_id, k.target_id FROM page_links k
     WHERE k.deleted_at IS NULL AND ${visibilitySql("page_links", "k", scope, 1)}`,
    params,
  );
  return {
    notebook_id: rawId === SCRATCHPAD ? SCRATCHPAD : notebookId!,
    rev: Number(row.rev),
    ink_hash: row.ink_hash,
    ink_bytes: Number(row.ink_bytes ?? 0),
    links: links.rows,
  };
}

export async function notebookInkHash(db: SqlClient, rawId: string, scope: SyncScope): Promise<string> {
  const notebookId = notebookKey(rawId);
  const params = scopeParams(scope);
  const logVis = visibilitySql("notebook_logs", "l", scope, 1);
  const found = notebookId === null
    ? await db.query<{ ink_hash: string | null }>(
      `SELECT l.ink_hash FROM notebook_logs l
       WHERE l.notebook_id IS NULL AND l.deleted_at IS NULL AND l.conflict_of IS NULL AND ${logVis}
       ORDER BY l.updated_at DESC, l.rev DESC LIMIT 1`,
      params,
    )
    : await db.query<{ notebook_id: string; ink_hash: string | null }>(
      `SELECT n.id AS notebook_id, l.ink_hash FROM notebooks n
       LEFT JOIN notebook_logs l ON l.notebook_id = n.id AND l.deleted_at IS NULL AND l.conflict_of IS NULL AND ${logVis}
       WHERE n.id = $${params.length + 1} AND n.deleted_at IS NULL AND ${visibilitySql("notebooks", "n", scope, 1)}
       ORDER BY l.updated_at DESC NULLS LAST, l.rev DESC NULLS LAST LIMIT 1`,
      [...params, notebookId],
    );
  const row = found.rows[0];
  if (!row) throw new NotFound(notebookId === null ? "ink log not found" : "notebook not found");
  if (!row.ink_hash) throw new NotFound("ink log not found");
  return row.ink_hash;
}

export interface LogWrite {
  baseHash: string;
  baseRev: number;
  bytes: Uint8Array;
  undoPage?: string | null;
}

async function assertMatch(
  log: { ink_hash: string; rev: number },
  write: LogWrite,
): Promise<string> {
  if (write.bytes.byteLength === 0 || write.bytes.byteLength > LOG_WRITE_BUDGET) {
    throw new BadRequest("Log write is empty or larger than this server accepts.");
  }
  const hash = await sha256Hex(write.bytes);
  if (log.ink_hash !== write.baseHash || Number(log.rev) !== write.baseRev) {
    throw new BadRequest("Stale base_rev. Reload before pushing.");
  }
  return hash;
}

async function swapLog(
  tx: SqlClient,
  storage: BlobStore,
  userId: string,
  log: { id: string; ink_hash: string; ink_bytes: number; rev: number },
  bytes: Uint8Array,
  hash: string,
  source: "cloud_structure" | "cloud_move_dest" | "cloud_move_src",
  now: number,
) {
  await storage.put(hash, bytes);
  await recordLogVersionTx(tx, {
    logId: log.id,
    userId,
    inkHash: log.ink_hash,
    inkBytes: Number(log.ink_bytes ?? 0),
    replacedByHash: hash,
    source,
    rev: Number(log.rev),
    now,
  });
  await tx.query(
    `UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
    [log.id, hash, bytes.byteLength, now],
  );
}

export async function commitLog(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawNotebookId: string,
  write: LogWrite,
  now = Date.now(),
): Promise<{ ok: true; rev: number; ink_hash: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const notebookId = notebookKey(rawNotebookId);
  const undoPage = write.undoPage && UUID.test(write.undoPage) ? write.undoPage.toLowerCase() : null;
  if (write.undoPage && !undoPage) throw new BadRequest("undo page must be a page id");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const log = await readyLog(tx, scope.userId, notebookId);
    const hash = await assertMatch(log, write);
    await swapLog(tx, storage, scope.userId, log, write.bytes, hash, "cloud_structure", now);
    if (undoPage) {
      await tx.query(
        `UPDATE live_writers SET cloud_undo_log = $2, cloud_undo_prev = $3, cloud_undo_after = $4, cloud_undo_page = $5,
           cloud_undo_dest_log = NULL, cloud_undo_dest_prev = NULL, cloud_undo_dest_after = NULL, cloud_edit_count = cloud_edit_count + 1
         WHERE user_id = $1`,
        [scope.userId, log.id, log.ink_hash, hash, undoPage],
      );
    } else {
      await tx.query(`UPDATE live_writers SET ${CLEAR_UNDO}, cloud_edit_count = cloud_edit_count + 1 WHERE user_id = $1`, [
        scope.userId,
      ]);
    }
    const next = await tx.query<{ rev: number }>(
      `SELECT ink_hash, ink_bytes, rev FROM notebook_logs WHERE id = $1`,
      [log.id],
    );
    return { ok: true, rev: Number(next.rows[0]?.rev ?? 0), ink_hash: hash };
  });
}

/** Destination bytes are stored before the source loses the page, in one transaction. */
export async function commitMove(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  sourceId: string,
  destId: string,
  source: LogWrite,
  dest: LogWrite,
  now = Date.now(),
): Promise<{ ok: true; source_rev: number; dest_rev: number }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const from = notebookKey(sourceId);
  const to = notebookKey(destId);
  if (from === to) throw new BadRequest("Move needs a different notebook.");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const destLog = await readyLog(tx, scope.userId, to);
    const sourceLog = await readyLog(tx, scope.userId, from);
    const destHash = await assertMatch(destLog, dest);
    const sourceHash = await assertMatch(sourceLog, source);
    await swapLog(tx, storage, scope.userId, destLog, dest.bytes, destHash, "cloud_move_dest", now);
    await swapLog(tx, storage, scope.userId, sourceLog, source.bytes, sourceHash, "cloud_move_src", now);
    await tx.query(`UPDATE live_writers SET ${CLEAR_UNDO}, cloud_edit_count = cloud_edit_count + 1 WHERE user_id = $1`, [
      scope.userId,
    ]);
    const revOf = async (id: string) => {
      const row = await tx.query<{ rev: number }>(`SELECT ink_hash, ink_bytes, rev FROM notebook_logs WHERE id = $1`, [id]);
      return Number(row.rows[0]?.rev ?? 0);
    };
    return { ok: true, source_rev: await revOf(sourceLog.id), dest_rev: await revOf(destLog.id) };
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
  if (!UUID.test(rawPageId)) throw new NotFound("page not found");
  const id = rawPageId.toLowerCase();
  return withUserTryLock(db, scope, async (tx) => {
    const undo = await requireCloudWriterTx(tx, scope.userId, now);
    if (undo.cloud_undo_page !== id || !undo.cloud_undo_log || !undo.cloud_undo_prev) {
      throw new NotFound("page not found");
    }
    const log = (
      await tx.query<{ ink_hash: string | null; ink_bytes: number; rev: number }>(
        `SELECT ink_hash, ink_bytes, rev FROM notebook_logs WHERE id = $1`,
        [undo.cloud_undo_log],
      )
    ).rows[0];
    if (log?.ink_hash === undo.cloud_undo_prev) return { ok: true, restored: false, page_id: id };
    if (log?.ink_hash !== undo.cloud_undo_after) {
      throw new BadRequest("Undo refused: the notebook changed after this delete.");
    }
    const prevBytes = storage.size ? await storage.size(undo.cloud_undo_prev) : (await storage.get(undo.cloud_undo_prev)).byteLength;
    if (prevBytes == null) throw new BadRequest("Undo refused: previous ink blob missing from storage.");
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
    await tx.query(`UPDATE live_writers SET ${CLEAR_UNDO} WHERE user_id = $1`, [scope.userId]);
    return { ok: true, restored: true, page_id: id };
  });
}

async function ownedNotebooks(tx: SqlClient, userId: string) {
  const own = ownedByUserSql("notebooks", "n", 1);
  return tx.query<{ id: string; parent_id: string | null; position: string; title: string; archived: boolean }>(
    `SELECT n.* FROM notebooks n
     WHERE n.deleted_at IS NULL AND ${own} ORDER BY n.position, n.id`,
    [userId],
  );
}

export async function createNotebook(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  title: string,
  parentId: string | null,
  bytes: Uint8Array,
  sliceHeight: number,
  now = Date.now(),
): Promise<{ ok: true; notebook_id: string; title: string; parent_id: string | null }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const clean = cleanTitle(title);
  if (!clean) throw new BadRequest("Notebook name is required.");
  if (bytes.byteLength === 0 || bytes.byteLength > LOG_WRITE_BUDGET) {
    throw new BadRequest("A new notebook needs its empty log.");
  }
  const parent = parentId && UUID.test(parentId) ? parentId.toLowerCase() : null;
  if (parentId && !parent) throw new BadRequest("parent_id must be a notebook id or null");
  return withUserTryLock(db, scope, async (tx) => {
    await requireCloudWriterTx(tx, scope.userId, now);
    const all = await ownedNotebooks(tx, scope.userId);
    if (parent && !all.rows.some((row) => row.id === parent)) throw new NotFound("parent notebook not found");
    const last = lastOrderKey(all.rows.map((row) => row.position));
    const id = crypto.randomUUID();
    const position = positionBetween(last, null);
    await insertOwnedRow(
      tx,
      "notebooks",
      { id, title: clean, position, parent_id: parent, created_at: now, updated_at: now, deleted_at: null, archived: false },
      scope,
    );
    const hash = await sha256Hex(bytes);
    await storage.put(hash, bytes);
    await insertOwnedRow(
      tx,
      "notebook_logs",
      {
        id: crypto.randomUUID(),
        notebook_id: id,
        ink_hash: hash,
        ink_bytes: bytes.byteLength,
        slice_height: sliceHeight > 0 ? sliceHeight : 1420,
        conflict_of: null,
        created_at: now,
        updated_at: now,
        deleted_at: null,
      },
      scope,
    );
    await bump(tx, scope.userId);
    return { ok: true, notebook_id: id, title: clean, parent_id: parent };
  });
}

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
    if (typeof body.log_b64 !== "string") throw new BadRequest("log_b64 is required");
    const raw = atob(body.log_b64);
    const bytes = new Uint8Array(raw.length);
    for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
    const sliceHeight = typeof body.slice_height === "number" ? body.slice_height : 1420;
    return createNotebook(
      db,
      storage,
      scope,
      body.title,
      typeof body.parent_id === "string" ? body.parent_id : null,
      bytes,
      sliceHeight,
    );
  }
  if (!id || scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  if (!UUID.test(id)) throw new NotFound("notebook not found");
  const notebookId = id.toLowerCase();
  if (action === "rename") {
    if (typeof body.title !== "string") throw new BadRequest("title is required");
    const clean = cleanTitle(body.title);
    if (!clean) throw new BadRequest("Notebook name is required.");
    return withUserTryLock(db, scope, async (tx) => {
      await requireCloudWriterTx(tx, scope.userId, Date.now());
      const row = (await ownedNotebooks(tx, scope.userId)).rows.find((item) => item.id === notebookId);
      if (!row) throw new NotFound("notebook not found");
      if (row.title !== clean) {
        await tx.query(`UPDATE notebooks SET title = $2, updated_at = $3, rev = nextval('sync_rev') WHERE id = $1`, [
          notebookId,
          clean,
          Date.now(),
        ]);
        await bump(tx, scope.userId);
      }
      return { ok: true, notebook_id: notebookId, title: clean };
    });
  }
  if (action === "archive") {
    if (typeof body.archived !== "boolean") throw new BadRequest("archived must be true or false");
    const archived = body.archived;
    return withUserTryLock(db, scope, async (tx) => {
      await requireCloudWriterTx(tx, scope.userId, Date.now());
      const row = (await ownedNotebooks(tx, scope.userId)).rows.find((item) => item.id === notebookId);
      if (!row) throw new NotFound("notebook not found");
      if (Boolean(row.archived) !== archived) {
        await tx.query(`UPDATE notebooks SET archived = $2, updated_at = $3, rev = nextval('sync_rev') WHERE id = $1`, [
          notebookId,
          archived,
          Date.now(),
        ]);
        await bump(tx, scope.userId);
      }
      return { ok: true, notebook_id: notebookId, archived };
    });
  }
  if (action === "place") {
    if (body.parent_id != null && typeof body.parent_id !== "string") {
      throw new BadRequest("parent_id must be a notebook id or null");
    }
    if (body.before_id != null && typeof body.before_id !== "string") {
      throw new BadRequest("before_id must be a notebook id or null");
    }
    const parent = typeof body.parent_id === "string" && UUID.test(body.parent_id) ? body.parent_id.toLowerCase() : null;
    const before = typeof body.before_id === "string" && UUID.test(body.before_id) ? body.before_id.toLowerCase() : null;
    return withUserTryLock(db, scope, async (tx) => {
      await requireCloudWriterTx(tx, scope.userId, Date.now());
      const all = await ownedNotebooks(tx, scope.userId);
      const rows = new Map(all.rows.map((row) => [row.id, row]));
      const row = rows.get(notebookId);
      if (!row) throw new NotFound("notebook not found");
      if (parent && !rows.has(parent)) throw new NotFound("parent notebook not found");
      if (parent === notebookId) throw new BadRequest("A notebook cannot be placed under itself.");
      for (let up = parent; up; up = shownParent(rows, up)) {
        if (up === notebookId) throw new BadRequest("A notebook cannot be placed under its own child.");
      }
      const siblings = all.rows
        .filter((item) => shownParent(rows, item.id) === parent && item.id !== notebookId)
        .sort((a, b) => (a.position < b.position ? -1 : a.position > b.position ? 1 : a.id < b.id ? -1 : 1));
      const at = before == null ? siblings.length : siblings.findIndex((item) => item.id === before);
      if (before && at < 0) throw new NotFound("before notebook not found");
      const positions = siblings.map((item) => item.position);
      const left = at > 0 ? orderNeighbor(positions, at - 1, -1) : null;
      const right = at < siblings.length ? orderNeighbor(positions, at, 1) : null;
      const position =
        shownParent(rows, notebookId) === parent && (left == null || left < row.position) && (right == null || row.position < right)
          ? row.position
          : positionBetween(left, right);
      await tx.query(
        `UPDATE notebooks SET parent_id = $2, position = $3, updated_at = $4, rev = nextval('sync_rev') WHERE id = $1`,
        [notebookId, parent, position, Date.now()],
      );
      await bump(tx, scope.userId);
      return { ok: true, notebook_id: notebookId, parent_id: parent, position };
    });
  }
  if (action === "delete") {
    if (typeof body.ink_hash !== "string") throw new BadRequest("ink_hash is required");
    return withUserTryLock(db, scope, async (tx) => {
      await requireCloudWriterTx(tx, scope.userId, Date.now());
      const row = (await ownedNotebooks(tx, scope.userId)).rows.find((item) => item.id === notebookId);
      if (!row) throw new NotFound("notebook not found");
      const log = await readyLog(tx, scope.userId, notebookId);
      if (log.ink_hash !== body.ink_hash) throw new BadRequest("Delete refused: the notebook changed.");
      const now = Date.now();
      await tx.query(`UPDATE notebooks SET deleted_at = $2, updated_at = $2, rev = nextval('sync_rev') WHERE id = $1`, [
        notebookId,
        now,
      ]);
      await tx.query(
        `UPDATE notebooks SET parent_id = $2, updated_at = $3, rev = nextval('sync_rev') WHERE parent_id = $1 AND deleted_at IS NULL`,
        [notebookId, row.parent_id, now],
      );
      await bump(tx, scope.userId);
      return { ok: true, notebook_id: notebookId, moved: 0 };
    });
  }
  throw new NotFound("notebook write not found");
}

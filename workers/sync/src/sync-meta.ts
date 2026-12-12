// @ts-nocheck — postgres.js pool/tx generics; behavior matches server sync.ts.
import type postgres from "postgres";
import { planPrepareReconcile } from "./prepare-plan";
export { planPrepareReconcile } from "./prepare-plan";

export const PUSH_LOCK = 42_4242;
export const INLINE_BLOB_MAX_BYTES = 256 * 1024;
/** Cap pull rows so Boox 256MB heap can stage+replay logs on a page (v255 OOM). */
export const PULL_MAX_ROWS = 40;
/** Soft budget for live log bytes returned on one pull page (one oversized log still alone). */
export const PULL_LOG_BYTES_BUDGET = 12 * 1024 * 1024;

import type { InkStore } from "./ink";
export type { InkStore };

type Sql = ReturnType<typeof postgres>;
type Tx = Parameters<Parameters<Sql["begin"]>[0]>[0];
type OwnerTable = "notebooks" | "notebook_logs" | "page_links";


const NOTEBOOK_COLS = [
  "id",
  "title",
  "position",
  "parent_id",
  "created_at",
  "updated_at",
  "deleted_at",
  "archived",
] as const;
const LOG_COLS = [
  "id",
  "notebook_id",
  "ink_hash",
  "ink_bytes",
  "slice_height",
  "conflict_of",
  "created_at",
  "updated_at",
  "deleted_at",
] as const;
const LINK_COLS = ["id", "source_id", "target_id", "created_at", "updated_at", "deleted_at"] as const;

export class BadRequest extends Error {}

export interface NotebookRow {
  id: string;
  title: string;
  position: string;
  parent_id: string | null;
  created_at: number;
  updated_at: number;
  deleted_at: number | null;
  archived: boolean;
  rev: number;
}

export interface BoardRow {
  id: string;
  notebook_id: string | null;
  position: string;
  ink_hash: string | null;
  ink_bytes: number;
  thumb_hash: string | null;
  conflict_of: string | null;
  created_at: number;
  updated_at: number;
  deleted_at: number | null;
  rev: number;
}

export interface LogRow {
  id: string;
  notebook_id: string | null;
  ink_hash: string | null;
  ink_bytes: number;
  slice_height: number;
  conflict_of: string | null;
  created_at: number;
  updated_at: number;
  deleted_at: number | null;
  rev: number;
}

export interface LinkRow {
  id: string;
  source_id: string;
  target_id: string;
  created_at: number;
  updated_at: number;
  deleted_at: number | null;
  rev: number;
}

type Incoming<T> = Omit<T, "rev"> & { base_rev: number };
type NotebookPush = Omit<Incoming<NotebookRow>, "parent_id"> & { parent_id?: string | null };
type Status = "applied" | "conflict_won" | "conflict_lost";
export type ResultStatus = Status | "missing_blob" | "forbidden";

interface Decision<T> {
  status: Status;
  write: Omit<T, "rev"> | null;
  restamp: boolean;
  copy: Omit<T, "rev"> | null;
}

export interface PushBody {
  schema_version: number;
  device_id: string;
  notebooks: NotebookPush[];
  boards: [];
  logs: Incoming<LogRow>[];
  links: Incoming<LinkRow>[];
  blobs: Record<string, string>;
}

export interface PushResult {
  entity: "notebook" | "log" | "link";
  id: string;
  status: ResultStatus;
  rev: number;
}

export interface PullResponse {
  schema_version: number;
  cursor: number;
  has_more: boolean;
  notebooks: NotebookRow[];
  boards: BoardRow[];
  logs: LogRow[];
  links: LinkRow[];
  blobs: Record<string, string>;
}

export type SyncScope = { kind: "user"; userId: string };

export interface LogHead {
  id: string;
  notebook_id: string | null;
  ink_hash: string;
  ink_bytes: number;
  slice_height: number;
  created_at: number;
  updated_at: number;
  rev: number;
}

function b64ToBytes(b64: string): Uint8Array {
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

function bytesToB64(bytes: Uint8Array): string {
  let s = "";
  for (let i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]!);
  return btoa(s);
}

async function sha256Hex(bytes: Uint8Array): Promise<string> {
  const digest = await crypto.subtle.digest("SHA-256", bytes);
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function stripBase<T>(incoming: Incoming<T>): Omit<T, "rev"> {
  const { base_rev: _, ...row } = incoming;
  return row as unknown as Omit<T, "rev">;
}

function withoutRev<T extends object>(row: T): Omit<T, "rev"> {
  const { rev: _, ...rest } = row as T & { rev?: number };
  return rest as Omit<T, "rev">;
}

function needsConflictCopy(
  loser: { ink_hash: string | null; deleted_at: number | null },
  winner: { ink_hash: string | null; deleted_at: number | null },
): boolean {
  if (loser.ink_hash === null || loser.deleted_at !== null) return false;
  return winner.deleted_at !== null || loser.ink_hash !== winner.ink_hash;
}

function inkConflictDecision<
  T extends { id: string; updated_at: number; ink_hash: string | null; deleted_at: number | null },
>(existing: T, row: Omit<T, "rev">, newId: () => string): Decision<T> {
  const incomingWins = row.updated_at > existing.updated_at;
  const winner = incomingWins ? row : existing;
  const loser = incomingWins ? existing : row;
  const copy: Omit<T, "rev"> | null = needsConflictCopy(loser, winner)
    ? ({ ...withoutRev(loser), id: newId(), conflict_of: existing.id, deleted_at: null } as unknown as Omit<T, "rev">)
    : null;
  return incomingWins
    ? { status: "conflict_won", write: row, restamp: false, copy }
    : { status: "conflict_lost", write: null, restamp: true, copy };
}

function sameNotebook(a: Omit<NotebookRow, "rev">, b: Omit<NotebookRow, "rev">): boolean {
  return (
    a.title === b.title &&
    a.position === b.position &&
    a.parent_id === b.parent_id &&
    a.deleted_at === b.deleted_at &&
    a.archived === b.archived &&
    a.updated_at === b.updated_at
  );
}

function sameLog(a: Omit<LogRow, "rev">, b: Omit<LogRow, "rev">): boolean {
  return (
    a.notebook_id === b.notebook_id &&
    a.ink_hash === b.ink_hash &&
    a.ink_bytes === b.ink_bytes &&
    a.slice_height === b.slice_height &&
    a.conflict_of === b.conflict_of &&
    a.deleted_at === b.deleted_at &&
    a.updated_at === b.updated_at
  );
}

function incomingShrinksLog(existing: LogRow, incoming: Omit<LogRow, "rev">): boolean {
  if (existing.deleted_at !== null || incoming.deleted_at !== null) return false;
  if (existing.ink_hash === null || incoming.ink_hash === null) return false;
  if (existing.ink_hash === incoming.ink_hash) return false;
  return incoming.ink_bytes < existing.ink_bytes;
}

function resolveLog(existing: LogRow | null, incoming: Incoming<LogRow>, newId: () => string, liveDevice: boolean): Decision<LogRow> {
  const row = stripBase(incoming);
  if (existing !== null && sameLog(existing, row)) {
    return { status: "applied", write: null, restamp: false, copy: null };
  }
  if (!liveDevice && existing !== null && incomingShrinksLog(existing, row)) {
    const copy = needsConflictCopy(row, existing)
      ? { ...withoutRev(row), id: newId(), conflict_of: existing.id, deleted_at: null }
      : null;
    return { status: "conflict_lost", write: null, restamp: true, copy };
  }
  if (existing === null || incoming.base_rev === existing.rev) {
    return { status: "applied", write: row, restamp: false, copy: null };
  }
  return inkConflictDecision(existing, row, newId);
}

function sameLink(a: Omit<LinkRow, "rev">, b: Omit<LinkRow, "rev">): boolean {
  return (
    a.source_id === b.source_id &&
    a.target_id === b.target_id &&
    a.deleted_at === b.deleted_at &&
    a.updated_at === b.updated_at
  );
}

function resolveLink(existing: LinkRow | null, incoming: Incoming<LinkRow>): Decision<LinkRow> {
  const row = stripBase(incoming);
  if (existing === null || incoming.base_rev === existing.rev) {
    return { status: "applied", write: row, restamp: false, copy: null };
  }
  if (sameLink(existing, row)) return { status: "applied", write: null, restamp: false, copy: null };
  return row.updated_at > existing.updated_at
    ? { status: "conflict_won", write: row, restamp: false, copy: null }
    : { status: "conflict_lost", write: null, restamp: true, copy: null };
}

function resolveNotebook(existing: NotebookRow | null, incoming: NotebookPush): Decision<NotebookRow> {
  const row = stripBase(incoming) as Omit<NotebookRow, "rev"> & { parent_id?: string | null };
  if (row.parent_id === undefined) row.parent_id = existing?.parent_id ?? null;
  if (existing === null) return { status: "applied", write: row, restamp: false, copy: null };
  if (sameNotebook(existing, row)) return { status: "applied", write: null, restamp: false, copy: null };
  if (row.updated_at === 0) return { status: "conflict_lost", write: null, restamp: true, copy: null };
  if (incoming.base_rev === existing.rev) return { status: "applied", write: row, restamp: false, copy: null };
  return row.updated_at > existing.updated_at
    ? { status: "conflict_won", write: row, restamp: false, copy: null }
    : { status: "conflict_lost", write: null, restamp: true, copy: null };
}

function ownedByUser(table: OwnerTable, alias: string, userParam: number): string {
  return `EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = '${table}' AND o.row_id = ${alias}.id AND o.user_id = $${userParam})`;
}

async function rowOwner(tx: Tx, table: OwnerTable, rowId: string): Promise<string | null> {
  const rows = await tx<{ user_id: string }[]>`
    SELECT user_id FROM row_owners WHERE table_name = ${table} AND row_id = ${rowId}`;
  return rows[0]?.user_id ?? null;
}

async function stampOwnership(tx: Tx, table: OwnerTable, rowId: string, userId: string): Promise<void> {
  await tx`
    INSERT INTO row_owners (table_name, row_id, user_id) VALUES (${table}, ${rowId}, ${userId})
    ON CONFLICT (table_name, row_id) DO NOTHING`;
}

async function upsert(
  tx: Tx,
  table: "notebooks" | "notebook_logs" | "page_links",
  cols: readonly string[],
  row: Record<string, unknown>,
): Promise<number> {
  const values = cols.map((c) => row[c]) as postgres.ParameterOrJSON<never>[];
  const ph = cols.map((_, i) => `$${i + 1}`).join(", ");
  const updates = cols
    .filter((c) => c !== "id")
    .map((c) => `${c} = EXCLUDED.${c}`)
    .join(", ");
  const q = `INSERT INTO ${table} (${cols.join(", ")}, rev) VALUES (${ph}, nextval('sync_rev'))
    ON CONFLICT (id) DO UPDATE SET ${updates}, rev = EXCLUDED.rev RETURNING rev`;
  const res = await tx.unsafe<{ rev: number }[]>(q, values);
  return res[0]!.rev;
}

async function restamp(tx: Tx, table: "notebooks" | "notebook_logs" | "page_links", id: string): Promise<number> {
  const res = await tx.unsafe<{ rev: number }[]>(
    `UPDATE ${table} SET rev = nextval('sync_rev') WHERE id = $1 RETURNING rev`,
    [id],
  );
  return res[0]!.rev;
}

async function applyDecision<T extends { id: string; rev: number }>(
  tx: Tx,
  table: "notebooks" | "notebook_logs" | "page_links",
  cols: readonly string[],
  existing: T | null,
  decision: Decision<T>,
  userId: string,
): Promise<number> {
  let rev = existing?.rev ?? 0;
  if (decision.write) rev = await upsert(tx, table, cols, decision.write as Record<string, unknown>);
  else if (decision.restamp && existing) rev = await restamp(tx, table, existing.id);
  if (decision.copy && table === "notebook_logs") {
    const copy = decision.copy as { id: string };
    await upsert(tx, table, LOG_COLS, decision.copy as Record<string, unknown>);
    await stampOwnership(tx, table, copy.id, userId);
  }
  return rev;
}

async function pushEntityGroup<TExisting extends { id: string; rev: number }, TIncoming extends { id: string }>(
  tx: Tx,
  userId: string,
  results: PushResult[],
  entity: PushResult["entity"],
  table: "notebooks" | "notebook_logs" | "page_links",
  cols: readonly string[],
  rows: TIncoming[],
  resolve: (existing: TExisting | null, incoming: TIncoming) => Decision<TExisting>,
  blobMissing: ((row: TIncoming) => boolean) | undefined,
  touch: { mutated: boolean },
): Promise<void> {
  for (const incoming of rows) {
    if (blobMissing?.(incoming)) {
      results.push({ entity, id: incoming.id, status: "missing_blob", rev: 0 });
      continue;
    }
    const owner = await rowOwner(tx, table, incoming.id);
    if (owner !== null && owner !== userId) {
      const notebookId = table === "notebook_logs" ? (incoming as { notebook_id?: string | null }).notebook_id : null;
      const notebookOwner = notebookId ? await rowOwner(tx, "notebooks", notebookId) : null;
      if (notebookOwner !== userId) {
        results.push({ entity, id: incoming.id, status: "forbidden", rev: 0 });
        continue;
      }
      // The notebook owner is the log owner. A mismatched stamp would otherwise
      // reject every push and leave Prepare queued on a rev-0 local row.
      await tx`
        UPDATE row_owners SET user_id = ${userId}
        WHERE table_name = ${table} AND row_id = ${incoming.id} AND user_id = ${owner}`;
    }
    const locked = await tx.unsafe<TExisting[]>(`SELECT * FROM ${table} WHERE id = $1 FOR UPDATE`, [incoming.id]);
    const existing = locked[0] ?? null;
    const decision = resolve(existing, incoming);
    const rev = await applyDecision(tx, table, cols, existing, decision, userId);
    if (decision.write || !existing) await stampOwnership(tx, table, incoming.id, userId);
    if (decision.write || decision.restamp || decision.copy) touch.mutated = true;
    results.push({ entity, id: incoming.id, status: decision.status, rev });
  }
}

async function loadPullRows<T>(
  sql: Sql,
  table: "notebooks" | "notebook_logs" | "page_links",
  ids: string[],
  maxRev: number,
): Promise<T[]> {
  if (!ids.length) return [];
  return sql.unsafe<T[]>(
    `SELECT * FROM ${table} WHERE id = ANY($1::uuid[]) AND rev <= $2 ORDER BY rev`,
    [ids, maxRev],
  );
}

export async function pushMeta(sql: Sql, store: InkStore, body: PushBody, scope: SyncScope, liveDevice = false): Promise<{ results: PushResult[]; mutated: boolean }> {
  for (const [hash, b64] of Object.entries(body.blobs)) {
    const bytes = b64ToBytes(b64);
    if ((await sha256Hex(bytes)) !== hash) throw new BadRequest(`blob ${hash} does not match its sha256`);
    await store.put(hash, bytes);
  }

  const missing = new Set<string>();
  for (const row of body.logs) {
    const hash = row.ink_hash;
    if (hash && row.deleted_at === null && !(hash in body.blobs) && !missing.has(hash)) {
      if (!(await store.has(hash))) missing.add(hash);
    }
  }

  const results: PushResult[] = [];
  const touch = { mutated: false };
  const userId = scope.userId;
  await sql.begin(async (tx) => {
    await tx`SELECT pg_advisory_xact_lock(${PUSH_LOCK})`;
    const inkBlobMissing = (row: { ink_hash: string | null; deleted_at: number | null }) =>
      !!(row.ink_hash && row.deleted_at === null && missing.has(row.ink_hash));
    await pushEntityGroup<NotebookRow, (typeof body.notebooks)[number]>(
      tx,
      userId,
      results,
      "notebook",
      "notebooks",
      NOTEBOOK_COLS,
      body.notebooks,
      (e, i) => resolveNotebook(e, i),
      undefined,
      touch,
    );
    await pushEntityGroup<LogRow, (typeof body.logs)[number]>(
      tx,
      userId,
      results,
      "log",
      "notebook_logs",
      LOG_COLS,
      body.logs,
      (e, i) => resolveLog(e, i, () => crypto.randomUUID(), liveDevice),
      inkBlobMissing,
      touch,
    );
    await pushEntityGroup<LinkRow, (typeof body.links)[number]>(
      tx,
      userId,
      results,
      "link",
      "page_links",
      LINK_COLS,
      body.links,
      (e, i) => resolveLink(e, i),
      undefined,
      touch,
    );
  });
  return { results, mutated: touch.mutated };
}

export async function logHeads(sql: Sql, scope: SyncScope): Promise<LogHead[]> {
  const vis = ownedByUser("notebook_logs", "l", 1);
  return sql.unsafe<LogHead[]>(
    `SELECT l.id, l.notebook_id, l.ink_hash, l.ink_bytes, l.slice_height,
            l.created_at, l.updated_at, l.rev
     FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${vis}
     ORDER BY l.id`,
    [scope.userId],
  );
}

export async function pullMeta(
  sql: Sql,
  store: InkStore,
  schemaVersion: number,
  since: number,
  limit: number,
  scope: SyncScope,
): Promise<PullResponse> {
  const userId = scope.userId;
  const nVis = ownedByUser("notebooks", "n", 2);
  const lVis = ownedByUser("notebook_logs", "l", 2);
  const kVis = ownedByUser("page_links", "k", 2);
  const rowCap = Math.min(Math.max(1, limit), PULL_MAX_ROWS);
  // Overscan so a byte-budget trim still fills a useful page; conflict shelves
  // never enter the stream (restore only needs Ready / tombstones).
  const overscan = Math.min(500, Math.max(rowCap * 4, rowCap + 1));
  const changes = await sql.unsafe<
    { kind: "notebook" | "log" | "link"; id: string; rev: number; ink_bytes: number }[]
  >(
    `SELECT kind, id, rev, ink_bytes FROM (
       SELECT 'notebook'::text AS kind, n.id, n.rev, 0::bigint AS ink_bytes
         FROM notebooks n WHERE n.rev > $1 AND ${nVis}
       UNION ALL
       SELECT 'log', l.id, l.rev, coalesce(l.ink_bytes, 0)
         FROM notebook_logs l
         WHERE l.rev > $1 AND l.conflict_of IS NULL AND ${lVis}
       UNION ALL
       SELECT 'link', k.id, k.rev, 0::bigint
         FROM page_links k WHERE k.rev > $1 AND ${kVis}
     ) changes ORDER BY rev LIMIT $3`,
    [since, userId, overscan + 1],
  );

  const page: typeof changes = [];
  let logBytes = 0;
  let hasMore = changes.length > overscan;
  for (const c of changes.slice(0, overscan)) {
    const add = c.kind === "log" ? Number(c.ink_bytes) || 0 : 0;
    if (
      page.length > 0 &&
      (page.length >= rowCap || (add > 0 && logBytes + add > PULL_LOG_BYTES_BUDGET))
    ) {
      hasMore = true;
      break;
    }
    page.push(c);
    logBytes += add;
  }
  if (changes.length > overscan) hasMore = true;

  const cursor = page.length > 0 ? page[page.length - 1]!.rev : since;
  const maxRev = cursor;
  const notebookIds = page.filter((c) => c.kind === "notebook").map((c) => c.id);
  const logIds = page.filter((c) => c.kind === "log").map((c) => c.id);
  const linkIds = page.filter((c) => c.kind === "link").map((c) => c.id);

  const [notebooks, logs, links] = await Promise.all([
    loadPullRows<NotebookRow>(sql, "notebooks", notebookIds, maxRev),
    loadPullRows<LogRow>(sql, "notebook_logs", logIds, maxRev),
    loadPullRows<LinkRow>(sql, "page_links", linkIds, maxRev),
  ]);

  const blobs: Record<string, string> = {};
  const loadBlob = async (hash: string, kind: string, id: string) => {
    if (hash in blobs) return;
    const size = await store.size(hash);
    if (size == null) {
      throw new BadRequest(
        `missing ink blob ${hash} for ${kind} ${id}; re-sync from a device that still has the file`,
      );
    }
    if (size > INLINE_BLOB_MAX_BYTES) return;
    const bytes = await store.get(hash);
    if (bytes.length > INLINE_BLOB_MAX_BYTES) return;
    blobs[hash] = bytesToB64(bytes);
  };
  // Conflict shelves are excluded from the change stream; skip any that slip in.
  // Ready rows missing blobs fail the page with a named BadRequest (not client 404).
  const outLogs: LogRow[] = [];
  for (const row of logs) {
    if (row.conflict_of != null) continue;
    if (!row.ink_hash || row.deleted_at !== null) {
      outLogs.push(row);
      continue;
    }
    await loadBlob(row.ink_hash, "notebook_log", row.id);
    outLogs.push(row);
  }

  return {
    schema_version: schemaVersion,
    cursor,
    has_more: hasMore,
    notebooks,
    boards: [],
    logs: outLogs,
    links,
    blobs,
  };
}

/** Live Ready log the Boox still holds on disk (Prepare SoT). */
export interface HeldLiveLog {
  id: string;
  ink_hash: string;
  ink_bytes?: number;
}

type LiveOwnedLog = {
  id: string;
  ink_hash: string;
  ink_bytes: number | null;
  notebook_id: string | null;
  slice_height: number | null;
  conflict_of: string | null;
  created_at: number;
  updated_at: number;
};

async function loadLiveOwnedLogs(sql: Sql, scope: SyncScope): Promise<LiveOwnedLog[]> {
  const logOwn = ownedByUser("notebook_logs", "l", 1);
  return sql.unsafe<LiveOwnedLog[]>(
    `SELECT l.id, l.ink_hash, l.ink_bytes, l.notebook_id, l.slice_height, l.conflict_of,
            l.created_at, l.updated_at
     FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL
       AND ${logOwn}`,
    [scope.userId],
  );
}

/**
 * Tombstone live Ready rows whose ink bytes are gone from object storage.
 * Older tip without held_logs.
 */
export async function tombstoneUnreadableLiveLogs(
  sql: Sql,
  store: InkStore,
  scope: SyncScope,
  now = Date.now(),
): Promise<number> {
  let tombstoned = 0;
  await sql.begin(async (tx) => {
    await tx`SELECT pg_advisory_xact_lock(${PUSH_LOCK})`;
    const live = await loadLiveOwnedLogs(tx as unknown as Sql, scope);
    for (const row of live) {
      if (await store.has(row.ink_hash)) continue;
      await upsert(tx, "notebook_logs", LOG_COLS, {
        id: row.id,
        notebook_id: row.notebook_id,
        ink_hash: row.ink_hash,
        ink_bytes: row.ink_bytes,
        slice_height: row.slice_height,
        conflict_of: row.conflict_of,
        created_at: row.created_at,
        updated_at: now,
        deleted_at: now,
      });
      tombstoned++;
    }
  });
  return tombstoned;
}

/**
 * Align cloud live Ready cover to what the live Boox holds after R2 cutover.
 * Device files remain SoT; cloud rows the device does not hold never block Prepare.
 */
export async function reconcilePrepareLiveLogs(
  sql: Sql,
  store: InkStore,
  scope: SyncScope,
  held: HeldLiveLog[],
  now = Date.now(),
): Promise<{ held: number; aligned: number; tombstoned: number }> {
  if (!Array.isArray(held) || held.length === 0) {
    throw new BadRequest(
      "No Ready notebooks on this device to hand off. Open a notebook, then Prepare transfer again.",
    );
  }
  const heldById = new Map<string, string>();
  const heldBytes = new Map<string, number>();
  for (const row of held) {
    const id = typeof row?.id === "string" ? row.id.trim().toLowerCase() : "";
    const hash = typeof row?.ink_hash === "string" ? row.ink_hash.trim().toLowerCase() : "";
    if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(id) || !/^[0-9a-f]{64}$/.test(hash)) {
      throw new BadRequest("held_logs entries need id (uuid) and ink_hash (sha256)");
    }
    heldById.set(id, hash);
    if (typeof row.ink_bytes === "number" && row.ink_bytes >= 0) heldBytes.set(id, row.ink_bytes);
  }
  for (const hash of new Set(heldById.values())) {
    if (!(await store.has(hash))) {
      throw new BadRequest(`Held ink not in cloud yet (${hash.slice(0, 12)}…). Keep Wi‑Fi on and try Prepare transfer again.`);
    }
  }

  let aligned = 0;
  let tombstoned = 0;
  await sql.begin(async (tx) => {
    await tx`SELECT pg_advisory_xact_lock(${PUSH_LOCK})`;
    const live = await loadLiveOwnedLogs(tx as unknown as Sql, scope);
    const plan = planPrepareReconcile(live.map((r) => ({ id: r.id, ink_hash: r.ink_hash })), heldById);
    const byId = new Map(live.map((r) => [r.id, r]));
    for (const a of plan.align) {
      const row = byId.get(a.id)!;
      await upsert(tx, "notebook_logs", LOG_COLS, {
        id: row.id,
        notebook_id: row.notebook_id,
        ink_hash: a.ink_hash,
        ink_bytes: heldBytes.get(a.id) ?? row.ink_bytes,
        slice_height: row.slice_height,
        conflict_of: null,
        created_at: row.created_at,
        updated_at: now,
        deleted_at: null,
      });
      aligned++;
    }
    for (const id of plan.tombstone) {
      const row = byId.get(id)!;
      await upsert(tx, "notebook_logs", LOG_COLS, {
        id: row.id,
        notebook_id: row.notebook_id,
        ink_hash: row.ink_hash,
        ink_bytes: row.ink_bytes,
        slice_height: row.slice_height,
        conflict_of: row.conflict_of,
        created_at: row.created_at,
        updated_at: now,
        deleted_at: now,
      });
      tombstoned++;
    }
  });
  return { held: heldById.size, aligned, tombstoned };
}
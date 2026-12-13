/**
 * Shared sync data plane: push, pull, logHeads, backupStatus, and atomic prepareSeal.
 * Runs identically on Render (pg.Pool) and Cloudflare Workers (postgres.js + R2).
 */

import {
  invalidatePreparedTx,
  leaseStateOf,
  requireDeviceWriterTx,
  sealPreparedTx,
  withUserLock,
  type WriterStatus,
} from "./lease.js";
import {
  resolveLink,
  resolveLog,
  resolveNotebook,
  type BoardRow,
  type Decision,
  type Incoming,
  type LinkRow,
  type LogRow,
  type NotebookPush,
  type NotebookRow,
  type Status,
} from "./lww.js";
import { assertWritablePosition } from "./log-store.js";
import {
  BadRequest,
  base64ToBytes,
  bytesToBase64,
  MissingBlobsError,
  ownedByUserSql,
  SHA256,
  sha256Hex,
  UUID,
  visibilitySql,
  type BlobStore,
  type OwnerTable,
  type SqlClient,
  type SqlRunner,
  type SyncScope,
} from "./types.js";

export const INLINE_BLOB_MAX_BYTES = 256 * 1024;
export const PULL_MAX_ROWS = 40;
export const PULL_LOG_BYTES_BUDGET = 12 * 1024 * 1024;

const NOTEBOOK_COLS =
  ["id", "title", "position", "parent_id", "created_at", "updated_at", "deleted_at", "archived"] as const;
const LOG_COLS =
  ["id", "notebook_id", "ink_hash", "ink_bytes", "slice_height", "conflict_of", "created_at", "updated_at", "deleted_at"] as const;
const LINK_COLS = ["id", "source_id", "target_id", "created_at", "updated_at", "deleted_at"] as const;

export type ResultStatus = Status | "missing_blob" | "forbidden";

export interface PushResult {
  entity: "notebook" | "log" | "link";
  id: string;
  status: ResultStatus;
  rev: number;
}

export interface PushBody {
  schema_version: number;
  device_id: string;
  notebooks: NotebookPush[];
  boards?: unknown[];
  logs: Incoming<LogRow>[];
  links: Incoming<LinkRow>[];
  blobs: Record<string, string>;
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

export interface HeldLiveLog {
  id: string;
  ink_hash: string;
  ink_bytes?: number;
}

export interface BackupMissing {
  table: "boards" | "notebook_logs";
  id: string;
  ink_hash: string;
}

export interface BackupStatus {
  ok: boolean;
  ready_for_device_restore: boolean;
  notebooks: number;
  boards_with_ink: number;
  logs_with_ink: number;
  missing: BackupMissing[];
  note: string;
}

export interface PrepareSealResult {
  status: WriterStatus;
  backup: BackupStatus;
  reconcile: { held: number; aligned: number; tombstoned: number };
}

export function parseHeldLogs(raw: unknown): HeldLiveLog[] | null {
  if (raw == null) return null;
  if (!Array.isArray(raw)) throw new BadRequest("held_logs must be an array");
  return raw.map((row, i) => {
    if (!row || typeof row !== "object") throw new BadRequest(`held_logs[${i}] must be an object`);
    const id = typeof (row as { id?: unknown }).id === "string" ? (row as { id: string }).id.trim() : "";
    const ink_hash =
      typeof (row as { ink_hash?: unknown }).ink_hash === "string"
        ? (row as { ink_hash: string }).ink_hash.trim()
        : "";
    const ink_bytes = (row as { ink_bytes?: unknown }).ink_bytes;
    return typeof ink_bytes === "number" && ink_bytes >= 0 ? { id, ink_hash, ink_bytes } : { id, ink_hash };
  });
}

/** Append replaced ink_hash to notebook_log_versions inside the mutating tx (I-5). */
export async function recordLogVersionTx(
  tx: SqlClient,
  params: {
    logId: string;
    userId: string;
    inkHash: string;
    inkBytes: number;
    replacedByHash: string | null;
    source: "push" | "prepare_reconcile" | "cloud_structure" | "cloud_undo" | "cloud_move_dest" | "cloud_move_src";
    rev: number;
    now: number;
  },
): Promise<void> {
  await tx.query(
    `INSERT INTO notebook_log_versions
       (id, log_id, user_id, ink_hash, ink_bytes, replaced_by_hash, source, rev, created_at)
     VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9)`,
    [
      crypto.randomUUID(),
      params.logId,
      params.userId,
      params.inkHash,
      params.inkBytes,
      params.replacedByHash,
      params.source,
      params.rev,
      params.now,
    ],
  );
}

async function upsertRow(
  tx: SqlClient,
  table: "notebooks" | "notebook_logs" | "page_links",
  cols: readonly string[],
  row: Record<string, unknown>,
): Promise<number> {
  if (table === "notebooks") {
    const stored = (await tx.query<{ position: string }>("SELECT parent_id, position FROM notebooks WHERE id = $1", [row.id])).rows[0]
      ?.position;
    assertWritablePosition(String(row.position), stored);
  }
  const values = cols.map((c) => row[c]);
  const placeholders = cols.map((_, i) => `$${i + 1}`).join(", ");
  const updates = cols
    .filter((c) => c !== "id")
    .map((c) => `${c} = EXCLUDED.${c}`)
    .join(", ");
  const res = await tx.query<{ rev: number }>(
    `INSERT INTO ${table} (${cols.join(", ")}, rev) VALUES (${placeholders}, nextval('sync_rev'))
     ON CONFLICT (id) DO UPDATE SET ${updates}, rev = EXCLUDED.rev
     RETURNING rev`,
    values,
  );
  return Number(res.rows[0].rev);
}

async function restampRow(
  tx: SqlClient,
  table: "notebooks" | "notebook_logs" | "page_links",
  id: string,
): Promise<number> {
  const res = await tx.query<{ rev: number }>(
    `UPDATE ${table} SET rev = nextval('sync_rev') WHERE id = $1 RETURNING rev`,
    [id],
  );
  return Number(res.rows[0].rev);
}

async function rowOwner(tx: SqlClient, table: OwnerTable, rowId: string): Promise<string | null> {
  const res = await tx.query<{ user_id: string }>(
    "SELECT user_id FROM row_owners WHERE table_name = $1 AND row_id = $2",
    [table, rowId],
  );
  return res.rows[0]?.user_id ?? null;
}

async function stampOwnership(tx: SqlClient, table: OwnerTable, rowId: string, scope: SyncScope): Promise<void> {
  if (scope.kind !== "user") return;
  await tx.query(
    "INSERT INTO row_owners (table_name, row_id, user_id) VALUES ($1, $2, $3) ON CONFLICT (table_name, row_id) DO NOTHING",
    [table, rowId, scope.userId],
  );
}

/** Insert a notebook or log row the same way device push does, and stamp the owner. */
export async function insertOwnedRow(
  tx: SqlClient,
  table: "notebooks" | "notebook_logs",
  row: Record<string, unknown>,
  scope: SyncScope,
): Promise<void> {
  await upsertRow(tx, table, table === "notebooks" ? NOTEBOOK_COLS : LOG_COLS, row);
  await stampOwnership(tx, table, String(row.id), scope);
}

async function assertWritable(tx: SqlClient, table: OwnerTable, rowId: string, scope: SyncScope): Promise<boolean> {
  const owner = await rowOwner(tx, table, rowId);
  return scope.kind === "user" ? owner === null || owner === scope.userId : owner === null;
}

async function blobPresenceSet(storage: BlobStore, hashes: Iterable<string>): Promise<Set<string>> {
  const unique = [...new Set(hashes)];
  if (unique.length === 0) return new Set();
  if (storage.listHashes) {
    return storage.listHashes();
  }
  const present = new Set<string>();
  for (const h of unique) {
    if (await storage.has(h)) present.add(h);
  }
  return present;
}

/**
 * Push metadata changes under per-user lock (I-1, I-2, I-3, I-4, I-5).
 * Checks device lease INSIDE the lock, records replaced log hashes in notebook_log_versions,
 * and atomically drops device_prepared -> device_live on any mutating write.
 */
export async function push(
  db: SqlRunner,
  storage: BlobStore,
  body: PushBody,
  scope: SyncScope = { kind: "unowned" },
  now = Date.now(),
): Promise<PushResult[]> {
  for (const [hash, b64] of Object.entries(body.blobs ?? {})) {
    const bytes = base64ToBytes(b64);
    if ((await sha256Hex(bytes)) !== hash) {
      throw new BadRequest(`blob ${hash} does not match its sha256`);
    }
    await storage.put(hash, bytes);
  }

  const neededHashes = new Set<string>();
  for (const row of body.logs ?? []) {
    if (row.ink_hash && row.deleted_at === null && !(row.ink_hash in (body.blobs ?? {}))) {
      neededHashes.add(row.ink_hash);
    }
  }
  const missing = new Set<string>();
  for (const h of neededHashes) {
    if (!(await storage.has(h))) missing.add(h);
  }

  const results: PushResult[] = [];
  await withUserLock(db, scope, async (tx) => {
    const writer = await requireDeviceWriterTx(tx, scope, body.device_id, now);
    let mutated = false;

    const applyGroup = async <TExisting extends { id: string; rev: number }, TIncoming extends { id: string }>(
      entity: PushResult["entity"],
      table: "notebooks" | "notebook_logs" | "page_links",
      cols: readonly string[],
      rows: TIncoming[],
      resolve: (existing: TExisting | null, incoming: TIncoming) => Decision<TExisting>,
      isMissingBlob?: (row: TIncoming) => boolean,
    ) => {
      for (const incoming of rows) {
        if (isMissingBlob?.(incoming)) {
          results.push({ entity, id: incoming.id, status: "missing_blob", rev: 0 });
          continue;
        }
        if (!(await assertWritable(tx, table, incoming.id, scope))) {
          const nbId =
            table === "notebook_logs" && scope.kind === "user"
              ? (incoming as unknown as { notebook_id?: string | null }).notebook_id
              : null;
          const nbOwner = nbId ? await rowOwner(tx, "notebooks", nbId) : null;
          if (scope.kind === "user" && nbOwner === scope.userId) {
            await tx.query(
              "UPDATE row_owners SET user_id = $1 WHERE table_name = $2 AND row_id = $3",
              [scope.userId, table, incoming.id],
            );
          } else {
            results.push({ entity, id: incoming.id, status: "forbidden", rev: 0 });
            continue;
          }
        }
        const existing =
          (await tx.query<TExisting>(`SELECT * FROM ${table} WHERE id = $1 FOR UPDATE`, [incoming.id])).rows[0] ??
          null;
        const decision = resolve(existing, incoming);
        let rev = existing ? Number(existing.rev) : 0;
        if (decision.write) {
          mutated = true;
          if (table === "notebook_logs" && existing) {
            const prev = existing as unknown as LogRow;
            const next = decision.write as unknown as Omit<LogRow, "rev">;
            const prevLive = prev.deleted_at === null && prev.ink_hash !== null;
            const replaced = next.deleted_at !== null || next.ink_hash !== prev.ink_hash;
            if (prevLive && replaced) {
              await recordLogVersionTx(tx, {
                logId: prev.id,
                userId: scope.kind === "user" ? scope.userId : "unowned",
                inkHash: prev.ink_hash!,
                inkBytes: Number(prev.ink_bytes ?? 0),
                replacedByHash: next.deleted_at === null ? next.ink_hash : null,
                source: "push",
                rev: Number(prev.rev),
                now,
              });
            }
          }
          rev = await upsertRow(tx, table, cols, decision.write as Record<string, unknown>);
        } else if (decision.restamp && existing) {
          rev = await restampRow(tx, table, existing.id);
        }
        if (decision.write || !existing) {
          await stampOwnership(tx, table, incoming.id, scope);
        }
        results.push({ entity, id: incoming.id, status: decision.status, rev });
      }
    };

    const inkMissing = (row: { ink_hash: string | null; deleted_at: number | null }) =>
      !!(row.ink_hash && row.deleted_at === null && missing.has(row.ink_hash));

    await applyGroup<NotebookRow, NotebookPush>(
      "notebook",
      "notebooks",
      NOTEBOOK_COLS,
      body.notebooks ?? [],
      (e, i) => resolveNotebook(e, i),
    );
    await applyGroup<LogRow, Incoming<LogRow>>(
      "log",
      "notebook_logs",
      LOG_COLS,
      body.logs ?? [],
      (e, i) => resolveLog(e, i),
      inkMissing,
    );
    await applyGroup<LinkRow, Incoming<LinkRow>>(
      "link",
      "page_links",
      LINK_COLS,
      body.links ?? [],
      (e, i) => resolveLink(e, i),
    );

    if (mutated && scope.kind === "user" && writer && leaseStateOf(writer) === "device_prepared") {
      await invalidatePreparedTx(tx, scope.userId);
    }
  });

  return results;
}

export async function logHeads(db: SqlClient, scope: SyncScope = { kind: "unowned" }): Promise<LogHead[]> {
  const params = scope.kind === "user" ? [scope.userId] : [];
  const lVis = visibilitySql("notebook_logs", "l", scope, 1);
  const res = await db.query<LogHead>(
    `SELECT l.id, l.notebook_id, l.ink_hash, l.ink_bytes, l.slice_height,
            l.created_at, l.updated_at, l.rev
     FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${lVis}
     ORDER BY l.id`,
    params,
  );
  return res.rows.map((r) => ({
    ...r,
    ink_bytes: Number(r.ink_bytes),
    slice_height: Number(r.slice_height),
    created_at: Number(r.created_at),
    updated_at: Number(r.updated_at),
    rev: Number(r.rev),
  }));
}

async function loadPullRows<T>(
  db: SqlClient,
  table: "notebooks" | "notebook_logs" | "page_links",
  ids: string[],
  maxRev: number,
): Promise<T[]> {
  if (!ids.length) return [];
  return (
    await db.query<T>(`SELECT * FROM ${table} WHERE id = ANY($1::uuid[]) AND rev <= $2 ORDER BY rev`, [ids, maxRev])
  ).rows;
}

export async function pull(
  db: SqlClient,
  storage: BlobStore,
  schemaVersion: number,
  since: number,
  limit: number,
  scope: SyncScope = { kind: "unowned" },
): Promise<PullResponse> {
  const params: unknown[] = [since];
  let userParam = 0;
  if (scope.kind === "user") {
    params.push(scope.userId);
    userParam = params.length;
  }
  const nVis = visibilitySql("notebooks", "n", scope, userParam);
  const lVis = visibilitySql("notebook_logs", "l", scope, userParam);
  const kVis = visibilitySql("page_links", "k", scope, userParam);
  const rowCap = Math.min(Math.max(1, limit), PULL_MAX_ROWS);
  const overscan = Math.min(500, Math.max(rowCap * 4, rowCap + 1));
  params.push(overscan + 1);
  const limitParam = params.length;

  const changes = await db.query<{
    kind: "notebook" | "log" | "link";
    id: string;
    rev: number;
    ink_bytes: number;
  }>(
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
     ) changes
     ORDER BY rev
     LIMIT $${limitParam}`,
    params,
  );

  const page: typeof changes.rows = [];
  let logBytes = 0;
  let hasMore = changes.rows.length > overscan;
  for (const c of changes.rows.slice(0, overscan)) {
    const add = c.kind === "log" ? Number(c.ink_bytes) || 0 : 0;
    if (page.length > 0 && (page.length >= rowCap || (add > 0 && logBytes + add > PULL_LOG_BYTES_BUDGET))) {
      hasMore = true;
      break;
    }
    page.push(c);
    logBytes += add;
  }

  const cursor = page.length > 0 ? Number(page[page.length - 1].rev) : since;
  const notebooks = await loadPullRows<NotebookRow>(
    db,
    "notebooks",
    page.filter((c) => c.kind === "notebook").map((c) => c.id),
    cursor,
  );
  const logs = await loadPullRows<LogRow>(
    db,
    "notebook_logs",
    page.filter((c) => c.kind === "log").map((c) => c.id),
    cursor,
  );
  const links = await loadPullRows<LinkRow>(
    db,
    "page_links",
    page.filter((c) => c.kind === "link").map((c) => c.id),
    cursor,
  );

  const blobs: Record<string, string> = {};
  const checkedLarge = new Set<string>();
  const outLogs: LogRow[] = [];
  for (const row of logs) {
    if (row.conflict_of != null) continue;
    if (!row.ink_hash || row.deleted_at !== null) {
      outLogs.push(row);
      continue;
    }
    const hash = row.ink_hash;
    if (!(hash in blobs) && !checkedLarge.has(hash)) {
      if (storage.size) {
        // R2 HEAD avoids reading a 17 MiB blob into 128 MB Worker RAM just to skip inlining it.
        const sz = await storage.size(hash);
        if (sz === null) {
          throw new BadRequest(
            `missing ink blob ${hash} for notebook_log ${row.id}; re-sync from a device that still has the file`,
          );
        }
        if (sz > INLINE_BLOB_MAX_BYTES) {
          checkedLarge.add(hash);
        } else {
          blobs[hash] = bytesToBase64(await storage.get(hash));
        }
      } else {
        if (!(await storage.has(hash))) {
          throw new BadRequest(
            `missing ink blob ${hash} for notebook_log ${row.id}; re-sync from a device that still has the file`,
          );
        }
        const bytes = await storage.get(hash);
        if (bytes.byteLength > INLINE_BLOB_MAX_BYTES) {
          checkedLarge.add(hash);
        } else {
          blobs[hash] = bytesToBase64(bytes);
        }
      }
    }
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

/**
 * Backup completeness check. Uses O(1) R2 listHashes() when available (1 subrequest for <=1,000
 * blobs), falling back to deduplicated storage.has().
 */
export async function backupStatus(
  db: SqlClient,
  storage: BlobStore,
  scope: SyncScope,
  preloadedPresent?: Set<string>,
): Promise<BackupStatus> {
  const params = scope.kind === "user" ? [scope.userId] : [];
  const nOwn = visibilitySql("notebooks", "n", scope, 1);
  const bOwn = visibilitySql("boards", "b", scope, 1);
  const logOwn = visibilitySql("notebook_logs", "l", scope, 1);
  const boardCoveredByLog = `EXISTS (
      SELECT 1 FROM notebook_logs l
      WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL
        AND ${logOwn}
        AND ((b.notebook_id IS NULL AND l.notebook_id IS NULL)
             OR (b.notebook_id IS NOT NULL AND l.notebook_id = b.notebook_id))
    )`;

  const notebooks = await db.query<{ n: number }>(
    `SELECT count(*)::int AS n FROM notebooks n WHERE n.deleted_at IS NULL AND ${nOwn}`,
    params,
  );
  const boards = await db.query<{ id: string; ink_hash: string }>(
    `SELECT b.id, b.ink_hash FROM boards b
     WHERE b.deleted_at IS NULL AND b.conflict_of IS NULL AND ${bOwn} AND b.ink_hash IS NOT NULL
       AND NOT ${boardCoveredByLog}`,
    params,
  );
  const logs = await db.query<{ id: string; ink_hash: string }>(
    `SELECT l.id, l.ink_hash FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${logOwn}`,
    params,
  );

  const present =
    preloadedPresent ??
    (await blobPresenceSet(storage, [
      ...boards.rows.map((r) => r.ink_hash),
      ...logs.rows.map((r) => r.ink_hash),
    ]));

  const missing: BackupMissing[] = [];
  for (const row of boards.rows) {
    if (!present.has(row.ink_hash)) missing.push({ table: "boards", id: row.id, ink_hash: row.ink_hash });
  }
  for (const row of logs.rows) {
    if (!present.has(row.ink_hash)) missing.push({ table: "notebook_logs", id: row.id, ink_hash: row.ink_hash });
  }

  const uncoveredBoards = boards.rows.length;
  const ok = missing.length === 0;
  const ready = ok && uncoveredBoards === 0;
  return {
    ok,
    ready_for_device_restore: ready,
    notebooks: Number(notebooks.rows[0]?.n ?? 0),
    boards_with_ink: uncoveredBoards,
    logs_with_ink: logs.rows.length,
    missing,
    note: ready
      ? "All restore-critical ink blobs are in object storage. Ready notebook logs cover every inked notebook. A fresh signed-in device can pull them."
      : uncoveredBoards > 0
        ? "Uncovered page blob(s) remain — run Prepare transfer on the live Boox so Ready notebook logs cover them before Hand-off."
        : "Some restore-critical ink hashes are in Postgres but missing from object storage. Do not uninstall the Boox until sync re-uploads them.",
  };
}

/**
 * Atomic Prepare seal under per-user lock (closes F1!).
 * Checks live-writer lease FIRST inside the lock before touching any notebook_logs row,
 * reconciles cover (preserving replaced hashes in notebook_log_versions), verifies backup
 * readiness, and seals device_prepared(prepared) in one transaction.
 */
export async function prepareSeal(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  deviceId: string,
  deviceLabel: string,
  heldLogs: HeldLiveLog[] | null,
  now = Date.now(),
): Promise<PrepareSealResult> {
  if (scope.kind !== "user") {
    throw new BadRequest("Google sign-in required to Prepare transfer");
  }
  if (!deviceId || deviceId.length < 8) {
    throw new BadRequest("device_id is required");
  }

  let heldMap: Map<string, { hash: string; bytes?: number }> | null = null;
  if (heldLogs !== null) {
    if (!Array.isArray(heldLogs) || heldLogs.length === 0) {
      throw new BadRequest(
        "No Ready notebooks on this device to hand off. Open a notebook, then Prepare transfer again.",
      );
    }
    heldMap = new Map();
    for (const row of heldLogs) {
      const id = typeof row?.id === "string" ? row.id.trim().toLowerCase() : "";
      const hash = typeof row?.ink_hash === "string" ? row.ink_hash.trim().toLowerCase() : "";
      if (!UUID.test(id) || !SHA256.test(hash)) {
        throw new BadRequest("held_logs entries need id (uuid) and ink_hash (sha256)");
      }
      heldMap.set(id, { hash, bytes: row.ink_bytes });
    }
  }

  // Preload R2 presence once (1 list call on Worker) before acquiring Postgres lock.
  let present: Set<string> | undefined;
  if (storage.listHashes) {
    present = await storage.listHashes();
  } else if (heldMap) {
    present = await blobPresenceSet(
      storage,
      [...heldMap.values()].map((v) => v.hash),
    );
  }

  if (heldMap && present) {
    const missingHeld = [...new Set([...heldMap.values()].map((v) => v.hash))].filter((h) => !present!.has(h));
    if (missingHeld.length > 0) {
      throw new MissingBlobsError(
        `Held ink not in cloud yet (${missingHeld[0].slice(0, 12)}…). Keep Wi‑Fi on and try Prepare transfer again.`,
        missingHeld,
      );
    }
  }

  return withUserLock(db, scope, async (tx) => {
    // F1 FIX: Check writer lease FIRST inside the lock — non-writer cannot tombstone a single row!
    await requireDeviceWriterTx(tx, scope, deviceId, now);

    const logOwn = ownedByUserSql("notebook_logs", "l", 1);
    const live = await tx.query<{
      id: string;
      ink_hash: string;
      ink_bytes: number | null;
      notebook_id: string | null;
      slice_height: number | null;
      conflict_of: string | null;
      created_at: number;
      updated_at: number;
      rev: number;
    }>(
      `SELECT l.id, l.ink_hash, l.ink_bytes, l.notebook_id, l.slice_height, l.conflict_of,
              l.created_at, l.updated_at, l.rev
       FROM notebook_logs l
       WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${logOwn}`,
      [scope.userId],
    );

    if (!present) {
      present = await blobPresenceSet(
        storage,
        live.rows.map((r) => r.ink_hash),
      );
    }

    let aligned = 0;
    let tombstoned = 0;

    if (heldMap) {
      for (const row of live.rows) {
        const held = heldMap.get(row.id);
        if (held) {
          if (row.ink_hash === held.hash && (held.bytes == null || Number(row.ink_bytes) === held.bytes)) {
            continue;
          }
          await recordLogVersionTx(tx, {
            logId: row.id,
            userId: scope.userId,
            inkHash: row.ink_hash,
            inkBytes: Number(row.ink_bytes ?? 0),
            replacedByHash: held.hash,
            source: "prepare_reconcile",
            rev: Number(row.rev),
            now,
          });
          await upsertRow(tx, "notebook_logs", LOG_COLS, {
            id: row.id,
            notebook_id: row.notebook_id,
            ink_hash: held.hash,
            ink_bytes: held.bytes ?? Number(row.ink_bytes ?? 0),
            slice_height: row.slice_height,
            conflict_of: null,
            created_at: Number(row.created_at),
            updated_at: now,
            deleted_at: null,
          });
          aligned++;
        } else {
          await recordLogVersionTx(tx, {
            logId: row.id,
            userId: scope.userId,
            inkHash: row.ink_hash,
            inkBytes: Number(row.ink_bytes ?? 0),
            replacedByHash: null,
            source: "prepare_reconcile",
            rev: Number(row.rev),
            now,
          });
          await upsertRow(tx, "notebook_logs", LOG_COLS, {
            id: row.id,
            notebook_id: row.notebook_id,
            ink_hash: row.ink_hash,
            ink_bytes: Number(row.ink_bytes ?? 0),
            slice_height: row.slice_height,
            conflict_of: row.conflict_of,
            created_at: Number(row.created_at),
            updated_at: now,
            deleted_at: now,
          });
          tombstoned++;
        }
      }
    } else {
      for (const row of live.rows) {
        if (present.has(row.ink_hash)) continue;
        await recordLogVersionTx(tx, {
          logId: row.id,
          userId: scope.userId,
          inkHash: row.ink_hash,
          inkBytes: Number(row.ink_bytes ?? 0),
          replacedByHash: null,
          source: "prepare_reconcile",
          rev: Number(row.rev),
          now,
        });
        await upsertRow(tx, "notebook_logs", LOG_COLS, {
          id: row.id,
          notebook_id: row.notebook_id,
          ink_hash: row.ink_hash,
          ink_bytes: Number(row.ink_bytes ?? 0),
          slice_height: row.slice_height,
          conflict_of: row.conflict_of,
          created_at: Number(row.created_at),
          updated_at: now,
          deleted_at: now,
        });
        tombstoned++;
      }
    }

    const backup = await backupStatus(tx, storage, scope, present);
    if (!backup.ready_for_device_restore) {
      if (backup.missing.length > 0) {
        const missingHashes = [...new Set(backup.missing.map((m) => m.ink_hash))];
        throw new MissingBlobsError(
          `Cloud backup not ready (${backup.missing.length} ink file(s) still missing). Keep Wi‑Fi on and try Prepare transfer again.`,
          missingHashes,
        );
      }
      throw new BadRequest(
        backup.boards_with_ink > 0
          ? "Uncovered page blob(s) remain — run Prepare transfer again after Ready logs cover them."
          : "Cloud backup not ready. Wait until notebooks are in the cloud, then Prepare transfer again.",
      );
    }

    const status = await sealPreparedTx(tx, scope.userId, deviceLabel, now);
    return {
      status,
      backup,
      reconcile: { held: heldMap?.size ?? 0, aligned, tombstoned },
    };
  });
}

/**
 * Page lists while the cloud holds the lease.
 * Ink stays in the Ready blob. page_placements is the only structure the cloud writes.
 */

import { readSliceIndex, readSliceIndexStream, ZdlFormatError } from "../../zdl/dist/zdl.js";
import { positionBetween } from "./order.js";
import {
  BadRequest,
  UUID,
  type BlobStore,
  type SqlClient,
  type SyncScope,
} from "./types.js";

export interface PlacementRow {
  page_id: string;
  home_log: string;
  home_hash: string;
  log_id: string;
  log_hash: string;
  position: string;
  deleted_at: number | null;
  rev: number;
}

export interface ReadyHead {
  id: string;
  notebook_id: string | null;
  ink_hash: string;
  ink_bytes: number;
  created_at: number;
  updated_at: number;
  rev: number;
}

export interface PlacedPage {
  id: string;
  log_id: string;
  notebook_id: string | null;
  home_log: string;
  home_notebook_id: string | null;
  position: string;
  deleted: boolean;
}

export interface LibraryView {
  logs: ReadyHead[];
  pages: PlacedPage[];
  rows: PlacementRow[];
  bases: Map<string, string[]>;
  applyRows: boolean;
}

const LOG_PAGES = "SELECT page_ids FROM log_pages WHERE ink_hash = $1";
const INSERT_LOG_PAGES = `INSERT INTO log_pages (ink_hash, page_ids, created_at)
  VALUES ($1, $2::text[], $3) ON CONFLICT (ink_hash) DO NOTHING`;
const PLACEMENTS = `SELECT page_id, home_log, home_hash, log_id, log_hash, position, deleted_at, rev
  FROM page_placements WHERE user_id = $1 AND epoch = $2`;

export function baseKeys(count: number): string[] {
  const keys: string[] = [];
  let prev: string | null = null;
  for (let i = 0; i < count; i++) {
    prev = positionBetween(prev, null);
    keys.push(prev);
  }
  return keys;
}

export function comparePlace(a: { position: string; id: string }, b: { position: string; id: string }): number {
  if (a.position < b.position) return -1;
  if (a.position > b.position) return 1;
  return a.id < b.id ? -1 : a.id > b.id ? 1 : 0;
}

export async function indexLogPages(db: SqlClient, storage: BlobStore, hash: string, now = Date.now()): Promise<string[]> {
  const found = await db.query<{ page_ids: string[] }>(LOG_PAGES, [hash]);
  if (found.rows[0]) return found.rows[0].page_ids.map(String);
  let ids: string[];
  try {
    if (storage.open) {
      const opened = await storage.open(hash);
      if (!opened) throw new BadRequest("ink log blob missing");
      ids = (await readSliceIndexStream(opened.body)).map((slice) => slice.id);
    } else {
      ids = readSliceIndex(await storage.get(hash)).map((slice) => slice.id);
    }
  } catch (err) {
    if (err instanceof ZdlFormatError) throw new BadRequest(err.message);
    throw err;
  }
  await db.query(INSERT_LOG_PAGES, [hash, ids, now]);
  const again = await db.query<{ page_ids: string[] }>(LOG_PAGES, [hash]);
  return (again.rows[0]?.page_ids ?? ids).map(String);
}

export async function claimEpoch(db: SqlClient, userId: string): Promise<number> {
  const found = await db.query<{ claimed_at: string | number }>(
    `SELECT claimed_at FROM live_writers WHERE user_id = $1`,
    [userId],
  );
  return Number(found.rows[0]?.claimed_at ?? 0);
}

export function cleanBase(ids: string[]): boolean {
  const seen = new Set<string>();
  for (const id of ids) {
    if (!UUID.test(id) || seen.has(id)) return false;
    seen.add(id);
  }
  return true;
}

export async function loadPlacements(db: SqlClient, userId: string, epoch: number): Promise<PlacementRow[]> {
  const res = await db.query<PlacementRow>(PLACEMENTS, [userId, epoch]);
  return res.rows.map((row) => ({
    ...row,
    page_id: String(row.page_id),
    home_log: String(row.home_log),
    log_id: String(row.log_id),
    deleted_at: row.deleted_at == null ? null : Number(row.deleted_at),
    rev: Number(row.rev),
  }));
}

export function inForce(rows: PlacementRow[], logs: ReadyHead[]): PlacementRow[] {
  const head = new Map(logs.map((log) => [log.id, log.ink_hash]));
  return rows.filter(
    (row) => head.get(row.home_log) === row.home_hash && head.get(row.log_id) === row.log_hash,
  );
}

export async function libraryView(
  db: SqlClient,
  scope: SyncScope,
  storage: BlobStore,
  logs: ReadyHead[],
  apply: boolean,
  now = Date.now(),
): Promise<LibraryView> {
  const bases = new Map<string, string[]>();
  const hashes = [...new Set(logs.map((log) => log.ink_hash).filter(Boolean))];
  const indexed = new Map<string, string[]>();
  if (hashes.length > 0) {
    const found = await db.query<{ ink_hash: string; page_ids: string[] }>(
      `SELECT ink_hash, page_ids FROM log_pages WHERE ink_hash = ANY($1::text[])`,
      [hashes],
    );
    for (const row of found.rows) indexed.set(String(row.ink_hash), row.page_ids.map(String));
  }
  for (const log of logs) {
    if (!log.ink_hash || bases.has(log.id)) continue;
    const ids = indexed.get(log.ink_hash) ?? (await indexLogPages(db, storage, log.ink_hash, now));
    indexed.set(log.ink_hash, ids);
    bases.set(log.id, ids);
  }
  const counts = new Map<string, number>();
  for (const ids of bases.values()) {
    for (const id of ids) counts.set(id, (counts.get(id) ?? 0) + 1);
  }
  const loaded =
    apply && scope.kind === "user" ? await loadPlacements(db, scope.userId, await claimEpoch(db, scope.userId)) : [];
  const rows = apply ? inForce(loaded, logs) : [];
  const byPage = new Map(rows.map((row) => [row.page_id, row]));
  const logById = new Map(logs.map((log) => [log.id, log]));
  const pages: PlacedPage[] = [];
  for (const log of logs) {
    const ids = bases.get(log.id) ?? [];
    const keys = baseKeys(ids.length);
    ids.forEach((id, index) => {
      const clean = cleanBase(ids);
      const row = clean && (counts.get(id) ?? 0) === 1 ? byPage.get(id) : undefined;
      if (row && row.home_log !== log.id) return;
      const logId = row ? row.log_id : log.id;
      const placed = logById.get(logId) ?? log;
      pages.push({
        id,
        log_id: logId,
        notebook_id: placed.notebook_id,
        home_log: row ? row.home_log : log.id,
        home_notebook_id: log.notebook_id,
        position: row ? row.position : keys[index],
        deleted: row?.deleted_at != null,
      });
    });
  }
  return { logs, pages, rows, bases, applyRows: apply };
}

export function listOf(view: LibraryView, logId: string): PlacedPage[] {
  return view.pages.filter((page) => page.log_id === logId && !page.deleted).sort(comparePlace);
}

export function pageIn(view: LibraryView, pageId: string): PlacedPage | undefined {
  const hits = view.pages.filter((page) => page.id === pageId);
  if (hits.length !== 1) return undefined;
  return hits[0];
}

import { loadWriter, leaseStateOf, returnStateOf } from "./lease.js";
import { shownParent } from "./tree.js";
import { libraryView, listOf, type ReadyHead } from "./placements.js";
import {
  NotFound,
  UUID,
  visibilitySql,
  type BlobStore,
  type SqlClient,
  type SyncScope,
} from "./types.js";

export const SCRATCHPAD = "scratchpad";
/** Java NotebookPaper.SCRATCHPAD_ID. ready(Scratchpad) is the log with this id. */
export const SCRATCHPAD_LOG = "879af025-de31-3e36-8c0b-fc7ac9269da8";

export interface WebNotebook {
  id: string;
  kind: "scratchpad" | "notebook";
  title: string;
  position: string | null;
  parent_id: string | null;
  page_count: number;
  last_edited_at: number | null;
  updated_at: number | null;
  rev: number | null;
}

export interface WebPageLink {
  id: string;
  direction: "out" | "in";
  other_id: string;
  other_notebook_id: string;
  other_notebook_title: string;
  other_index: number;
  other_count: number;
}

export interface WebPage {
  id: string;
  notebook_id: string | null;
  ink_notebook_id: string;
  position: string;
  ink_hash: string | null;
  ink_bytes: number;
  created_at: number;
  updated_at: number;
  rev: number;
  links: WebPageLink[];
}

export interface PagePlace {
  page_id: string;
  notebook_id: string;
  notebook_title: string;
  index: number;
  count: number;
}

type LogRow = {
  id: string;
  notebook_id: string | null;
  ink_hash: string | null;
  ink_bytes: number;
  created_at: number;
  updated_at: number;
  rev: number;
};

type NotebookRow = {
  id: string;
  title: string;
  position: string | null;
  parent_id: string | null;
  updated_at: number;
  rev: number;
};

function scopeParams(scope: SyncScope): unknown[] {
  return scope.kind === "user" ? [scope.userId] : [];
}

function notebookParam(raw: string): string | null {
  if (raw === SCRATCHPAD) return null;
  if (!UUID.test(raw)) throw new NotFound("notebook not found");
  return raw.toLowerCase();
}

function webNotebook(id: string | null): string {
  return id ?? SCRATCHPAD;
}

function readyIdSql(notebookId: string | null, params: unknown[]): string {
  if (notebookId === null) return `l.notebook_id IS NULL AND l.id = '${SCRATCHPAD_LOG}'`;
  params.push(notebookId);
  return `l.notebook_id = $${params.length} AND l.id = $${params.length}`;
}

async function readyLogs(db: SqlClient, scope: SyncScope): Promise<LogRow[]> {
  const params = scopeParams(scope);
  const res = await db.query<LogRow>(
    `SELECT l.* FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL
       AND ${visibilitySql("notebook_logs", "l", scope, 1)}
       AND (
         (l.notebook_id IS NULL AND l.id = '${SCRATCHPAD_LOG}')
         OR EXISTS (
           SELECT 1 FROM notebooks n
           WHERE n.id = l.id AND n.id = l.notebook_id AND n.deleted_at IS NULL
             AND ${visibilitySql("notebooks", "n", scope, 1)}
         )
       )
     ORDER BY l.id`,
    params,
  );
  return res.rows;
}

async function readyLog(db: SqlClient, scope: SyncScope, notebookId: string | null): Promise<LogRow | null> {
  const params = scopeParams(scope);
  const id = readyIdSql(notebookId, params);
  const res = await db.query<LogRow>(
    `SELECT l.* FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL
       AND ${visibilitySql("notebook_logs", "l", scope, 1)} AND ${id}
     LIMIT 1`,
    params,
  );
  return res.rows[0] ?? null;
}

function asHead(log: LogRow): ReadyHead | null {
  if (!log.ink_hash) return null;
  return {
    id: String(log.id),
    notebook_id: log.notebook_id,
    ink_hash: log.ink_hash,
    ink_bytes: Number(log.ink_bytes ?? 0),
    created_at: Number(log.created_at),
    updated_at: Number(log.updated_at),
    rev: Number(log.rev),
  };
}

async function liveNotebook(db: SqlClient, id: string, scope: SyncScope): Promise<void> {
  const params = scopeParams(scope);
  const res = await db.query(
    `SELECT n.id FROM notebooks n WHERE n.id = $${params.length + 1} AND n.deleted_at IS NULL AND ${visibilitySql("notebooks", "n", scope, 1)}`,
    [...params, id],
  );
  if (res.rows.length === 0) throw new NotFound("notebook not found");
}

async function viewOf(db: SqlClient, scope: SyncScope, storage: BlobStore, now = Date.now()) {
  const logs = (await readyLogs(db, scope)).map(asHead).filter((log): log is ReadyHead => log !== null);
  let apply = false;
  if (scope.kind === "user") {
    const row = await loadWriter(db, scope.userId);
    const state = row ? leaseStateOf(row, now) : null;
    apply =
      state === "cloud_live" ||
      (state === "handoff_open" && row != null && returnStateOf(row) === "cloud_live");
  }
  return libraryView(db, scope, storage, logs, apply, now);
}

export async function placesOf(
  db: SqlClient,
  pageIds: string[],
  scope: SyncScope,
  storage?: BlobStore,
): Promise<Map<string, PagePlace>> {
  const out = new Map<string, PagePlace>();
  if (pageIds.length === 0 || !storage) return out;
  const want = new Set(pageIds.map((id) => id.toLowerCase()));
  const view = await viewOf(db, scope, storage);
  const params = scopeParams(scope);
  const nbIds = [...new Set(view.logs.map((log) => log.notebook_id).filter((id): id is string => id !== null))];
  const titles = new Map<string, string>();
  if (nbIds.length > 0) {
    const named = await db.query<{ id: string; title: string }>(
      `SELECT n.id, n.title FROM notebooks n
       WHERE n.deleted_at IS NULL AND ${visibilitySql("notebooks", "n", scope, 1)} AND n.id = ANY($${params.length + 1}::uuid[])`,
      [...params, nbIds],
    );
    for (const n of named.rows) titles.set(n.id, n.title);
  }
  for (const log of view.logs) {
    if (log.notebook_id !== null && !titles.has(log.notebook_id)) continue;
    const pages = listOf(view, log.id);
    pages.forEach((page, i) => {
      const id = page.id.toLowerCase();
      if (!want.has(id) || out.has(id)) return;
      out.set(id, {
        page_id: page.id,
        notebook_id: webNotebook(page.notebook_id),
        notebook_title: page.notebook_id === null ? "Scratchpad" : titles.get(page.notebook_id)!,
        index: i + 1,
        count: pages.length,
      });
    });
  }
  return out;
}

async function linksForPages(db: SqlClient, pageIds: string[], scope: SyncScope, storage?: BlobStore) {
  const byPage = new Map<string, WebPageLink[]>();
  for (const id of pageIds) byPage.set(id, []);
  if (pageIds.length === 0) return byPage;
  const params = scopeParams(scope);
  const links = await db.query<{ id: string; source_id: string; target_id: string }>(
    `SELECT k.id, k.source_id, k.target_id FROM page_links k
     WHERE k.deleted_at IS NULL AND ${visibilitySql("page_links", "k", scope, 1)}
       AND (k.source_id = ANY($${params.length + 1}::uuid[]) OR k.target_id = ANY($${params.length + 1}::uuid[]))`,
    [...params, pageIds],
  );
  if (links.rows.length === 0) return byPage;
  const others = new Set<string>();
  for (const link of links.rows) {
    others.add(link.source_id);
    others.add(link.target_id);
  }
  const places = await placesOf(db, [...others], scope, storage);
  for (const link of links.rows) {
    const push = (pageId: string, direction: "out" | "in", other: string) => {
      const place = places.get(other.toLowerCase());
      if (!place || !byPage.has(pageId)) return;
      byPage.get(pageId)!.push({
        id: link.id,
        direction,
        other_id: other,
        other_notebook_id: place.notebook_id,
        other_notebook_title: place.notebook_title,
        other_index: place.index,
        other_count: place.count,
      });
    };
    if (pageIds.includes(link.source_id)) push(link.source_id, "out", link.target_id);
    if (pageIds.includes(link.target_id)) push(link.target_id, "in", link.source_id);
  }
  for (const list of byPage.values()) {
    list.sort((a, b) => (a.direction !== b.direction ? (a.direction === "out" ? -1 : 1) : a.other_index - b.other_index));
  }
  return byPage;
}

export async function listNotebooks(
  db: SqlClient,
  scope: SyncScope,
  storage?: BlobStore,
): Promise<WebNotebook[]> {
  const params = scopeParams(scope);
  const notebooks = await db.query<NotebookRow>(
    `SELECT n.* FROM notebooks n
     WHERE n.deleted_at IS NULL AND ${visibilitySql("notebooks", "n", scope, 1)}
     ORDER BY n.position, n.id`,
    params,
  );
  const ready = new Map<string | null, { page_count: number; last_edited_at: number | null }>();
  if (storage) {
    const logs = await readyLogs(db, scope);
    const view = await viewOf(db, scope, storage);
    for (const log of logs) {
      const head = asHead(log);
      ready.set(log.notebook_id, {
        page_count: head ? listOf(view, head.id).length : 0,
        last_edited_at: Number(log.updated_at),
      });
    }
  }
  const meta = (id: string | null) => ready.get(id) ?? { page_count: 0, last_edited_at: null };
  const tree = new Map(notebooks.rows.map((n) => [n.id, { id: n.id, parent_id: n.parent_id }]));
  const scratch = meta(null);
  return [
    {
      id: SCRATCHPAD,
      kind: "scratchpad",
      title: "Scratchpad",
      position: null,
      parent_id: null,
      page_count: scratch.page_count,
      last_edited_at: scratch.last_edited_at,
      updated_at: null,
      rev: null,
    },
    ...notebooks.rows.map((n) => {
      const row = meta(n.id);
      return {
        id: n.id,
        kind: "notebook" as const,
        title: n.title,
        position: n.position,
        parent_id: shownParent(tree, n.id),
        page_count: row.page_count,
        last_edited_at: row.last_edited_at,
        updated_at: Number(n.updated_at),
        rev: Number(n.rev),
      };
    }),
  ];
}

export async function listPages(
  db: SqlClient,
  rawNotebookId: string,
  scope: SyncScope,
  storage?: BlobStore,
  includeLinks = true,
): Promise<WebPage[]> {
  const notebookId = notebookParam(rawNotebookId);
  if (notebookId !== null) await liveNotebook(db, notebookId, scope);
  if (!storage) return [];
  const log = await readyLog(db, scope, notebookId);
  const head = log ? asHead(log) : null;
  const view = head ? await viewOf(db, scope, storage) : null;
  const listed = view && head ? listOf(view, head.id) : [];
  const rows = listed.map((page) => ({
    id: page.id,
    notebook_id: notebookId,
    ink_notebook_id: webNotebook(page.home_notebook_id),
    position: page.position,
    ink_hash: null,
    ink_bytes: 0,
    created_at: Number(log!.created_at),
    updated_at: Number(log!.updated_at),
    rev: Number(log!.rev),
  }));
  if (!includeLinks) return rows.map((row) => ({ ...row, links: [] }));
  const links = await linksForPages(
    db,
    rows.map((r) => r.id),
    scope,
    storage,
  );
  return rows.map((row) => ({ ...row, links: links.get(row.id) ?? [] }));
}

export async function placeOfPage(
  db: SqlClient,
  pageId: string,
  scope: SyncScope,
  storage?: BlobStore,
): Promise<PagePlace> {
  if (!UUID.test(pageId)) throw new NotFound("page not found");
  const place = (await placesOf(db, [pageId.toLowerCase()], scope, storage)).get(pageId.toLowerCase());
  if (!place) throw new NotFound("page not found");
  return place;
}

export async function notebookInkHash(
  db: SqlClient,
  rawNotebookId: string,
  scope: SyncScope,
): Promise<string> {
  const notebookId = rawNotebookId === SCRATCHPAD ? null : rawNotebookId;
  if (notebookId !== null) {
    if (!UUID.test(notebookId)) throw new NotFound("notebook not found");
    await liveNotebook(db, notebookId.toLowerCase(), scope);
  }
  const log = await readyLog(db, scope, notebookId === null ? null : notebookId.toLowerCase());
  if (!log?.ink_hash) throw new NotFound("ink log not found");
  return log.ink_hash;
}

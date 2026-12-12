import { shownParent, type SqlClient, type SyncScope } from "@zetteldraw/sync";
import { readSliceIndex, ZdlFormatError } from "@zetteldraw/zdl";
import type { R2BlobStore } from "./blob-store";

const SCRATCHPAD = "scratchpad";
const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

export class WebNotFound extends Error {
  override name = "NotFound";
}

type Scope = Extract<SyncScope, { kind: "user" }>;

type LogRow = {
  notebook_id: string | null;
  ink_hash: string | null;
  created_at: number | string;
  updated_at: number | string;
  rev: number | string;
};

type NotebookRow = {
  id: string;
  title: string;
  position: string | null;
  parent_id: string | null;
  updated_at: number | string;
  rev: number | string;
};

const sliceIndexByHash = new Map<string, ReturnType<typeof readSliceIndex>>();

function owned(table: string, alias: string): string {
  return `EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = '${table}' AND o.row_id = ${alias}.id AND o.user_id = $1)`;
}

function notebookId(raw: string): string | null {
  if (raw === SCRATCHPAD) return null;
  if (!UUID.test(raw)) throw new WebNotFound("notebook not found");
  return raw.toLowerCase();
}

async function readyLog(db: SqlClient, scope: Scope, id: string | null): Promise<LogRow | null> {
  const nb = id === null ? "l.notebook_id IS NULL" : "l.notebook_id = $2";
  const res = await db.query<LogRow>(
    `SELECT l.notebook_id, l.ink_hash, l.created_at, l.updated_at, l.rev
     FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND ${owned("notebook_logs", "l")} AND ${nb}
     ORDER BY l.updated_at DESC, l.rev DESC
     LIMIT 1`,
    id === null ? [scope.userId] : [scope.userId, id],
  );
  return res.rows[0] ?? null;
}

async function slicesOf(ink: R2BlobStore, hash: string) {
  const cached = sliceIndexByHash.get(hash);
  if (cached) return cached;
  const slices = readSliceIndex(await ink.get(hash));
  sliceIndexByHash.set(hash, slices);
  return slices;
}

async function livePages(db: SqlClient, ink: R2BlobStore, scope: Scope, id: string | null) {
  const log = await readyLog(db, scope, id);
  if (!log?.ink_hash) return [];
  try {
    const slices = await slicesOf(ink, log.ink_hash);
    return slices.map((slice, i) => ({
      id: slice.id,
      notebook_id: id,
      position: String(i).padStart(10, "0"),
      ink_hash: null,
      ink_bytes: 0,
      created_at: Number(log.created_at),
      updated_at: Number(log.updated_at),
      rev: Number(log.rev),
    }));
  } catch (err) {
    if (err instanceof ZdlFormatError) return [];
    throw err;
  }
}

export async function listNotebooks(db: SqlClient, scope: Scope) {
  const notebooks = await db.query<NotebookRow>(
    `SELECT n.id, n.title, n.position, n.parent_id, n.updated_at, n.rev
     FROM notebooks n
     WHERE n.deleted_at IS NULL AND ${owned("notebooks", "n")}
     ORDER BY n.position, n.id`,
    [scope.userId],
  );
  const logs = await db.query<LogRow>(
    `SELECT DISTINCT ON (l.notebook_id) l.notebook_id, l.ink_hash, l.updated_at
     FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND ${owned("notebook_logs", "l")}
     ORDER BY l.notebook_id, l.updated_at DESC, l.rev DESC`,
    [scope.userId],
  );
  const ready = new Map<string | null, { page_count: number; last_edited_at: number | null }>();
  for (const log of logs.rows) {
    if (!log.ink_hash) continue;
    const cached = sliceIndexByHash.get(log.ink_hash);
    ready.set(log.notebook_id, {
      page_count: cached ? cached.length : -1,
      last_edited_at: Number(log.updated_at),
    });
  }
  const meta = (id: string | null) => ready.get(id) ?? { page_count: 0, last_edited_at: null };
  const tree = new Map(notebooks.rows.map((n) => [n.id, { id: n.id, parent_id: n.parent_id }]));
  const scratch = meta(null);
  return {
    notebooks: [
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
          kind: "notebook",
          title: n.title,
          position: n.position,
          parent_id: shownParent(tree, n.id),
          page_count: row.page_count,
          last_edited_at: row.last_edited_at,
          updated_at: Number(n.updated_at),
          rev: Number(n.rev),
        };
      }),
    ],
  };
}

async function placesOf(db: SqlClient, ink: R2BlobStore, scope: Scope, pageIds: string[]) {
  const out = new Map<string, { notebook_id: string; notebook_title: string; index: number; count: number }>();
  const want = new Set(pageIds.map((id) => id.toLowerCase()));
  if (want.size === 0) return out;
  const logs = await db.query<LogRow>(
    `SELECT l.notebook_id, l.ink_hash FROM notebook_logs l
     WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${owned("notebook_logs", "l")}`,
    [scope.userId],
  );
  const nbIds = [...new Set(logs.rows.map((l) => l.notebook_id).filter((id): id is string => id !== null))];
  const titles = new Map<string, string>();
  if (nbIds.length > 0) {
    const named = await db.query<{ id: string; title: string }>(
      `SELECT n.id, n.title FROM notebooks n
       WHERE n.deleted_at IS NULL AND ${owned("notebooks", "n")} AND n.id = ANY($2::uuid[])`,
      [scope.userId, nbIds],
    );
    for (const n of named.rows) titles.set(n.id, n.title);
  }
  for (const log of logs.rows) {
    if (out.size >= want.size || !log.ink_hash) break;
    const nb = log.notebook_id;
    if (nb !== null && !titles.has(nb)) continue;
    let slices;
    try {
      slices = await slicesOf(ink, log.ink_hash);
    } catch (err) {
      if (err instanceof ZdlFormatError) continue;
      throw err;
    }
    slices.forEach((slice, i) => {
      const id = slice.id.toLowerCase();
      if (!want.has(id) || out.has(id)) return;
      out.set(id, {
        notebook_id: nb === null ? SCRATCHPAD : nb,
        notebook_title: nb === null ? "Scratchpad" : titles.get(nb)!,
        index: i + 1,
        count: slices.length,
      });
    });
  }
  return out;
}

export async function listPages(
  db: SqlClient,
  ink: R2BlobStore,
  scope: Scope,
  rawNotebookId: string,
  includeLinks: boolean,
) {
  const id = notebookId(rawNotebookId);
  if (id !== null) {
    const live = await db.query(
      `SELECT n.id FROM notebooks n WHERE n.id = $2 AND n.deleted_at IS NULL AND ${owned("notebooks", "n")}`,
      [scope.userId, id],
    );
    if (live.rows.length === 0) throw new WebNotFound("notebook not found");
  }
  const pages = await livePages(db, ink, scope, id);
  if (!includeLinks || pages.length === 0) {
    return { notebook_id: rawNotebookId, pages: pages.map((p) => ({ ...p, links: [] })), ink_url: `/web/notebooks/${rawNotebookId}/ink` };
  }
  const pageIds = pages.map((p) => p.id);
  const links = await db.query<{ id: string; source_id: string; target_id: string }>(
    `SELECT k.id, k.source_id, k.target_id FROM page_links k
     WHERE k.deleted_at IS NULL AND ${owned("page_links", "k")}
       AND (k.source_id = ANY($2::uuid[]) OR k.target_id = ANY($2::uuid[]))`,
    [scope.userId, pageIds],
  );
  const others = new Set<string>();
  for (const link of links.rows) {
    others.add(link.source_id);
    others.add(link.target_id);
  }
  const places = await placesOf(db, ink, scope, [...others]);
  const byPage = new Map(pageIds.map((pid) => [pid, [] as Array<Record<string, unknown>>]));
  for (const link of links.rows) {
    if (byPage.has(link.source_id)) {
      const place = places.get(link.target_id.toLowerCase());
      if (place) {
        byPage.get(link.source_id)!.push({
          id: link.id,
          direction: "out",
          other_id: link.target_id,
          other_notebook_id: place.notebook_id,
          other_notebook_title: place.notebook_title,
          other_index: place.index,
          other_count: place.count,
        });
      }
    }
    if (byPage.has(link.target_id)) {
      const place = places.get(link.source_id.toLowerCase());
      if (place) {
        byPage.get(link.target_id)!.push({
          id: link.id,
          direction: "in",
          other_id: link.source_id,
          other_notebook_id: place.notebook_id,
          other_notebook_title: place.notebook_title,
          other_index: place.index,
          other_count: place.count,
        });
      }
    }
  }
  for (const list of byPage.values()) {
    list.sort((a, b) => {
      if (a.direction !== b.direction) return a.direction === "out" ? -1 : 1;
      return Number(a.other_index) - Number(b.other_index);
    });
  }
  return {
    notebook_id: rawNotebookId,
    pages: pages.map((p) => ({ ...p, links: byPage.get(p.id) ?? [] })),
    ink_url: `/web/notebooks/${rawNotebookId}/ink`,
  };
}

export async function placeOfPage(db: SqlClient, ink: R2BlobStore, scope: Scope, pageId: string) {
  if (!UUID.test(pageId)) throw new WebNotFound("page not found");
  const id = pageId.toLowerCase();
  const place = (await placesOf(db, ink, scope, [id])).get(id);
  if (!place) throw new WebNotFound("page not found");
  return { page_id: id, ...place };
}

export async function notebookInk(
  db: SqlClient,
  ink: R2BlobStore,
  scope: Scope,
  rawNotebookId: string,
  method: string,
  ifNoneMatch: string | null,
): Promise<Response> {
  const id = notebookId(rawNotebookId);
  if (id !== null) {
    const live = await db.query(
      `SELECT n.id FROM notebooks n WHERE n.id = $2 AND n.deleted_at IS NULL AND ${owned("notebooks", "n")}`,
      [scope.userId, id],
    );
    if (live.rows.length === 0) throw new WebNotFound("notebook not found");
  }
  const log = await readyLog(db, scope, id);
  if (!log?.ink_hash) throw new WebNotFound("ink log not found");
  const etag = `"${log.ink_hash}"`;
  const headers = new Headers({
    "content-type": "application/octet-stream",
    "cache-control": "private, max-age=60",
    etag,
  });
  if (ifNoneMatch === etag) return new Response(null, { status: 304, headers });
  if (method === "HEAD") {
    const bytes = await ink.size(log.ink_hash);
    if (bytes === null) throw new WebNotFound("ink log blob missing");
    headers.set("content-length", String(bytes));
    return new Response(null, { status: 200, headers });
  }
  const opened = await ink.open(log.ink_hash);
  if (!opened) throw new WebNotFound("ink log blob missing");
  headers.set("content-length", String(opened.size));
  return new Response(opened.body, { status: 200, headers });
}

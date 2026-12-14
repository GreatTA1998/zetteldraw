import { openNotebook, paperPages, readyNotebook } from "@/lib/engine";
import { api, fetcher, readInk, type Notebook, type Page, type PageLink } from "@/lib/api";

export interface LogPages {
  notebook_id: string;
  rev: number;
  ink_hash: string;
  ink_bytes: number;
  links: { id: string; source_id: string; target_id: string }[];
  pages: Page[];
}

let holdReady = false;
let earlyInk: { id: string; body: Promise<ArrayBuffer> } | null = null;
let openHash = "";
const heldRev = new Map<string, number>();

/** Remember the rev this tab already applied, so an older list cannot reopen that log. */
export function noteLogRev(id: string, rev: number): void {
  if (rev > (heldRev.get(id) ?? -1)) heldRev.set(id, rev);
}

/** Start the selected log download before the page list returns. */
export function prefetchInk(notebookId: string): void {
  if (earlyInk?.id === notebookId) return;
  earlyInk = {
    id: notebookId,
    body: fetch(`/web/notebooks/${notebookId}/ink`, { credentials: "same-origin" }).then(async (res) => {
      if (!res.ok) throw new Error("Ink fetch failed");
      return res.arrayBuffer();
    }),
  };
  void earlyInk.body.catch(() => {});
}

async function readNotebookInk(notebookId: string, url: string, bytes: number, hash: string): Promise<Uint8Array> {
  if (earlyInk?.id === notebookId) {
    const got = await earlyInk.body.catch(() => null);
    if (got && got.byteLength === bytes) {
      const digest = await crypto.subtle.digest("SHA-256", got);
      const hex = Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
      if (hex === hash) return new Uint8Array(got);
    }
  }
  return readInk(url, bytes, hash);
}

/** While a tear is held, keep the Ready paper instead of replacing it from the cloud log. */
export function holdLibrary(hold: boolean): void {
  holdReady = hold;
}

function linksFor(pageId: string, links: LogPages["links"], pages: Page[]): PageLink[] {
  const byId = new Map(pages.map((page, index) => [page.id, { page, index }]));
  const out: PageLink[] = [];
  for (const link of links) {
    const other = link.source_id === pageId ? link.target_id : link.target_id === pageId ? link.source_id : null;
    if (!other) continue;
    const place = byId.get(other);
    out.push({
      id: link.id,
      direction: link.source_id === pageId ? "out" : "in",
      other_id: other,
      other_notebook_id: place?.page.notebook_id ?? "",
      other_notebook_title: "",
      other_index: place ? place.index + 1 : 0,
      other_count: pages.length,
    });
  }
  return out;
}

function pagesOf(notebookId: string, log: LogPages, pageIds: string[]): Page[] {
  return pageIds.map((id, index) => ({
    id,
    notebook_id: notebookId === "scratchpad" ? null : notebookId,
    position: String(index).padStart(10, "0"),
    ink_hash: log.ink_hash,
    ink_bytes: log.ink_bytes,
    created_at: 0,
    updated_at: 0,
    rev: log.rev,
    links: [],
  }));
}

async function openLog(notebookId: string, log: LogPages, known?: Notebook): Promise<PageInkWait> {
  const early = known?.id === notebookId && known.ink_url && known.ink_hash
    ? readNotebookInk(notebookId, known.ink_url, known.ink_bytes ?? 0, known.ink_hash)
    : null;
  const bytes = early && known?.ink_hash === log.ink_hash
    ? await early
    : await readNotebookInk(notebookId, `/web/notebooks/${notebookId}/ink?v=${log.rev}`, log.ink_bytes, log.ink_hash);
  return openNotebook(notebookId, bytes, log.ink_hash);
}

type PageInkWait = Awaited<ReturnType<typeof openNotebook>>;

/** Keep a notebook Ready for a move. This does not change the notebook the engine has open. */
export async function readyLog(notebookId: string): Promise<LogPages> {
  const log = await fetcher<LogPages>(`/api/zd/notebooks/${notebookId}/pages`);
  if ((log.rev ?? 0) < (heldRev.get(notebookId) ?? -1)) return { ...log, pages: [] };
  const bytes = await readNotebookInk(notebookId, `/web/notebooks/${notebookId}/ink?v=${log.rev}`, log.ink_bytes, log.ink_hash);
  await readyNotebook(notebookId, bytes, log.ink_hash);
  noteLogRev(notebookId, log.rev);
  return { ...log, pages: [] };
}

/** Open this notebook in the engine. The grid reads the pages that open returns. */
export async function loadPages(notebookId: string, withLinks: boolean, view = true, known?: Notebook): Promise<LogPages> {
  const early = known?.id === notebookId && known.ink_url && known.ink_hash
    ? readNotebookInk(notebookId, known.ink_url, known.ink_bytes ?? 0, known.ink_hash).then((bytes) => openNotebook(notebookId, bytes, known.ink_hash as string))
    : null;
  if (early) void early.catch(() => {});
  const log = await fetcher<LogPages>(`/api/zd/notebooks/${notebookId}/pages`);
  let ink: PageInkWait | null = null;
  if (early && known?.ink_hash === log.ink_hash) ink = await early.catch(() => null);
  if (ink?.notebookId === notebookId) openHash = log.ink_hash;
  const current = ink ?? await paperPages().catch(() => null);
  const behind = (log.rev ?? 0) < (heldRev.get(notebookId) ?? -1);
  const same = current?.notebookId === notebookId && (holdReady || behind || openHash === log.ink_hash);
  ink = same ? current : await openLog(notebookId, log, known);
  if (!ink || ink.notebookId !== notebookId) throw new Error("Could not open that notebook.");
  openHash = log.ink_hash;
  noteLogRev(notebookId, log.rev);
  if (view && typeof document !== "undefined") {
    document.documentElement.dataset.paperDigest = ink.digest;
    document.documentElement.dataset.paperPages = String(ink.pageIds.length);
  }
  const pages = pagesOf(notebookId, log, ink.pageIds);
  if (withLinks) {
    for (const page of pages) page.links = linksFor(page.id, log.links ?? [], pages);
  }
  return { ...log, notebook_id: notebookId, pages };
}

/** Ready the other notebooks. Only the selected notebook is opened. */
export async function loadLibrary(ids: string[], selectedId: string): Promise<void> {
  const { notebooks } = await fetcher<{ notebooks: Notebook[] }>(api.notebooksKey);
  const byId = new Map(notebooks.map((notebook) => [notebook.id, notebook]));
  for (const id of ids) {
    if (id === selectedId) continue;
    const notebook = byId.get(id);
    if (!notebook?.ink_hash || !notebook.ink_url) continue;
    if ((notebook.rev ?? 0) < (heldRev.get(id) ?? -1)) continue;
    const bytes = await readNotebookInk(id, notebook.ink_url, notebook.ink_bytes ?? 0, notebook.ink_hash);
    await readyNotebook(id, bytes, notebook.ink_hash);
    noteLogRev(id, notebook.rev ?? 0);
  }
}

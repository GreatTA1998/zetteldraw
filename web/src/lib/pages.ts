import { heldPaper, notebookHash, openNotebook, readyNotebook, touchPaper, type PageInk } from "@/lib/engine";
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
let turn: Promise<unknown> = Promise.resolve();
const heldRev = new Map<string, number>();
let shownLinks: { id: string; links: LogPages["links"] } = { id: "", links: [] };

export function noteLogRev(id: string, rev: number): void {
  if (rev > (heldRev.get(id) ?? -1)) heldRev.set(id, rev);
}

export function logRev(id: string): number {
  return heldRev.get(id) ?? 0;
}

export function holdLibrary(hold: boolean): void {
  holdReady = hold;
}

function queued<T>(run: () => Promise<T>): Promise<T> {
  const job = turn.then(run, run);
  turn = job.then(() => undefined, () => undefined);
  return job;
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

export function enginePages(ink: PageInk): Page[] {
  const id = ink.notebookId || "";
  const pages: Page[] = ink.pageIds.map((pageId, index) => ({
    id: pageId,
    notebook_id: id === "scratchpad" ? null : id,
    position: String(index).padStart(10, "0"),
    ink_hash: notebookHash(),
    ink_bytes: 0,
    created_at: 0,
    updated_at: 0,
    rev: heldRev.get(id) ?? 0,
    links: [],
  }));
  if (shownLinks.id === id) for (const page of pages) page.links = linksFor(page.id, shownLinks.links, pages);
  return pages;
}

export function loadPages(notebookId: string, withLinks: boolean, view = true, known?: Notebook): Promise<LogPages> {
  return queued(async () => {
    const log = await fetcher<LogPages>(`/api/zd/notebooks/${notebookId}/pages`);
    const current = heldPaper();
    const behind = (log.rev ?? 0) < (heldRev.get(notebookId) ?? -1);
    const keep = current?.notebookId === notebookId && (holdReady || behind || notebookHash() === log.ink_hash);
    const url = known?.id === notebookId && known.ink_url && known.ink_hash === log.ink_hash
      ? known.ink_url
      : `/web/notebooks/${notebookId}/ink?v=${log.rev}`;
    const ink = keep && current
      ? current
      : await openNotebook(notebookId, await readInk(url, known?.ink_hash === log.ink_hash ? (known.ink_bytes || log.ink_bytes) : log.ink_bytes, log.ink_hash), log.ink_hash);
    if (ink.notebookId !== notebookId) throw new Error("Could not open that notebook.");
    const rev = Math.max(log.rev ?? 0, heldRev.get(notebookId) ?? 0);
    noteLogRev(notebookId, rev);
    if (withLinks) shownLinks = { id: notebookId, links: log.links ?? [] };
    if (view || withLinks) touchPaper();
    const ink_hash = rev > (log.rev ?? 0) && notebookHash() ? notebookHash() : log.ink_hash;
    return { ...log, rev, ink_hash, notebook_id: notebookId, pages: enginePages(ink) };
  });
}

export async function readyLog(notebookId: string): Promise<LogPages> {
  const log = await fetcher<LogPages>(`/api/zd/notebooks/${notebookId}/pages`);
  if ((log.rev ?? 0) >= (heldRev.get(notebookId) ?? -1) && heldPaper()?.notebookId !== notebookId) {
    await readyNotebook(notebookId, log.ink_hash, () => readInk(`/web/notebooks/${notebookId}/ink?v=${log.rev}`, log.ink_bytes, log.ink_hash));
    noteLogRev(notebookId, log.rev);
  }
  return { ...log, notebook_id: notebookId, pages: [] };
}

export async function loadLibrary(ids: string[], selectedId: string): Promise<void> {
  const { notebooks } = await fetcher<{ notebooks: Notebook[] }>(api.notebooksKey);
  const byId = new Map(notebooks.map((notebook) => [notebook.id, notebook]));
  for (const id of ids) {
    if (id === selectedId) continue;
    const notebook = byId.get(id);
    if (!notebook?.ink_hash || !notebook.ink_url || (notebook.rev ?? 0) < (heldRev.get(id) ?? -1)) continue;
    await readyNotebook(id, notebook.ink_hash, () => readInk(notebook.ink_url!, notebook.ink_bytes ?? 0, notebook.ink_hash!));
    noteLogRev(id, notebook.rev ?? 0);
  }
}

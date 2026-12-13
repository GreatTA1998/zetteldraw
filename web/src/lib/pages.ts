import { notebookReady, openNotebook, paperPages } from "@/lib/engine";
import { fetcher, notebookInkUrl, readInk, type Page, type PageLink } from "@/lib/api";

export interface LogPages {
  notebook_id: string;
  rev: number;
  ink_hash: string;
  ink_bytes: number;
  links: { id: string; source_id: string; target_id: string }[];
  pages: Page[];
}

let holdReady = false;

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

/** Page order is the resident paper. A notebook is not shown until its log is Ready. */
export async function loadPages(notebookId: string, withLinks: boolean, view = true): Promise<LogPages> {
  const log = await fetcher<LogPages>(`/api/zd/notebooks/${notebookId}/pages`);
  const ready = notebookReady(notebookId, "") && (holdReady || notebookReady(notebookId, log.ink_hash));
  const ink = ready
    ? await paperPages(notebookId)
    : await openNotebook(
        notebookId,
        await readInk(notebookInkUrl(notebookId, log.rev), log.ink_bytes, log.ink_hash),
        log.ink_hash,
      );
  if (view && typeof document !== "undefined") {
    document.documentElement.dataset.paperDigest = ink.digest;
    document.documentElement.dataset.paperPages = String(ink.pageIds.length);
  }
  const pages: Page[] = ink.pageIds.map((id, index) => ({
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
  if (withLinks) {
    for (const page of pages) page.links = linksFor(page.id, log.links ?? [], pages);
  }
  return { ...log, pages };
}

/** Open every listed notebook. The selected notebook is Ready first. */
export async function loadLibrary(ids: string[], selectedId: string): Promise<void> {
  const order = [selectedId, ...ids.filter((id) => id !== selectedId)];
  for (const id of order) await loadPages(id, false, id === selectedId);
}

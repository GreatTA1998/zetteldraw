import { expectInk, loadPaper, paperGeneration } from "@/components/page-ink-canvas";
import { fetcher, notebookInkUrl, type Page, type PageLink } from "@/lib/api";

export interface LogPages {
  notebook_id: string;
  rev: number;
  ink_hash: string;
  ink_bytes: number;
  links: { id: string; source_id: string; target_id: string }[];
  pages: Page[];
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

/** Page order is the engine slice order. The server returns the log, not the pages. */
export async function loadPages(notebookId: string, withLinks: boolean, view = true): Promise<LogPages> {
  const gen = paperGeneration();
  const log = await fetcher<LogPages>(`/api/zd/notebooks/${notebookId}/pages`);
  const inkUrl = notebookInkUrl(notebookId, log.rev);
  expectInk(inkUrl, log.ink_bytes, log.ink_hash);
  const ink = await loadPaper(inkUrl, gen, view);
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

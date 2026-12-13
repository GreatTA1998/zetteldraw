import type { Page } from "./api";

export type WriteOp =
  | { kind: "delete"; page: Page; notebookId: string }
  | { kind: "undo"; pageId: string }
  | { kind: "move"; pageId: string; to: string }
  | { kind: "reorder"; notebookId: string; pageId: string; pages: Page[] };

export interface View {
  pages: Record<string, Page[]>;
  undo: { notebookId: string; pages: Page[] } | null;
}

export function notebookOf(view: View, pageId: string): string | null {
  for (const [id, pages] of Object.entries(view.pages)) {
    if (pages.some((page) => page.id === pageId)) return id;
  }
  return null;
}

export function applyOp(view: View, op: WriteOp): View {
  if (op.kind === "delete") {
    const pages = view.pages[op.notebookId] ?? [];
    return {
      pages: { ...view.pages, [op.notebookId]: pages.filter((page) => page.id !== op.page.id) },
      undo: { notebookId: op.notebookId, pages },
    };
  }
  if (op.kind === "undo") {
    if (!view.undo) return view;
    return { pages: { ...view.pages, [view.undo.notebookId]: view.undo.pages }, undo: null };
  }
  if (op.kind === "move") {
    const from = notebookOf(view, op.pageId);
    if (!from || from === op.to) return view;
    const page = view.pages[from].find((item) => item.id === op.pageId)!;
    const dest = view.pages[op.to];
    return {
      pages: {
        ...view.pages,
        [from]: view.pages[from].filter((item) => item.id !== op.pageId),
        ...(dest ? { [op.to]: [...dest, page] } : {}),
      },
      undo: null,
    };
  }
  return { pages: { ...view.pages, [op.notebookId]: op.pages }, undo: null };
}

export function replay(base: View, ops: WriteOp[]): View {
  return ops.reduce(applyOp, base);
}

function notebooks(op: WriteOp, view: View): string[] {
  if (op.kind === "delete" || op.kind === "reorder") return [op.notebookId];
  if (op.kind === "undo") {
    const id = view.undo?.notebookId ?? notebookOf(view, op.pageId);
    return id ? [id] : [];
  }
  const from = notebookOf(view, op.pageId);
  return from ? [from, op.to] : [op.to];
}

/** Drop the failed op and every later op on the same notebook. Those edits never reached the server. */
export function rollback(ops: WriteOp[], failed: number, base: View): WriteOp[] {
  const hit = new Set(notebooks(ops[failed], replay(base, ops.slice(0, failed))));
  return ops.filter((op, i) => i < failed || !notebooks(op, base).some((id) => hit.has(id)));
}

export function busy(status: number): boolean {
  return status === 409 || status === 503;
}

export function movedPagesToast(count: number, title: string): string {
  return `Moved ${count} page${count === 1 ? "" : "s"} to ${title}`;
}

/** A page list fetched before the latest write must not replace the post-write view. */
export function pagesFetchIsCurrent(startedAt: number, writeGen: number): boolean {
  return startedAt === writeGen;
}

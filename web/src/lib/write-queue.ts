import type { Page } from "./api";

export type WriteOp =
  | { id: number; kind: "delete"; page: Page; notebookId: string }
  | { id: number; kind: "undo"; pageId: string }
  | { id: number; kind: "move"; pageId: string; to: string }
  | { id: number; kind: "reorder"; notebookId: string; pageId: string; afterId: string | null; pages: Page[] };

export interface View {
  pages: Record<string, Page[]>;
  undo: { page: Page; notebookId: string; pages: Page[] } | null;
}

export function notebookOf(view: View, pageId: string): string | null {
  for (const [notebookId, pages] of Object.entries(view.pages)) {
    if (pages.some((page) => page.id === pageId)) return notebookId;
  }
  return null;
}

export function applyOp(view: View, op: WriteOp): View | string {
  if (op.kind === "delete") {
    const pages = view.pages[op.notebookId];
    if (!pages?.some((page) => page.id === op.page.id)) return "That page was moved.";
    return {
      pages: { ...view.pages, [op.notebookId]: pages.filter((page) => page.id !== op.page.id) },
      undo: { page: op.page, notebookId: op.notebookId, pages },
    };
  }
  if (op.kind === "undo") {
    if (!view.undo || view.undo.page.id !== op.pageId) return "That delete can no longer be undone.";
    return {
      pages: { ...view.pages, [view.undo.notebookId]: view.undo.pages },
      undo: null,
    };
  }
  if (op.kind === "move") {
    const from = notebookOf(view, op.pageId);
    if (!from) return "That page was moved.";
    if (from === op.to) return "That page is already in this notebook.";
    const page = view.pages[from].find((item) => item.id === op.pageId)!;
    const dest = view.pages[op.to];
    return {
      pages: {
        ...view.pages,
        [from]: view.pages[from].filter((item) => item.id !== op.pageId),
        ...(dest ? { [op.to]: dest.some((item) => item.id === page.id) ? dest : [...dest, page] } : {}),
      },
      undo: null,
    };
  }
  const pages = view.pages[op.notebookId];
  if (!pages?.some((page) => page.id === op.pageId)) return "That page was moved.";
  return { pages: { ...view.pages, [op.notebookId]: op.pages }, undo: null };
}

export function replay(base: View, ops: WriteOp[]): View {
  let view = base;
  for (const op of ops) {
    const next = applyOp(view, op);
    if (typeof next !== "string") view = next;
  }
  return view;
}

function touched(op: WriteOp, view: View): { pages: Set<string>; notebooks: Set<string> } {
  if (op.kind === "delete") return { pages: new Set([op.page.id]), notebooks: new Set([op.notebookId]) };
  if (op.kind === "undo") {
    const notebook = view.undo?.notebookId;
    return { pages: new Set([op.pageId]), notebooks: new Set(notebook ? [notebook] : []) };
  }
  if (op.kind === "move") {
    const from = notebookOf(view, op.pageId);
    return { pages: new Set([op.pageId]), notebooks: new Set(from ? [from, op.to] : [op.to]) };
  }
  return { pages: new Set(op.pages.map((page) => page.id)), notebooks: new Set([op.notebookId]) };
}

/** Failed op, plus every later queued op that shares its page or notebook. */
export function rollbackIds(ops: WriteOp[], failed: number, base: View): Set<number> {
  const drop = new Set<number>([failed]);
  let view = base;
  for (const op of ops) {
    if (op.id === failed) break;
    const next = applyOp(view, op);
    if (typeof next !== "string") view = next;
  }
  const failedOp = ops.find((op) => op.id === failed);
  if (!failedOp) return drop;
  let reach = touched(failedOp, view);
  let grew = true;
  while (grew) {
    grew = false;
    let cursor = view;
    for (const op of ops) {
      if (op.id === failed) continue;
      if (drop.has(op.id)) continue;
      const hit = touched(op, cursor);
      const depends =
        [...hit.pages].some((id) => reach.pages.has(id)) || [...hit.notebooks].some((id) => reach.notebooks.has(id));
      if (depends && ops.indexOf(op) > ops.findIndex((item) => item.id === failed)) {
        drop.add(op.id);
        for (const id of hit.pages) reach.pages.add(id);
        for (const id of hit.notebooks) reach.notebooks.add(id);
        grew = true;
      }
      if (!drop.has(op.id)) {
        const next = applyOp(cursor, op);
        if (typeof next !== "string") cursor = next;
      }
    }
  }
  return drop;
}

export function settleDelete(status: number, deleted: boolean | undefined): "ok" | "fail" {
  if (status === 404 || deleted === false || deleted === true) return "ok";
  return "fail";
}

export function settleUndo(status: number, restored: boolean | undefined): "ok" | "fail" {
  if (status === 200 && (restored === true || restored === false)) return "ok";
  return "fail";
}

/** A retry is done only when the page is already in the destination. */
export function settleMove(status: number, alreadyThere: boolean): "ok" | "fail" {
  if (status === 200) return "ok";
  if (status === 404 && alreadyThere) return "ok";
  return "fail";
}

import type { Page } from "./api";

export type WriteOp =
  | { kind: "delete"; page: Page; notebookId: string }
  | { kind: "move"; pageId: string; from: string; to: string }
  | { kind: "reorder"; notebookId: string; pageId: string; beforeId: string | null };

export function busy(status: number): boolean {
  return status === 409 || status === 503;
}

export function movedPagesToast(count: number, title: string): string {
  return `Moved ${count} page${count === 1 ? "" : "s"} to ${title}`;
}

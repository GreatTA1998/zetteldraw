export const SCRATCHPAD = "scratchpad";

export interface Notebook {
  id: string;
  kind: "scratchpad" | "notebook";
  title: string;
  parent_id?: string | null;
  archived?: boolean;
  /** Log bytes in browser storage. */
  ink_bytes?: number;
}

export interface PageLink {
  id: string;
  direction: "out" | "in";
  other_id: string;
  other_notebook_id: string;
  other_notebook_title: string;
  other_index: number;
  other_count: number;
}

export interface Page {
  id: string;
  links: PageLink[];
}

/** The open notebook's pages as Boox's paper holds them. */
export interface PageInk {
  notebookId: string;
  pageIds: string[];
  heights: number[];
  /** NotebookPaper origin of each page. */
  origins: number[];
  links: Record<string, PageLink[]>;
  pageWidth: number;
  sliceHeight: number;
  xy: Float32Array;
  widths: Float32Array;
  counts: Int32Array;
  /** First stroke of each page; one extra entry closes the last page. */
  strokeAt: Int32Array;
}

export interface EngineStatus {
  /** Binds the cloud lease to this browser. */
  deviceId: string;
  /** Changes saved in this browser that the server has not confirmed. */
  outbox: number;
  lastSyncedAt: number;
  restoring: boolean;
  resident: string[];
  syncing: boolean;
  syncError: string | null;
  online: boolean;
}

export interface Request {
  id: number;
  op: string;
  args: unknown[];
}

export interface Reply {
  id: number;
  result?: Record<string, unknown>;
  error?: string;
  paint?: Pick<PageInk, "xy" | "widths" | "counts" | "strokeAt">;
}

/** Stroke range for one page. */
export function pageSlice(ink: PageInk, pageId: string): { height: number; origin: number; from: number; to: number; pointAt: number } | null {
  const index = ink.pageIds.indexOf(pageId);
  if (index < 0) return null;
  const from = ink.strokeAt[index] ?? 0;
  const to = ink.strokeAt[index + 1] ?? from;
  let pointAt = 0;
  for (let s = 0; s < from; s++) pointAt += ink.counts[s] ?? 0;
  return { height: ink.heights[index] || ink.sliceHeight, origin: ink.origins[index] ?? 0, from, to, pointAt };
}

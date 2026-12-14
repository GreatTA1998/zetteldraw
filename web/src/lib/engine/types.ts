/** Runtime-agnostic paper engine. The live runtime is TeaVM. */
export type EngineRuntime = "teavm";

export interface PageInk {
  digest: string;
  xy: Float32Array;
  widths: Float32Array;
  counts: Int32Array;
  heights: Int32Array;
  strokeAt: Int32Array;
  pageIds: string[];
  pageWidth: number;
  sliceHeight: number;
  replayMs: number;
}

export interface PaperEngine {
  readonly runtime: EngineRuntime;
  open(bytes: Uint8Array): Promise<PageInk>;
  close(): void;
}

export interface PushRequest {
  lease: "cloud" | "device";
  baseRev: number;
  currentRev: number;
}

export function acceptPush(request: PushRequest): { ok: true } | { ok: false; reason: string } {
  if (request.lease !== "cloud") {
    return { ok: false, reason: "Cloud is not the live writer." };
  }
  if (request.baseRev !== request.currentRev) {
    return { ok: false, reason: "Stale base_rev. Reload before pushing." };
  }
  return { ok: true };
}

/** Stroke range for one slice. The paper order is the page order. */
export function pageSlice(ink: PageInk, pageId: string): { height: number; origin: number; from: number; to: number; pointAt: number } | null {
  const index = ink.pageIds.indexOf(pageId);
  if (index < 0) return null;
  const from = ink.strokeAt[index] ?? 0;
  const to = ink.strokeAt[index + 1] ?? from;
  let pointAt = 0;
  for (let s = 0; s < from; s++) pointAt += ink.counts[s] ?? 0;
  let origin = 0;
  for (let i = 0; i < index; i++) origin += ink.heights[i] || 0;
  return { height: ink.heights[index] || 1680, origin, from, to, pointAt };
}

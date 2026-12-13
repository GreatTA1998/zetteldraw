import { readFileSync } from "node:fs";
import { afterEach, describe, expect, it, vi } from "vitest";
import { encodeCompact, indexOfSliceId, PAGE_WIDTH_PX, strokesForSlice, type ZdlPaper } from "@zetteldraw/zdl";
import { loadPaper } from "../components/page-ink-canvas";
import { notebookInkUrl } from "./api";

const PAGE = "c7e2cd73-308d-4630-9922-d817a38c1eb4";
const DEST = "f9608790-c248-4335-a2f8-b5eccd29fcc0";
const SOURCE = "scratchpad";

function paper(withPage: boolean): Uint8Array {
  const stroke = {
    id: "s-moved",
    points: [
      { x: 20, y: 40, pressure: 0.5, size: 1, tiltX: 0, tiltY: 0, t: 1 },
      { x: 80, y: 48, pressure: 0.7, size: 1, tiltX: 0, tiltY: 0, t: 2 },
    ],
    widths: [5.91, 5.91],
    color: 0xff000000,
    bounds: { left: 16, top: 36, right: 84, bottom: 52 },
    maxWidth: 5.91,
  };
  const body: ZdlPaper = {
    pageWidth: PAGE_WIDTH_PX,
    sliceHeight: 1420,
    slices: withPage ? [{ id: PAGE, height: 1420 }] : [],
    strokes: withPage ? [stroke] : [],
  };
  return encodeCompact(body);
}

describe("moved page ink cache", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("paints moved strokes only after the notebook ink URL follows the new log rev", async () => {
    const logs = new Map<string, Uint8Array>([
      [notebookInkUrl(SOURCE, 10), paper(true)],
      [notebookInkUrl(DEST, 20), paper(false)],
    ]);
    vi.stubGlobal(
      "fetch",
      vi.fn(async (url: string) => new Response(Buffer.from(logs.get(String(url)) ?? paper(false)), { status: 200 })),
    );

    expect(indexOfSliceId(await loadPaper(notebookInkUrl(SOURCE, 10)), PAGE)).toBeGreaterThanOrEqual(0);
    expect(indexOfSliceId(await loadPaper(notebookInkUrl(DEST, 20)), PAGE)).toBe(-1);

    logs.set(notebookInkUrl(SOURCE, 10), paper(false));
    logs.set(notebookInkUrl(DEST, 20), paper(true));
    logs.set(notebookInkUrl(SOURCE, 11), paper(false));
    logs.set(notebookInkUrl(DEST, 21), paper(true));

    expect(indexOfSliceId(await loadPaper(notebookInkUrl(DEST, 20)), PAGE)).toBe(-1);
    expect(indexOfSliceId(await loadPaper(notebookInkUrl(SOURCE, 10)), PAGE)).toBeGreaterThanOrEqual(0);

    const dest = await loadPaper(notebookInkUrl(DEST, 21));
    const destIdx = indexOfSliceId(dest, PAGE);
    expect(destIdx).toBeGreaterThanOrEqual(0);
    expect(strokesForSlice(dest, destIdx).length).toBeGreaterThan(0);
    expect(indexOfSliceId(await loadPaper(notebookInkUrl(SOURCE, 11)), PAGE)).toBe(-1);
  });

  it("keys the companion ink URL on the notebook log rev", () => {
    expect(notebookInkUrl(DEST, 21)).toBe(`/api/zd/notebooks/${DEST}/ink?v=21`);
    const overview = readFileSync(new URL("../components/overview.tsx", import.meta.url), "utf8");
    expect(overview).toContain("notebookInkUrl(selected.id, pages?.[0]?.rev ?? selected.rev)");
  });
});

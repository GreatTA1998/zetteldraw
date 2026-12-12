import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { readSliceIndex, replayZdl } from "../src/zdl.ts";
import { appendPageDelete, encodeCompact, movePageLogs, reorderPageLog } from "./ink-writer.ts";

describe("structure log mutations", () => {
  it("reorders pages and keeps both page ids", () => {
    const bytes = readFileSync(new URL("../testdata/v2-all-ops.zdl", import.meta.url));
    const before = readSliceIndex(bytes).map((s) => s.id);
    expect(before.length).toBeGreaterThan(1);
    const out = reorderPageLog(bytes, before[1], 0);
    expect(readSliceIndex(out).map((s) => s.id)).toEqual([before[1], before[0], ...before.slice(2)]);
    expect(replayZdl(out).slices.map((s) => s.id)).toEqual([before[1], before[0], ...before.slice(2)]);
  });

  it("moves one page onto another paper and back", () => {
    const bytes = readFileSync(new URL("../testdata/v1-two-slices.zdl", import.meta.url));
    const ids = readSliceIndex(bytes).map((s) => s.id);
    const empty = encodeCompact({ pageWidth: 1264, sliceHeight: 800, slices: [], strokes: [] });
    const moved = movePageLogs(bytes, empty, ids[0], null);
    expect(readSliceIndex(moved.dest).map((s) => s.id)).toEqual([ids[0]]);
    expect(readSliceIndex(moved.source).map((s) => s.id)).toEqual([ids[1]]);
    const back = movePageLogs(moved.dest, moved.source, ids[0], ids[1]);
    expect(readSliceIndex(back.dest).map((s) => s.id)).toEqual([ids[0], ids[1]]);
  });

  it("deletes one page by appending a tear", () => {
    const bytes = readFileSync(new URL("../testdata/v1-two-slices.zdl", import.meta.url));
    const before = readSliceIndex(bytes).map((s) => s.id);
    const out = appendPageDelete(bytes, before[0]);
    expect(out.byteLength).toBeGreaterThan(bytes.byteLength);
    expect(readSliceIndex(out).map((s) => s.id)).toEqual(before.slice(1));
    expect(replayZdl(out).slices.map((s) => s.id)).toEqual(before.slice(1));
  });
});

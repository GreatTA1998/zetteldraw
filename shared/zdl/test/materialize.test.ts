import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { appendPageDelete, encodeCompact, insertSlice, materializePages, paperSlice, readSliceIndex, replayZdl } from "../src/zdl.ts";

describe("materializePages", () => {
  it("reorders and drops pages without dropping a live id", () => {
    const bytes = readFileSync(new URL("../testdata/v2-all-ops.zdl", import.meta.url));
    const paper = replayZdl(bytes);
    expect(paper.slices.length).toBeGreaterThan(1);
    const live = [paper.slices[1].id, paper.slices[0].id];
    const next = materializePages(paper, live);
    const out = encodeCompact(next);
    const ids = readSliceIndex(out).map((s) => s.id);
    expect(ids).toEqual(live);
    const again = replayZdl(out);
    expect(again.slices.map((s) => s.id)).toEqual(live);
  });

  it("moves one page onto another paper and back", () => {
    const bytes = readFileSync(new URL("../testdata/v1-two-slices.zdl", import.meta.url));
    const source = replayZdl(bytes);
    const id = source.slices[0].id;
    const piece = paperSlice(source, id);
    const dest = insertSlice({ pageWidth: source.pageWidth, sliceHeight: source.sliceHeight, slices: [], strokes: [] }, piece, null);
    const left = materializePages(source, [source.slices[1].id]);
    expect(readSliceIndex(encodeCompact(dest)).map((s) => s.id)).toEqual([id]);
    expect(readSliceIndex(encodeCompact(left)).map((s) => s.id)).toEqual([source.slices[1].id]);
    const back = insertSlice(left, paperSlice(dest, id), source.slices[1].id);
    expect(back.slices.map((s) => s.id)).toEqual([id, source.slices[1].id]);
  });

  it("refuses an unknown page id", () => {
    const bytes = readFileSync(new URL("../testdata/v1-two-slices.zdl", import.meta.url));
    const paper = replayZdl(bytes);
    expect(() => materializePages(paper, ["missing-page"])).toThrow(/not a unique live page/);
  });

  it("deletes one page by appending a tear", () => {
    const bytes = readFileSync(new URL("../testdata/v1-two-slices.zdl", import.meta.url));
    const before = readSliceIndex(bytes).map((s) => s.id);
    const out = appendPageDelete(bytes, before[0]);
    expect(readSliceIndex(out).map((s) => s.id)).toEqual(before.slice(1));
    expect(replayZdl(out).slices.map((s) => s.id)).toEqual(before.slice(1));
  });
});

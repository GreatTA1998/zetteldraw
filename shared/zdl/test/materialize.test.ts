import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { encodeCompact, materializePages, readSliceIndex, replayZdl } from "../src/zdl.ts";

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

  it("refuses an unknown page id", () => {
    const bytes = readFileSync(new URL("../testdata/v1-two-slices.zdl", import.meta.url));
    const paper = replayZdl(bytes);
    expect(() => materializePages(paper, ["missing-page"])).toThrow(/not a unique live page/);
  });
});

import { describe, expect, it } from "vitest";
import { pageSlice, type PageInk } from "./types";

const ink: PageInk = {
  digest: "",
  xy: new Float32Array(),
  widths: new Float32Array(),
  counts: new Int32Array(),
  heights: new Int32Array([1407, 1407, 1680]),
  origins: new Float32Array([0, 1407, 2814]),
  strokeAt: new Int32Array([0, 0, 0, 0]),
  pageIds: ["a", "b", "c"],
  pageWidth: 1264,
  sliceHeight: 1407,
  replayMs: 0,
};

describe("page slice origin", () => {
  it("places each page at the sum of the heights before it", () => {
    expect(pageSlice(ink, "a")?.origin).toBe(0);
    expect(pageSlice(ink, "b")?.origin).toBe(1407);
    expect(pageSlice(ink, "c")?.origin).toBe(2814);
  });
});

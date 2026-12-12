import { describe, expect, it } from "vitest";
import { readSliceIndex, replayZdl } from "../src/zdl.ts";
import { assertFixture, loadManifest } from "./log-bytes.ts";

const manifest = loadManifest();

describe("shared log readers", () => {
  it("fixture logs replay and index without a TypeScript writer", () => {
    for (const name of ["bytes-source.zdl", "bytes-dest.zdl", "bytes-delete.zdl", "bytes-undo.zdl", "bytes-split.zdl", "bytes-reorder.zdl", "bytes-move-source.zdl", "bytes-move-dest.zdl"]) {
      const bytes = assertFixture(name, manifest);
      const paper = replayZdl(bytes);
      expect(readSliceIndex(bytes).map((slice) => slice.id)).toEqual(paper.slices.map((slice) => slice.id));
    }
  });
});

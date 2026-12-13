import { describe, expect, it } from "vitest";
import { appendPageDelete, encodeCompact, movePageLogs, reorderPageLog, replayZdl } from "../src/zdl.ts";
import { alignMinted, assertFixture, loadLog, loadManifest, sha256 } from "./log-bytes.ts";

const manifest = loadManifest();

function same(actual: Uint8Array, name: string, inputs: Uint8Array[]) {
  const expected = assertFixture(name, manifest);
  const aligned = alignMinted(actual, expected, inputs);
  expect(sha256(aligned)).toBe(manifest.files[name].sha256);
  expect(Buffer.from(aligned)).toEqual(Buffer.from(expected));
}

describe("shared log byte goldens", () => {
  it("delete, undo, split, reorder, and move match the fixture bytes", () => {
    const source = assertFixture("bytes-source.zdl", manifest);
    const dest = assertFixture("bytes-dest.zdl", manifest);
    const deleted = appendPageDelete(source, manifest.deletePage);
    same(deleted, "bytes-delete.zdl", [source]);
    expect(Buffer.from(source)).toEqual(Buffer.from(assertFixture("bytes-undo.zdl", manifest)));
    const torn = alignMinted(deleted, assertFixture("bytes-delete.zdl", manifest), [source]);
    same(encodeCompact(replayZdl(torn)), "bytes-split.zdl", [source, torn]);
    same(reorderPageLog(source, manifest.reorderPage, manifest.reorderFinalIndex), "bytes-reorder.zdl", [source]);
    const moved = movePageLogs(source, dest, manifest.movePage, manifest.moveBefore);
    same(moved.source, "bytes-move-source.zdl", [source]);
    same(moved.dest, "bytes-move-dest.zdl", [source, dest]);
  });

  it.each(Object.entries(manifest.replay))("replays %s to its pages, strokes, and compact bytes", (name, want) => {
    const paper = replayZdl(loadLog(name));
    expect(paper.slices.map((s) => s.id)).toEqual(want.pages);
    expect(paper.strokes).toHaveLength(want.strokes);
    expect(sha256(encodeCompact(paper))).toBe(want.compactSha256);
  });
});

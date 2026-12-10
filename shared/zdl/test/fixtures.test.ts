import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import {
  LEGACY_PAGE_WIDTH,
  PAGE_WIDTH_PX,
  SUPPORTED_VERSIONS,
  WRITER_VERSION,
  ZdlFormatError,
  readSliceIndex,
  replayZdl,
} from "../src/index.js";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const testdata = join(root, "testdata");
const versions = JSON.parse(readFileSync(join(root, "versions.json"), "utf8")) as {
  writerVersion: number;
  supportedVersions: number[];
  legacyPageWidth: number;
};

function load(name: string): Uint8Array {
  return new Uint8Array(readFileSync(join(testdata, name)));
}

describe("versions.json is the named contract", () => {
  it("matches exported SUPPORTED_VERSIONS / WRITER_VERSION", () => {
    expect([...SUPPORTED_VERSIONS]).toEqual(versions.supportedVersions);
    expect(WRITER_VERSION).toBe(versions.writerVersion);
    expect(LEGACY_PAGE_WIDTH).toBe(versions.legacyPageWidth);
    expect(PAGE_WIDTH_PX).toBe(versions.legacyPageWidth);
    expect(Math.max(...SUPPORTED_VERSIONS)).toBeGreaterThanOrEqual(WRITER_VERSION);
  });
});

describe("golden fixtures", () => {
  it("reads v1 empty + two-slices", () => {
    const empty = replayZdl(load("v1-empty.zdl"));
    expect(empty.pageWidth).toBe(1264);
    expect(empty.sliceHeight).toBe(1521);
    expect(empty.slices).toEqual([]);

    const two = readSliceIndex(load("v1-two-slices.zdl"));
    expect(two).toEqual([
      { id: "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", height: 1407 },
      { id: "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", height: 1295 },
    ]);
  });

  it("reads v2 empty + pageWidth + two-slices", () => {
    const empty = replayZdl(load("v2-empty.zdl"));
    expect(empty.pageWidth).toBe(1860);
    expect(empty.sliceHeight).toBe(2200);
    expect(empty.slices).toEqual([]);

    const two = readSliceIndex(load("v2-two-slices.zdl"));
    expect(two).toEqual([
      { id: "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", height: 2200 },
      { id: "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", height: 2200 },
    ]);
  });

  it("applies all record types on v2-all-ops", () => {
    const paper = replayZdl(load("v2-all-ops.zdl"));
    // APPEND then DELETE stroke; EXTEND b; TEAR delete first; EXTEND c → [b,c] wait:
    // header [a], APPEND stroke, EXTEND b → [a,b], TRANSLATE, DELETE stroke,
    // TEAR delete index 0 → [b], EXTEND c → [b,c]
    expect(readSliceIndex(load("v2-all-ops.zdl"))).toEqual([
      { id: "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", height: 1407 },
      { id: "cccccccc-cccc-cccc-cccc-cccccccccccc", height: 1407 },
    ]);
    expect(paper.strokes).toEqual([]);
    expect(paper.pageWidth).toBe(1264);
  });

  it("rejects unsupported version loudly", () => {
    expect(() => replayZdl(load("v3-unsupported.zdl"))).toThrow(ZdlFormatError);
    expect(() => replayZdl(load("v3-unsupported.zdl"))).toThrow(/unsupported notebook log 3/);
    expect(() => readSliceIndex(load("v3-unsupported.zdl"))).toThrow(/unsupported notebook log 3/);
  });
});

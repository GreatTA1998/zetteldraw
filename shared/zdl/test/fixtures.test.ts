import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { describe, expect, it } from "vitest";
import {
  PAGE_WIDTH_PX,
  SUPPORTED_VERSIONS,
  WRITER_VERSION,
  ZdlFormatError,
  readSliceIndex,
  replayZdl,
} from "../src/zdl.js";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const versions = JSON.parse(readFileSync(join(root, "versions.json"), "utf8"));
const load = (name: string) => new Uint8Array(readFileSync(join(root, "testdata", name)));

describe("ZDL contract", () => {
  it("versions.json matches codec exports", () => {
    expect([...SUPPORTED_VERSIONS]).toEqual(versions.supportedVersions);
    expect(WRITER_VERSION).toBe(versions.writerVersion);
    expect(PAGE_WIDTH_PX).toBe(versions.legacyPageWidth);
    expect(Math.max(...SUPPORTED_VERSIONS)).toBeGreaterThanOrEqual(WRITER_VERSION);
  });

  it("accepts v1 + v2 golden fixtures; rejects unknown version loudly", () => {
    expect(readSliceIndex(load("v1-two-slices.zdl"))).toHaveLength(2);
    expect(replayZdl(load("v2-all-ops.zdl")).pageWidth).toBe(1264);
    expect(readSliceIndex(load("v2-all-ops.zdl"))).toEqual([
      { id: "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb", height: 1407 },
      { id: "cccccccc-cccc-cccc-cccc-cccccccccccc", height: 1407 },
    ]);
    expect(() => replayZdl(load("v3-unsupported.zdl"))).toThrow(ZdlFormatError);
    expect(() => replayZdl(load("v3-unsupported.zdl"))).toThrow(/unsupported notebook log 3/);
  });
});

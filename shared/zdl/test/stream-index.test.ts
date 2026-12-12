import { describe, expect, it } from "vitest";
import { readSliceIndex, readSliceIndexStream, replayZdl, ZdlFormatError } from "../src/zdl.ts";
import { encodeCompact } from "./ink-writer.ts";
import { assertFixture, loadManifest } from "./log-bytes.ts";

const manifest = loadManifest();

function chunks(bytes: Uint8Array, size: number): ReadableStream<Uint8Array> {
  let offset = 0;
  return new ReadableStream({
    pull(controller) {
      if (offset >= bytes.byteLength) {
        controller.close();
        return;
      }
      const next = Math.min(offset + size, bytes.byteLength);
      controller.enqueue(bytes.subarray(offset, next));
      offset = next;
    },
  });
}

async function streamIds(bytes: Uint8Array, size: number): Promise<string[]> {
  return (await readSliceIndexStream(chunks(bytes, size))).map((slice) => slice.id);
}

describe("streaming slice index", () => {
  it("matches readSliceIndex for fixtures and random chunk splits", async () => {
    const names = Object.keys(manifest.files).filter((name) => name.endsWith(".zdl"));
    for (const name of names) {
      const bytes = assertFixture(name, manifest);
      let expected: string[] | null = null;
      try {
        expected = readSliceIndex(bytes).map((slice) => slice.id);
      } catch (err) {
        expect(err).toBeInstanceOf(ZdlFormatError);
      }
      for (const size of [1, 2, 7, 64, 4096, bytes.byteLength || 1]) {
        if (expected) expect(await streamIds(bytes, size)).toEqual(expected);
        else await expect(streamIds(bytes, size)).rejects.toBeInstanceOf(ZdlFormatError);
      }
    }
    const paper = replayZdl(assertFixture("bytes-source.zdl", manifest));
    const bytes = encodeCompact(paper);
    const expected = readSliceIndex(bytes).map((slice) => slice.id);
    for (let size = 1; size <= 33; size++) expect(await streamIds(bytes, size)).toEqual(expected);
  });
});

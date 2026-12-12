#!/usr/bin/env node
/**
 * Stream-index a large log and fail if the reader retains the blob.
 * The TypeScript ink writer is gone; this checks the remaining reader.
 *
 *   node scripts/check-structure-heap.mjs
 */
import { spawnSync } from "node:child_process";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { pathToFileURL } from "node:url";
import { encodeCompact } from "../shared/zdl/test/ink-writer.ts";
import { readSliceIndexStream } from "../shared/zdl/dist/zdl.js";

const dir = mkdtempSync(join(tmpdir(), "structure-heap-"));
const logPath = join(dir, "scratch.zdl");

if (process.argv[2] !== "index") {
  const pages = 87;
  const height = 1420;
  const strokes = [];
  for (let i = 0; i < 19889; i++) {
    const page = i % pages;
    const y = page * height + 40 + (i % 20);
    const points = [];
    const widths = [];
    for (let p = 0; p < 56; p++) {
      points.push({ x: 20 + p, y: y + (p % 3), pressure: 0.4, size: 2, tiltX: 0, tiltY: 0, t: p });
      widths.push(2);
    }
    strokes.push({
      id: `s${i}`,
      points,
      widths,
      color: 0xff000000,
      bounds: { left: 20, top: y, right: 80, bottom: y + 3 },
      maxWidth: 2,
    });
  }
  const bytes = encodeCompact({
    pageWidth: 1264,
    sliceHeight: height,
    slices: Array.from({ length: pages }, (_, i) => ({ id: `00000000-0000-4000-8000-${String(i).padStart(12, "0")}`, height })),
    strokes,
  });
  writeFileSync(logPath, bytes);
  const child = spawnSync(process.execPath, ["--experimental-strip-types", "--max-old-space-size=256", process.argv[1], "index", logPath], {
    stdio: "inherit",
  });
  process.exit(child.status ?? 1);
}

const bytes = new Uint8Array(readFileSync(process.argv[3]));
const started = Date.now();
let offset = 0;
const body = new ReadableStream({
  pull(controller) {
    if (offset >= bytes.byteLength) {
      controller.close();
      return;
    }
    const next = Math.min(offset + 64 * 1024, bytes.byteLength);
    controller.enqueue(bytes.subarray(offset, next));
    offset = next;
  },
});
const slices = await readSliceIndexStream(body);
const mem = process.memoryUsage();
const ms = Date.now() - started;
if (mem.heapUsed > 64 * 1024 * 1024) {
  throw new Error(`stream index retained heap=${mem.heapUsed}`);
}
if (ms > 15000) throw new Error(`stream index took ${ms}ms`);
console.log(JSON.stringify({ name: "stream-index", ms, heapMB: Math.round(mem.heapUsed / 1048576), rssMB: Math.round(mem.rss / 1048576), pages: slices.length, bytes: bytes.byteLength }));
void pathToFileURL;

import { spawnSync } from "node:child_process";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { encodeCompact } from "../shared/zdl/dist/zdl.js";

const dir = mkdtempSync(join(tmpdir(), "structure-heap-"));
const logPath = join(dir, "scratch.zdl");

if (process.argv[2] !== "mutate") {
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
  const child = spawnSync(process.execPath, ["--max-old-space-size=256", process.argv[1], "mutate", logPath], {
    stdio: "inherit",
  });
  process.exit(child.status ?? 1);
}

const { appendPageDelete, encodeCompact: compact, movePageLogs, readSliceIndex, reorderPageLog } = await import("../shared/zdl/dist/zdl.js");
const bytes = new Uint8Array(readFileSync(process.argv[3]));
const ids = readSliceIndex(bytes).map((s) => s.id);
const limit = 256 * 1024 * 1024;

function check(name, started, pages) {
  const mem = process.memoryUsage();
  const ms = Date.now() - started;
  if (mem.heapUsed > limit || mem.rss > limit) {
    throw new Error(`${name} exceeded 256MB heap=${mem.heapUsed} rss=${mem.rss}`);
  }
  if (ms > 15000) throw new Error(`${name} took ${ms}ms`);
  console.log(JSON.stringify({ name, ms, heapMB: Math.round(mem.heapUsed / 1048576), rssMB: Math.round(mem.rss / 1048576), pages }));
}

let t = Date.now();
const deleted = appendPageDelete(bytes, ids.at(-1));
check("delete", t, readSliceIndex(deleted).length);

t = Date.now();
const reordered = reorderPageLog(bytes, ids.at(-1), 0);
check("reorder", t, readSliceIndex(reordered).length);

t = Date.now();
const empty = compact({
  pageWidth: 1264,
  sliceHeight: 1420,
  slices: [],
  strokes: [],
});
const moved = movePageLogs(bytes, empty, ids[0], null);
check("move", t, readSliceIndex(moved.source).length + readSliceIndex(moved.dest).length);

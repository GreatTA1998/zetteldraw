import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
  readSliceIndex,
  replayZdl,
  strokesForSlice,
  type PaperStroke,
  type ZdlPaper,
} from "../src/zdl.ts";
import { appendPageDelete, encodeCompact, movePageLogs, reorderPageLog } from "./ink-writer.ts";

interface PageVector {
  name: string;
  source: string[];
  dest?: string[];
  strokes: Record<string, string>;
  op: "reorder" | "move" | "delete";
  page: string;
  before?: string | null;
  expect?: string[];
  expectSource?: string[];
  expectDest?: string[];
}

const vectors = JSON.parse(readFileSync(new URL("../testdata/structure-vectors.json", import.meta.url), "utf8")) as {
  pages: PageVector[];
};

function stroke(id: string, y: number, y2 = y): PaperStroke {
  return {
    id,
    points: [
      { x: 10, y, pressure: 0.5, size: 2, tiltX: 0, tiltY: 0, t: 1 },
      { x: 12, y: y2, pressure: 0.5, size: 2, tiltX: 0, tiltY: 0, t: 2 },
    ],
    widths: [2, 2],
    color: 0xff000000,
    bounds: { left: 10, top: Math.min(y, y2), right: 12, bottom: Math.max(y, y2) },
    maxWidth: 2,
  };
}

function paperOf(ids: string[], strokes: Record<string, string>): ZdlPaper {
  const height = 800;
  return {
    pageWidth: 1264,
    sliceHeight: height,
    slices: ids.map((id) => ({ id, height })),
    strokes: ids.map((id, i) => stroke(strokes[id], i * height + 40)),
  };
}

function owners(paper: ZdlPaper): Record<string, string> {
  const out: Record<string, string> = {};
  paper.slices.forEach((slice, i) => {
    for (const s of strokesForSlice(paper, i)) out[s.id] = slice.id;
  });
  return out;
}

describe("structure golden pages", () => {
  for (const vector of vectors.pages) {
    it(vector.name, () => {
      const sourceBytes = encodeCompact(paperOf(vector.source, vector.strokes));
      if (vector.op === "reorder") {
        const without = vector.source.filter((id) => id !== vector.page);
        const at = vector.before == null ? 0 : without.indexOf(vector.before);
        const next = without.slice();
        next.splice(at < 0 ? next.length : at, 0, vector.page);
        const order = vector.before === vector.page ? vector.source : next;
        const out = reorderPageLog(sourceBytes, vector.page, order.indexOf(vector.page));
        expect(readSliceIndex(out).map((s) => s.id)).toEqual(vector.expect);
        expect(owners(replayZdl(out))).toEqual(
          Object.fromEntries(vector.expect!.map((id) => [vector.strokes[id], id])),
        );
      } else if (vector.op === "delete") {
        const out = appendPageDelete(sourceBytes, vector.page);
        const again = replayZdl(out);
        expect(again.slices.map((s) => s.id)).toEqual(vector.expect);
        expect(owners(again)).toEqual(
          Object.fromEntries((vector.expect ?? []).map((id) => [vector.strokes[id], id])),
        );
      } else {
        const destBytes = encodeCompact(paperOf(vector.dest ?? [], vector.strokes));
        const moved = movePageLogs(sourceBytes, destBytes, vector.page, vector.before ?? null);
        expect(readSliceIndex(moved.source).map((s) => s.id)).toEqual(vector.expectSource);
        expect(readSliceIndex(moved.dest).map((s) => s.id)).toEqual(vector.expectDest);
        expect(owners(replayZdl(moved.dest))[vector.strokes[vector.page]]).toBe(vector.page);
        expect(replayZdl(moved.source).slices.map((s) => s.id)).toEqual(vector.expectSource);
      }
    });
  }

  it("delete tear keeps a stroke that crosses the removed page", () => {
    const paper = paperOf(["p1", "p2"], { p1: "a", p2: "b" });
    paper.strokes.push(stroke("cross", 790, 820));
    const out = appendPageDelete(encodeCompact(paper), "p2");
    const again = replayZdl(out);
    expect(again.slices.map((s) => s.id)).toEqual(["p1"]);
    expect(again.strokes.some((s) => s.points.some((p) => p.y < 800))).toBe(true);
    expect(again.strokes.every((s) => s.points.every((p) => p.y <= 800))).toBe(true);
  });
});

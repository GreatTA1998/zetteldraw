import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
  encodeCompact,
  insertSlice,
  materializePages,
  paperSlice,
  readSliceIndex,
  replayZdl,
  strokesForSlice,
  type PaperStroke,
  type ZdlPaper,
} from "../src/zdl.ts";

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

function stroke(id: string, y: number): PaperStroke {
  return {
    id,
    points: [{ x: 10, y, pressure: 0.5, size: 2, tiltX: 0, tiltY: 0, t: 1 }],
    widths: [2],
    color: 0xff000000,
    bounds: { left: 10, top: y, right: 10, bottom: y },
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
      const source = paperOf(vector.source, vector.strokes);
      if (vector.op === "reorder") {
        const without = vector.source.filter((id) => id !== vector.page);
        const at = vector.before == null ? 0 : without.indexOf(vector.before);
        const next = without.slice();
        next.splice(at, 0, vector.page);
        const order = vector.before === vector.page ? vector.source : next;
        const paper = order.join() === vector.source.join() ? source : materializePages(source, order);
        const ids = readSliceIndex(encodeCompact(paper)).map((s) => s.id);
        expect(ids).toEqual(vector.expect);
        expect(owners(replayZdl(encodeCompact(paper)))).toEqual(
          Object.fromEntries(vector.expect!.map((id) => [vector.strokes[id], id])),
        );
      } else if (vector.op === "delete") {
        const live = vector.source.filter((id) => id !== vector.page);
        const paper =
          live.length === 0
            ? { pageWidth: source.pageWidth, sliceHeight: source.sliceHeight, slices: [], strokes: [] }
            : materializePages(source, live);
        const again = replayZdl(encodeCompact(paper));
        expect(again.slices.map((s) => s.id)).toEqual(vector.expect);
        expect(owners(again)).toEqual(
          Object.fromEntries((vector.expect ?? []).map((id) => [vector.strokes[id], id])),
        );
      } else {
        const dest = paperOf(vector.dest ?? [], vector.strokes);
        const piece = paperSlice(source, vector.page);
        const nextDest = insertSlice(dest, piece, vector.before ?? null);
        const leftIds = vector.source.filter((id) => id !== vector.page);
        const nextSource =
          leftIds.length === 0
            ? { pageWidth: source.pageWidth, sliceHeight: source.sliceHeight, slices: [], strokes: [] }
            : materializePages(source, leftIds);
        expect(readSliceIndex(encodeCompact(nextSource)).map((s) => s.id)).toEqual(vector.expectSource);
        expect(readSliceIndex(encodeCompact(nextDest)).map((s) => s.id)).toEqual(vector.expectDest);
        expect(owners(replayZdl(encodeCompact(nextDest)))[vector.strokes[vector.page]]).toBe(vector.page);
      }
    });
  }
});

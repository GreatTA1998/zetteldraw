import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { isOrderKey, lastOrderKey, orderNeighbor, positionBetween } from "../src/order.js";

interface Vectors {
  keys: Array<{ key: string | null; order: boolean }>;
  between: Array<{ name: string; a: string | null; b: string | null; key?: string; error?: string }>;
  append: Array<{ a: string | null; b: null; key: string }>;
  prepend: Array<{ a: null; b: string; key: string }>;
  last: Array<{ name: string; positions: Array<string | null>; key: string | null }>;
  neighbor: Array<{ name: string; positions: Array<string | null>; from: number; dir: -1 | 1; key: string | null }>;
}

const vectors = JSON.parse(
  readFileSync(new URL("../../zdl/testdata/order-vectors.json", import.meta.url), "utf8"),
) as Vectors;

describe("order vectors", () => {
  it("classifies stored keys, including the stress rows", () => {
    expect(vectors.keys.some((row) => row.key === "zzzz-stress-a" && row.order === false)).toBe(true);
    expect(vectors.keys.some((row) => row.key === "zzzz-stress-b" && row.order === false)).toBe(true);
    for (const row of vectors.keys) expect(isOrderKey(row.key)).toBe(row.order);
  });

  it("matches between, append, and prepend cases", () => {
    for (const row of vectors.between) {
      if (row.error) {
        expect(() => positionBetween(row.a, row.b), row.name).toThrow(row.error);
      } else {
        expect(positionBetween(row.a, row.b), row.name).toBe(row.key);
        if (row.key && row.a) expect(row.a < row.key).toBe(true);
        if (row.key && row.b) expect(row.key < row.b).toBe(true);
      }
    }
    let last: string | null = null;
    for (const row of vectors.append) {
      expect(positionBetween(row.a, row.b)).toBe(row.key);
      if (last) expect(last < row.key).toBe(true);
      last = row.key;
    }
    let first = "a0";
    for (const row of vectors.prepend) {
      expect(positionBetween(row.a, row.b)).toBe(row.key);
      expect(row.key < first).toBe(true);
      first = row.key;
    }
  });

  it("skips invalid stored keys when choosing the last key or a neighbor", () => {
    for (const row of vectors.last) expect(lastOrderKey(row.positions), row.name).toBe(row.key);
    for (const row of vectors.neighbor) {
      expect(orderNeighbor(row.positions, row.from, row.dir as -1 | 1), row.name).toBe(row.key);
    }
  });
});

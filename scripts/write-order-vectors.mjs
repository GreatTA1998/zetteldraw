#!/usr/bin/env node
/**
 * Write shared/zdl/testdata/order-vectors.json from shared/sync/src/order.ts.
 * The TS suite and the Android Positions test both read that file.
 */
import { writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "..");
const order = await import(pathToFileURL(join(root, "shared/sync/dist/order.js")).href);
const { isOrderKey, lastOrderKey, orderNeighbor, positionBetween } = order;

const keyCases = [
  null,
  "",
  "a00",
  "b0",
  "zzzz-stress-a",
  "zzzz-stress-b",
  "a0-",
  " a0",
  "A" + "0".repeat(26),
  "a0 ",
  "!!",
  "a0",
  "a1",
  "Zz",
  "b00",
  "a0V",
  "a0l",
];

function betweenCase(name, a, b) {
  try {
    return { name, a, b, key: positionBetween(a, b) };
  } catch (err) {
    return { name, a, b, error: err instanceof Error ? err.message : "invalid order key" };
  }
}

const between = [
  betweenCase("empty list", null, null),
  betweenCase("append a0", "a0", null),
  betweenCase("prepend a0", null, "a0"),
  betweenCase("between a0 a1", "a0", "a1"),
  betweenCase("between a1 a2", "a1", "a2"),
  betweenCase("between a0V a1", "a0V", "a1"),
  betweenCase("between Zz a0", "Zz", "a0"),
  betweenCase("between Zz a1", "Zz", "a1"),
  betweenCase("prepend Y00", null, "Y00"),
  betweenCase("append bzz", "bzz", null),
  betweenCase("between a0 a0V", "a0", "a0V"),
  betweenCase("between a0 a0G", "a0", "a0G"),
  betweenCase("between b125 b129", "b125", "b129"),
  betweenCase("between a0 a1V", "a0", "a1V"),
  betweenCase("between Zz a01", "Zz", "a01"),
  betweenCase("prepend a0V", null, "a0V"),
  betweenCase("prepend b999", null, "b999"),
  betweenCase("append az", "az", null),
  betweenCase("between Zx Zx1", "Zx", "Zx1"),
  betweenCase("reject reversed", "a1", "a0"),
  betweenCase("reject equal", "a0", "a0"),
  betweenCase("reject trailing zero", "a00", null),
  betweenCase("reject empty", "", null),
  betweenCase("reject stress b", "zzzz-stress-b", null),
  betweenCase("reject stress a as right", null, "zzzz-stress-a"),
];

let append = [];
let last = null;
for (let i = 0; i < 40; i++) {
  const key = positionBetween(last, null);
  append.push({ a: last, b: null, key });
  last = key;
}

let prepend = [];
let first = "a0";
for (let i = 0; i < 40; i++) {
  const key = positionBetween(null, first);
  prepend.push({ a: null, b: first, key });
  first = key;
}

const mixed = ["zzzz-stress-a", "a0", null, "zzzz-stress-b", "a2", "a1"];
const junk = ["zzzz-stress-b", null, "zzzz-stress-a"];

const vectors = {
  keys: keyCases.map((key) => ({ key, order: isOrderKey(key) })),
  between,
  append,
  prepend,
  last: [
    { name: "skip stress and null", positions: mixed, key: lastOrderKey(mixed) },
    { name: "only junk", positions: junk, key: lastOrderKey(junk) },
    { name: "empty", positions: [], key: lastOrderKey([]) },
  ],
  neighbor: [
    { name: "right of stress", positions: mixed, from: 0, dir: 1, key: orderNeighbor(mixed, 0, 1) },
    { name: "left of a1 skips nothing", positions: mixed, from: 4, dir: -1, key: orderNeighbor(mixed, 4, -1) },
    { name: "left from last", positions: mixed, from: 5, dir: -1, key: orderNeighbor(mixed, 5, -1) },
    { name: "no valid neighbor", positions: junk, from: 0, dir: 1, key: orderNeighbor(junk, 0, 1) },
  ],
};

const out = join(root, "shared/zdl/testdata/order-vectors.json");
writeFileSync(out, JSON.stringify(vectors, null, 2) + "\n");
console.log(`wrote ${out}`);

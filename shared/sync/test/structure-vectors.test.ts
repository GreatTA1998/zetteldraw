import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { placeNotebook, shownParent } from "../src/index.js";
import { FakePostgres, makeZdlBlob, MemoryR2Store } from "./harness.js";
import { claimWriter, handOff, prepareSeal, push, SCHEMA_VERSION } from "../src/index.js";

interface TreeVector {
  name: string;
  notebooks: Array<{ name: string; parent: string | null; position: string }>;
  shown?: Record<string, string | null>;
  place: { notebook: string; parent: string | null; before: string | null };
  noop?: boolean;
  refused?: boolean;
  expectOrder?: Record<string, string[]>;
  expectParent?: Record<string, string | null>;
  expectPosition?: Record<string, string>;
  expectStoredParent?: Record<string, string | null>;
}

const vectors = JSON.parse(
  readFileSync(new URL("../../zdl/testdata/structure-vectors.json", import.meta.url), "utf8"),
) as { trees: TreeVector[] };

const USER = { kind: "user", userId: "user-golden" } as const;
const DEV = "device-golden";

function idOf(name: string): string {
  const hex = Buffer.from(name).toString("hex").padEnd(12, "0").slice(0, 12);
  return `aaaaaaaa-aaaa-4aaa-8aaa-${hex}`;
}

async function cloudDb(vector: TreeVector) {
  const db = new FakePostgres();
  const r2 = new MemoryR2Store();
  const blob = await makeZdlBlob(["bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"], 3, 2);
  await r2.put(blob.hash, blob.bytes);
  await claimWriter(db, USER.userId, DEV, "golden", { now: 1_000 });
  const ids = new Map(vector.notebooks.map((n) => [n.name, idOf(n.name)]));
  const resolve = (name: string | null) => (name == null ? null : (ids.get(name) ?? name));
  await push(
    db,
    r2,
    {
      schema_version: SCHEMA_VERSION,
      device_id: DEV,
      notebooks: vector.notebooks.map((n, i) => ({
        id: ids.get(n.name)!,
        title: n.name,
        position: n.position,
        parent_id: resolve(n.parent),
        archived: false,
        created_at: 1000 + i,
        updated_at: 1000 + i,
        deleted_at: null,
        base_rev: 0,
      })),
      logs: vector.notebooks.map((n, i) => ({
        id: idOf(`log-${n.name}`),
        notebook_id: ids.get(n.name)!,
        ink_hash: blob.hash,
        ink_bytes: blob.bytes.byteLength,
        slice_height: 800,
        conflict_of: null,
        created_at: 1000 + i,
        updated_at: 1000 + i,
        deleted_at: null,
        base_rev: 0,
      })),
      links: [],
      blobs: {},
    },
    USER,
    1_000,
  );
  await prepareSeal(
    db,
    r2,
    USER,
    DEV,
    "golden",
    vector.notebooks.map((n) => ({ id: idOf(`log-${n.name}`), ink_hash: blob.hash })),
    1_100,
  );
  await handOff(db, USER.userId, true, { target: "cloud", now: 1_200 });
  return { db, ids, resolve };
}

describe("structure golden trees", () => {
  for (const vector of vectors.trees) {
    it(vector.name, async () => {
      const { db, ids, resolve } = await cloudDb(vector);
      const rows = new Map(
        [...db.state.notebooks.values()].map((n) => [n.id, { id: n.id, parent_id: n.parent_id ?? null }]),
      );
      if (vector.shown) {
        for (const [name, parent] of Object.entries(vector.shown)) {
          expect(shownParent(rows, ids.get(name)!)).toBe(resolve(parent));
        }
      }
      const before = [...db.state.notebooks.values()].map((n) => `${n.id}:${n.parent_id}:${n.position}`).sort().join("|");
      const run = placeNotebook(
        db,
        USER,
        ids.get(vector.place.notebook)!,
        resolve(vector.place.parent),
        vector.place.before ? ids.get(vector.place.before)! : null,
        1_300,
      );
      if (vector.refused) {
        await expect(run).rejects.toThrow();
        const after = [...db.state.notebooks.values()].map((n) => `${n.id}:${n.parent_id}:${n.position}`).sort().join("|");
        expect(after).toBe(before);
        return;
      }
      await run;
      if (vector.noop) {
        const after = [...db.state.notebooks.values()].map((n) => `${n.id}:${n.parent_id}:${n.position}`).sort().join("|");
        expect(after).toBe(before);
      }
      for (const [name, parent] of Object.entries(vector.expectParent ?? {})) {
        expect(db.state.notebooks.get(ids.get(name)!)!.parent_id ?? null).toBe(resolve(parent));
      }
      for (const [name, parent] of Object.entries(vector.expectStoredParent ?? {})) {
        expect(db.state.notebooks.get(ids.get(name)!)!.parent_id ?? null).toBe(resolve(parent));
      }
      for (const [name, position] of Object.entries(vector.expectPosition ?? {})) {
        expect(db.state.notebooks.get(ids.get(name)!)!.position).toBe(position);
      }
      const shown = new Map(
        [...db.state.notebooks.values()].map((n) => [n.id, { id: n.id, parent_id: n.parent_id ?? null }]),
      );
      for (const [parentName, order] of Object.entries(vector.expectOrder ?? {})) {
        const parent = parentName === "top" ? null : ids.get(parentName)!;
        const kids = [...db.state.notebooks.values()]
          .filter((n) => shownParent(shown, n.id) === parent)
          .sort((a, b) => (a.position < b.position ? -1 : a.position > b.position ? 1 : a.id < b.id ? -1 : 1))
          .map((n) => n.id);
        expect(kids).toEqual(order.map((name) => ids.get(name)!));
      }
    });
  }
});

import { readSliceIndex } from "@zetteldraw/zdl";
import { describe, expect, it } from "vitest";
import {
  claimWriter,
  deletePage,
  handOff,
  movePage,
  placeNotebook,
  prepareSeal,
  push,
  reorderPage,
  SCHEMA_VERSION,
  STRUCTURE_LOG_BUDGET,
  undoDelete,
} from "../src/index.js";
import { FakePostgres, makeZdlBlob, MemoryR2Store } from "./harness.js";

const USER = { kind: "user", userId: "user-budget" } as const;
const DEV = "device-budget";
const NB_A = "aaaa1111-1111-4111-8111-111111111111";
const NB_B = "bbbb2222-2222-4222-8222-222222222222";
const LOG_1 = "11111111-1111-4111-8111-111111111111";
const LOG_2 = "22222222-2222-4222-8222-222222222222";
const PAGE_1 = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const PAGE_2 = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
const PAGE_3 = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";

async function cloudLibrary() {
  const db = new FakePostgres();
  const r2 = new MemoryR2Store();
  const a = await makeZdlBlob([PAGE_1, PAGE_2], 21, 2);
  const b = await makeZdlBlob([PAGE_3], 22, 2);
  await r2.put(a.hash, a.bytes);
  await r2.put(b.hash, b.bytes);
  await claimWriter(db, USER.userId, DEV, "Boox", { now: 100 });
  await push(
    db,
    r2,
    {
      schema_version: SCHEMA_VERSION,
      device_id: DEV,
      notebooks: [
        { id: NB_A, title: "A", position: "a0", parent_id: null, archived: false, created_at: 100, updated_at: 100, deleted_at: null, base_rev: 0 },
        { id: NB_B, title: "B", position: "a1", parent_id: null, archived: false, created_at: 100, updated_at: 100, deleted_at: null, base_rev: 0 },
      ],
      logs: [
        { id: LOG_1, notebook_id: NB_A, ink_hash: a.hash, ink_bytes: a.bytes.byteLength, slice_height: 1420, conflict_of: null, created_at: 100, updated_at: 100, deleted_at: null, base_rev: 0 },
        { id: LOG_2, notebook_id: NB_B, ink_hash: b.hash, ink_bytes: b.bytes.byteLength, slice_height: 1420, conflict_of: null, created_at: 100, updated_at: 100, deleted_at: null, base_rev: 0 },
      ],
      links: [],
      blobs: {},
    },
    USER,
    100,
  );
  await prepareSeal(db, r2, USER, DEV, "Boox", [{ id: LOG_1, ink_hash: a.hash }, { id: LOG_2, ink_hash: b.hash }], 120);
  await handOff(db, USER.userId, true, { target: "cloud", now: 130 });
  return { db, r2, otherHash: b.hash };
}

describe("delete budget", () => {
  it("opens only the named notebook log", async () => {
    const { db, r2, otherHash } = await cloudLibrary();
    const seen: string[] = [];
    const get = r2.get.bind(r2);
    r2.get = async (hash: string) => {
      seen.push(hash);
      return get(hash);
    };
    const del = await deletePage(db, r2, USER, PAGE_2, 200, NB_A);
    expect(del.deleted).toBe(true);
    expect(seen).not.toContain(otherHash);
    expect(seen.length).toBe(1);
  });

  it("replans a delete whose read went stale, so both deletes land", async () => {
    const { db, r2 } = await cloudLibrary();
    let release!: () => void;
    const gate = new Promise<void>((resolve) => {
      release = resolve;
    });
    const get = r2.get.bind(r2);
    let gets = 0;
    r2.get = async (hash: string) => {
      gets++;
      await gate;
      return get(hash);
    };
    const first = deletePage(db, r2, USER, PAGE_2, 200, NB_A);
    const second = deletePage(db, r2, USER, PAGE_1, 201, NB_A);
    await new Promise((resolve) => setTimeout(resolve, 10));
    release();
    await expect(first).resolves.toMatchObject({ deleted: true });
    await expect(second).resolves.toMatchObject({ deleted: true });
    expect(gets).toBe(3);
    expect(readSliceIndex(await get(db.state.notebook_logs.get(LOG_1)!.ink_hash!))).toEqual([]);
    expect(db.state.notebook_log_versions).toHaveLength(2);
  });

  it("takes two database round trips per structure op", async () => {
    const { db, r2 } = await cloudLibrary();
    const trips = async (op: () => Promise<unknown>) => {
      const before = db.roundTrips;
      await op();
      return db.roundTrips - before;
    };
    expect(await trips(() => deletePage(db, r2, USER, PAGE_2, 200, NB_A))).toBe(2);
    expect(await trips(() => undoDelete(db, r2, USER, PAGE_2, 210))).toBe(2);
    expect(await trips(() => reorderPage(db, r2, USER, PAGE_2, null, 220, NB_A))).toBe(2);
    expect(await trips(() => reorderPage(db, r2, USER, PAGE_2, null, 225, NB_A))).toBe(2);
    expect(await trips(() => movePage(db, r2, USER, PAGE_2, NB_B, null, 230, NB_A))).toBe(2);
    expect(await trips(() => placeNotebook(db, USER, NB_B, null, NB_A, 240))).toBe(2);
    expect(db.state.structure_ops.map((op) => op.kind)).toEqual(["delete", "undo", "reorder", "move", "place_notebook"]);
  });

  it("refuses a log over the rewrite budget before downloading it", async () => {
    const { db, r2 } = await cloudLibrary();
    db.state.notebook_logs.get(LOG_1)!.ink_bytes = STRUCTURE_LOG_BUDGET + 1;
    r2.resetCounts();
    await expect(deletePage(db, r2, USER, PAGE_2, 200, NB_A)).rejects.toThrow(/too large/);
    expect(r2.counts.get).toBe(0);
  });
});

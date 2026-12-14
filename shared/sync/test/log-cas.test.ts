import { describe, expect, it } from "vitest";
import {
  claimWriter,
  commitLog,
  commitMove,
  handOff,
  LOG_WRITE_BUDGET,
  NotLiveWriter,
  prepareSeal,
  push,
  SCHEMA_VERSION,
  undoDelete,
} from "../src/index.js";
import { FakePostgres, makeZdlBlob, MemoryR2Store } from "./harness.js";

const USER = { kind: "user", userId: "user-cas" } as const;
const DEV = "device-cas";
const LOG = "11111111-1111-4111-8111-111111111111";
const LOG_B = "22222222-2222-4222-8222-222222222222";
const NB = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const PAGE = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";

async function cloudLog() {
  const db = new FakePostgres();
  const r2 = new MemoryR2Store();
  const initial = await makeZdlBlob([PAGE], 1);
  await r2.put(initial.hash, initial.bytes);
  await claimWriter(db, USER.userId, DEV, "Boox", { now: 100 });
  await push(
    db,
    r2,
    {
      schema_version: SCHEMA_VERSION,
      device_id: DEV,
      notebooks: [],
      logs: [{
        id: LOG,
        notebook_id: null,
        ink_hash: initial.hash,
        ink_bytes: initial.bytes.byteLength,
        slice_height: 1420,
        conflict_of: null,
        created_at: 100,
        updated_at: 100,
        deleted_at: null,
        base_rev: 0,
      }],
      links: [],
      blobs: {},
    },
    USER,
    100,
  );
  await prepareSeal(db, r2, USER, DEV, "Boox", [{ id: LOG, ink_hash: initial.hash }], 120);
  await handOff(db, USER.userId, true, { now: 130 });
  return { db, r2, initial };
}

describe("opaque log CAS", () => {
  it("refuses a write when the device still holds the lease", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    await claimWriter(db, USER.userId, DEV, "Boox", { now: 10 });
    const blob = await makeZdlBlob([PAGE], 1);
    await expect(commitLog(db, r2, USER, "scratchpad", {
      baseHash: blob.hash,
      baseRev: 1,
      bytes: blob.bytes,
    })).rejects.toBeInstanceOf(NotLiveWriter);
  });

  it("refuses a stale hash or rev and keeps the stored hash", async () => {
    const { db, r2, initial } = await cloudLog();
    const next = await makeZdlBlob([PAGE], 2);
    const row = db.state.notebook_logs.get(LOG)!;
    await expect(commitLog(db, r2, USER, "scratchpad", {
      baseHash: next.hash,
      baseRev: row.rev,
      bytes: next.bytes,
    })).rejects.toThrow(/Stale base_rev/);
    await expect(commitLog(db, r2, USER, "scratchpad", {
      baseHash: initial.hash,
      baseRev: row.rev - 1,
      bytes: next.bytes,
    })).rejects.toThrow(/Stale base_rev/);
    expect(db.state.notebook_logs.get(LOG)!.ink_hash).toBe(initial.hash);
  });

  it("stores the previous hash and restores it only while the delete hash is still current", async () => {
    const { db, r2, initial } = await cloudLog();
    const torn = await makeZdlBlob([], 3);
    const row = db.state.notebook_logs.get(LOG)!;
    await commitLog(db, r2, USER, "scratchpad", {
      baseHash: row.ink_hash!,
      baseRev: row.rev,
      bytes: torn.bytes,
      undoPage: PAGE,
    });
    expect(db.state.notebook_log_versions.at(-1)?.ink_hash).toBe(initial.hash);
    const later = await makeZdlBlob([PAGE], 4);
    const current = db.state.notebook_logs.get(LOG)!;
    await commitLog(db, r2, USER, "scratchpad", {
      baseHash: current.ink_hash!,
      baseRev: current.rev,
      bytes: later.bytes,
    });
    await expect(undoDelete(db, r2, USER, PAGE)).rejects.toThrow(/page not found/);
    expect(db.state.notebook_logs.get(LOG)!.ink_hash).toBe(later.hash);

    const again = db.state.notebook_logs.get(LOG)!;
    await commitLog(db, r2, USER, "scratchpad", {
      baseHash: again.ink_hash!,
      baseRev: again.rev,
      bytes: torn.bytes,
      undoPage: PAGE,
    });
    const foreign = await makeZdlBlob([], 8);
    const outside = db.state.notebook_logs.get(LOG)!;
    outside.ink_hash = foreign.hash;
    await expect(undoDelete(db, r2, USER, PAGE)).rejects.toThrow(/changed after this delete/);
    expect(db.state.notebook_logs.get(LOG)!.ink_hash).toBe(foreign.hash);
    outside.ink_hash = torn.hash;
    const restored = await undoDelete(db, r2, USER, PAGE);
    expect(restored.restored).toBe(true);
    expect(db.state.notebook_logs.get(LOG)!.ink_hash).toBe(later.hash);
  });

  it("refuses an empty or oversized body", async () => {
    const { db, r2 } = await cloudLog();
    const row = db.state.notebook_logs.get(LOG)!;
    await expect(commitLog(db, r2, USER, "scratchpad", {
      baseHash: row.ink_hash!,
      baseRev: row.rev,
      bytes: new Uint8Array(),
    })).rejects.toThrow(/empty or larger/);
    await expect(commitLog(db, r2, USER, "scratchpad", {
      baseHash: row.ink_hash!,
      baseRev: row.rev,
      bytes: new Uint8Array(LOG_WRITE_BUDGET + 1),
    })).rejects.toThrow(/empty or larger/);
  });

  it("writes the destination before the source and leaves both hashes unchanged when the source rev is stale", async () => {
    const { db, r2, initial } = await cloudLog();
    db.state.notebooks.set(NB, {
      id: NB,
      title: "Dest",
      position: "a0",
      parent_id: null,
      created_at: 1,
      updated_at: 1,
      deleted_at: null,
      archived: false,
      rev: 1,
    });
    db.state.row_owners.set(`notebooks:${NB}`, USER.userId);
    const dest = await makeZdlBlob([], 5);
    await r2.put(dest.hash, dest.bytes);
    db.state.notebook_logs.set(LOG_B, {
      id: LOG_B,
      notebook_id: NB,
      ink_hash: dest.hash,
      ink_bytes: dest.bytes.byteLength,
      slice_height: 1420,
      conflict_of: null,
      created_at: 1,
      updated_at: 1,
      deleted_at: null,
      rev: 4,
    });
    db.state.row_owners.set(`notebook_logs:${LOG_B}`, USER.userId);
    const movedDest = await makeZdlBlob([PAGE], 6);
    const movedSource = await makeZdlBlob([], 7);
    await expect(commitMove(
      db,
      r2,
      USER,
      "scratchpad",
      NB,
      { baseHash: initial.hash, baseRev: 0, bytes: movedSource.bytes },
      { baseHash: dest.hash, baseRev: 4, bytes: movedDest.bytes },
    )).rejects.toThrow(/Stale base_rev/);
    expect(db.state.notebook_logs.get(LOG)!.ink_hash).toBe(initial.hash);
    expect(db.state.notebook_logs.get(LOG_B)!.ink_hash).toBe(dest.hash);

    const source = db.state.notebook_logs.get(LOG)!;
    const moved = await commitMove(
      db,
      r2,
      USER,
      "scratchpad",
      NB,
      { baseHash: source.ink_hash!, baseRev: source.rev, bytes: movedSource.bytes },
      { baseHash: dest.hash, baseRev: 4, bytes: movedDest.bytes },
    );
    expect(moved.dest_rev).toBeGreaterThan(0);
    expect(db.state.notebook_logs.get(LOG_B)!.ink_hash).toBe(movedDest.hash);
    expect(db.state.notebook_logs.get(LOG)!.ink_hash).toBe(movedSource.hash);
  });
});

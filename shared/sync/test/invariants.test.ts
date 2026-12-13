/**
 * Deterministic invariant test suite for @zetteldraw/sync.
 * Verifies every flaw F1-F9 is closed and invariants I-1..I-9 hold directly on the shared core.
 */

import { describe, expect, it } from "vitest";
import { readSliceIndex } from "@zetteldraw/zdl";
import {
  ackLostDevice,
  backupStatus,
  cancelHandOff,
  claimWriter,
  createNotebook,
  deleteNotebook,
  deletePage,
  getWriterStatus,
  listNotebooks,
  listPages,
  renameNotebook,
  setNotebookArchived,
  HANDOFF_MS,
  handBack,
  handOff,
  MissingBlobsError,
  movePage,
  BadRequest,
  NotLiveWriter,
  placeNotebook,
  isOrderKey,
  positionBetween,
  prepareSeal,
  pull,
  push,
  reorderPage,
  SCHEMA_VERSION,
  undoDelete,
} from "../src/index.js";
import { FakePostgres, makeZdlBlob, MemoryR2Store } from "./harness.js";

const USER = { kind: "user", userId: "user-elton" } as const;
const DEV_A = "device-boox-a";
const DEV_B = "device-boox-b";
const LOG_1 = "11111111-1111-4111-8111-111111111111";
const LOG_2 = "22222222-2222-4222-8222-222222222222";
const PAGE_1 = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const PAGE_2 = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
const PAGE_3 = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";

describe("shared/sync invariants I-1..I-9 and flaws F1..F9", () => {
  it("F1 / I-2: non-writer prepareSeal is rejected BEFORE any DB mutation (0 tombstones)", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const blob = await makeZdlBlob([PAGE_1], 1);
    await r2.put(blob.hash, blob.bytes);

    await claimWriter(db, USER.userId, DEV_A, "Boox A", { now: 100 });
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: null,
            ink_hash: blob.hash,
            ink_bytes: blob.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 100,
            updated_at: 100,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      100,
    );

    // Hostile non-writer B tries prepareSeal holding a DIFFERENT log (would tombstone LOG_1 under F1!).
    const fakeBlob = await makeZdlBlob([PAGE_2], 99);
    await r2.put(fakeBlob.hash, fakeBlob.bytes);
    await expect(
      prepareSeal(db, r2, USER, DEV_B, "Boox B", [{ id: LOG_2, ink_hash: fakeBlob.hash }], 200),
    ).rejects.toBeInstanceOf(NotLiveWriter);

    // LOG_1 MUST still be live, untouched, with 0 versions tombstoned!
    const stored = db.state.notebook_logs.get(LOG_1)!;
    expect(stored.deleted_at).toBeNull();
    expect(stored.ink_hash).toBe(blob.hash);
    expect(db.state.notebook_log_versions).toHaveLength(0);
    expect((await getWriterStatus(db, USER.userId)).lease_state).toBe("device_live");
  });

  it("F2 / I-5: live writer shrink (compaction / page deletion) applies cleanly and logs prior hash in notebook_log_versions", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const big = await makeZdlBlob([PAGE_1, PAGE_2, PAGE_3], 1, 8);
    const small = await makeZdlBlob([PAGE_1], 2, 1);
    expect(small.bytes.byteLength).toBeLessThan(big.bytes.byteLength);
    await r2.put(big.hash, big.bytes);
    await r2.put(small.hash, small.bytes);

    await claimWriter(db, USER.userId, DEV_A, "Boox A", { now: 100 });
    const r1 = await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: null,
            ink_hash: big.hash,
            ink_bytes: big.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 100,
            updated_at: 100,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      100,
    );
    expect(r1[0].status).toBe("applied");

    const r2Res = await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: null,
            ink_hash: small.hash,
            ink_bytes: small.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 100,
            updated_at: 200,
            deleted_at: null,
            base_rev: r1[0].rev,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      200,
    );
    expect(r2Res[0].status).toBe("applied");
    expect(db.state.notebook_logs.get(LOG_1)!.ink_hash).toBe(small.hash);
    // Zero conflict_of shelves!
    expect([...db.state.notebook_logs.values()].filter((l) => l.conflict_of != null)).toHaveLength(0);
    // Previous hash preserved in append-only recovery table (I-5)!
    expect(db.state.notebook_log_versions).toHaveLength(1);
    expect(db.state.notebook_log_versions[0]).toMatchObject({
      log_id: LOG_1,
      ink_hash: big.hash,
      replaced_by_hash: small.hash,
      source: "push",
    });
  });

  it("F3 / I-1 / I-4: concurrent push vs handOff serialize under per-user lock; mutating push invalidates device_prepared while idempotent retry does not", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const b1 = await makeZdlBlob([PAGE_1], 1);
    const b2 = await makeZdlBlob([PAGE_1, PAGE_2], 2);
    await r2.put(b1.hash, b1.bytes);
    await r2.put(b2.hash, b2.bytes);

    await claimWriter(db, USER.userId, DEV_A, "Boox A", { now: 100 });
    const first = await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: null,
            ink_hash: b1.hash,
            ink_bytes: b1.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 100,
            updated_at: 100,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      100,
    );
    await prepareSeal(db, r2, USER, DEV_A, "Boox A", [{ id: LOG_1, ink_hash: b1.hash }], 150);
    expect((await getWriterStatus(db, USER.userId)).lease_state).toBe("device_prepared");

    // Idempotent push retry MUST NOT clear device_prepared (I-4)!
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: null,
            ink_hash: b1.hash,
            ink_bytes: b1.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 100,
            updated_at: 100,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      160,
    );
    expect((await getWriterStatus(db, USER.userId)).lease_state).toBe("device_prepared");

    // Concurrent race: mutating push vs handOff — NEVER may both succeed!
    const [pushOutcome, handOffOutcome] = await Promise.allSettled([
      push(
        db,
        r2,
        {
          schema_version: SCHEMA_VERSION,
          device_id: DEV_A,
          notebooks: [],
          logs: [
            {
              id: LOG_1,
              notebook_id: null,
              ink_hash: b2.hash,
              ink_bytes: b2.bytes.byteLength,
              slice_height: 1420,
              conflict_of: null,
              created_at: 100,
              updated_at: 200,
              deleted_at: null,
              base_rev: first[0].rev,
            },
          ],
          links: [],
          blobs: {},
        },
        USER,
        200,
      ),
      handOff(db, USER.userId, true, { now: 200 }),
    ]);

    const bothSucceeded = pushOutcome.status === "fulfilled" && handOffOutcome.status === "fulfilled";
    expect(bothSucceeded).toBe(false);
    if (pushOutcome.status === "fulfilled") {
      // Push won -> invalidated device_prepared -> handOff rejected!
      expect(handOffOutcome.status).toBe("rejected");
      expect((await getWriterStatus(db, USER.userId)).lease_state).toBe("device_live");
      expect(db.state.notebook_logs.get(LOG_1)!.ink_hash).toBe(b2.hash);
    } else {
      // HandOff won -> cloud_live -> push rejected with NotLiveWriter!
      expect(handOffOutcome.status).toBe("fulfilled");
      expect(pushOutcome.reason).toBeInstanceOf(NotLiveWriter);
      expect((await getWriterStatus(db, USER.userId)).lease_state).toBe("cloud_live");
      expect(db.state.notebook_logs.get(LOG_1)!.ink_hash).toBe(b1.hash);
    }
  });

  it("I-6 / I-7: cloud edits block Cancel, undo uses storage.size() (0 GETs), handBack enforces pull-before-claim", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const initial = await makeZdlBlob([PAGE_1, PAGE_2, PAGE_3], 7);
    await r2.put(initial.hash, initial.bytes);

    await claimWriter(db, USER.userId, DEV_A, "Boox A", { now: 100 });
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: null,
            ink_hash: initial.hash,
            ink_bytes: initial.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 100,
            updated_at: 100,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      100,
    );
    await prepareSeal(db, r2, USER, DEV_A, "Boox A", [{ id: LOG_1, ink_hash: initial.hash }], 120);
    await handOff(db, USER.userId, true, { now: 130 });

    // 0 cloud edits -> cancel succeeds and returns to device_live.
    const cancelled = await cancelHandOff(db, USER.userId, true, 135);
    expect(cancelled.lease_state).toBe("device_live");

    // Re-prepare -> handOff -> cloud delete + undo + reorder.
    await prepareSeal(db, r2, USER, DEV_A, "Boox A", [{ id: LOG_1, ink_hash: initial.hash }], 140);
    await handOff(db, USER.userId, true, { now: 150 });

    const del = await deletePage(db, r2, USER, PAGE_2, 160);
    expect(del.deleted).toBe(true);
    expect(readSliceIndex(await r2.get(db.state.notebook_logs.get(LOG_1)!.ink_hash!)).map((s) => s.id)).toEqual([
      PAGE_1,
      PAGE_3,
    ]);

    // Cancel MUST be refused after cloud edit (I-6)!
    await expect(cancelHandOff(db, USER.userId, true, 165)).rejects.toThrow(/edited pages/i);

    // Undo uses storage.size() — ZERO storage.get() calls!
    r2.resetCounts();
    const undone = await undoDelete(db, r2, USER, PAGE_2, 170);
    expect(undone.restored).toBe(true);
    expect(r2.counts.get).toBe(0);
    expect(r2.counts.size).toBe(1);

    // Reorder PAGE_3 to front -> rev advances.
    const reordered = await reorderPage(db, r2, USER, PAGE_3, null, 180);
    expect(reordered.order).toEqual([PAGE_3, PAGE_1, PAGE_2]);
    const latestRev = db.state.notebook_logs.get(LOG_1)!.rev;

    // Hand back stamps handoff_rev = latestRev and 48h handoff_until window.
    const back = await handBack(db, USER.userId, true, 190);
    expect(back.lease_state).toBe("handoff_open");
    expect(back.device_id).toBe("cloud");
    expect(back.handoff_rev).toBe(latestRev);
    expect(back.handoff_until).toBe(190 + HANDOFF_MS);

    // I-7: Device B with stale syncedRev inside the 48h window gets pull_required and server stays handoff_open!
    const needPull = await claimWriter(db, USER.userId, DEV_B, "Boox B", {
      syncedRev: latestRev - 1,
      now: 190 + 1000,
    });
    expect(needPull.status).toBe("pull_required");
    expect(needPull.claimed).toBe(false);
    expect(needPull.handoff_rev).toBe(latestRev);
    expect((await getWriterStatus(db, USER.userId, undefined, 190 + 1000)).lease_state).toBe("handoff_open");

    // Device B pulls to latestRev, then claims -> succeeds!
    const pulled = await pull(db, r2, SCHEMA_VERSION, 0, 40, USER);
    expect(pulled.cursor).toBe(latestRev);
    const claimed = await claimWriter(db, USER.userId, DEV_B, "Boox B", {
      syncedRev: pulled.cursor,
      now: 190 + 2000,
    });
    expect(claimed.status).toBe("claimed");
    expect((await getWriterStatus(db, USER.userId, undefined, 190 + 2000)).lease_state).toBe("device_live");
  });

  it("48h handoff_until fallback + post-seal edit safety + v278 handoff_open device_id='cloud' freeze contract", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const b1 = await makeZdlBlob([PAGE_1, PAGE_2], 1);
    const bPostSeal = await makeZdlBlob([PAGE_1, PAGE_2, PAGE_3], 2);
    await r2.put(b1.hash, b1.bytes);
    await r2.put(bPostSeal.hash, bPostSeal.bytes);

    await claimWriter(db, USER.userId, DEV_A, "GoColor7_2", { now: 1_000 });
    const first = await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: null,
            ink_hash: b1.hash,
            ink_bytes: b1.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 1_000,
            updated_at: 1_000,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      1_000,
    );

    // Seal on Prepare.
    await prepareSeal(db, r2, USER, DEV_A, "GoColor7_2", [{ id: LOG_1, ink_hash: b1.hash }], 1_100);
    expect((await getWriterStatus(db, USER.userId, undefined, 1_100)).transfer_prepared).toBe(true);

    // Post-seal edit MUST invalidate the seal AND preserve the edit (NEVER silently dropped!).
    const postSealPush = await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: null,
            ink_hash: bPostSeal.hash,
            ink_bytes: bPostSeal.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 1_000,
            updated_at: 1_200,
            deleted_at: null,
            base_rev: first[0].rev,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      1_200,
    );
    expect(postSealPush[0].status).toBe("applied");
    const afterPostSeal = await getWriterStatus(db, USER.userId, undefined, 1_200);
    expect(afterPostSeal.lease_state).toBe("device_live");
    expect(afterPostSeal.transfer_prepared).toBe(false);
    expect(db.state.notebook_logs.get(LOG_1)!.ink_hash).toBe(bPostSeal.hash);
    expect(db.state.notebook_log_versions.some((v) => v.ink_hash === b1.hash)).toBe(true);
    // Hand off is refused until re-Prepared so the post-seal edit cannot be left out of the snapshot!
    await expect(handOff(db, USER.userId, true, { target: "device", now: 1_250 })).rejects.toThrow(/locked/i);

    // Re-prepare with the post-seal edit, then open direct device handoff_open (target='device').
    await prepareSeal(db, r2, USER, DEV_A, "GoColor7_2", [{ id: LOG_1, ink_hash: bPostSeal.hash }], 1_300);
    const opened = await handOff(db, USER.userId, true, { target: "device", now: 1_400 });
    expect(opened.lease_state).toBe("handoff_open");
    // v278 regression guard (handoff-freeze-v278.md): even when return_state is device_live,
    // GET /web/writer MUST report device_id="cloud" while handoff_open so older APKs freeze too!
    expect(opened.device_id).toBe("cloud");
    expect(opened.handoff_open).toBe(true);
    expect(opened.handoff_until).toBe(1_400 + HANDOFF_MS);

    // While handoff_open is active, DEV_A cannot push (throws NotLiveWriter).
    await expect(
      push(
        db,
        r2,
        { schema_version: SCHEMA_VERSION, device_id: DEV_A, notebooks: [], logs: [], links: [], blobs: {} },
        USER,
        1_400 + 60_000,
      ),
    ).rejects.toBeInstanceOf(NotLiveWriter);

    // After 48h expiry without any claim: safely returns SAME device DEV_A to device_live with 0 data deleted!
    const expiredAt = 1_400 + HANDOFF_MS;
    const afterExpiry = await getWriterStatus(db, USER.userId, undefined, expiredAt);
    expect(afterExpiry.lease_state).toBe("device_live");
    expect(afterExpiry.device_id).toBe(DEV_A);
    expect(afterExpiry.handoff_open).toBe(false);
    expect(afterExpiry.handoff_until).toBeNull();
    expect(db.state.notebook_logs.get(LOG_1)!.ink_hash).toBe(bPostSeal.hash);

    // DEV_B is rejected after expiry (it did not claim in time), while DEV_A can push again!
    await expect(claimWriter(db, USER.userId, DEV_B, "Boox B", { now: expiredAt + 1 })).rejects.toBeInstanceOf(
      NotLiveWriter,
    );
    const resumed = await push(
      db,
      r2,
      { schema_version: SCHEMA_VERSION, device_id: DEV_A, notebooks: [], logs: [], links: [], blobs: {} },
      USER,
      expiredAt + 2,
    );
    expect(resumed).toEqual([]);

    // Now test 48h expiry from cloud_live (after a cloud edit): MUST return to cloud_live, NEVER device_live!
    await prepareSeal(db, r2, USER, DEV_A, "GoColor7_2", [{ id: LOG_1, ink_hash: bPostSeal.hash }], expiredAt + 10);
    await handOff(db, USER.userId, true, { target: "cloud", now: expiredAt + 20 });
    await deletePage(db, r2, USER, PAGE_3, expiredAt + 30);
    const hashAfterCloudEdit = db.state.notebook_logs.get(LOG_1)!.ink_hash!;
    const hb = await handBack(db, USER.userId, true, expiredAt + 40);
    expect(hb.lease_state).toBe("handoff_open");
    expect(hb.handoff_until).toBe(expiredAt + 40 + HANDOFF_MS);

    const cloudExpiredAt = expiredAt + 40 + HANDOFF_MS;
    const backToCloud = await getWriterStatus(db, USER.userId, undefined, cloudExpiredAt);
    expect(backToCloud.lease_state).toBe("cloud_live");
    expect(backToCloud.device_id).toBe("cloud");
    expect(backToCloud.cloud_edit_count).toBe(1);
    expect(backToCloud.can_cancel_cloud).toBe(false);
    expect(db.state.notebook_logs.get(LOG_1)!.ink_hash).toBe(hashAfterCloudEdit);
    // DEV_A is still blocked so cloud edits cannot be clobbered!
    await expect(
      push(
        db,
        r2,
        { schema_version: SCHEMA_VERSION, device_id: DEV_A, notebooks: [], logs: [], links: [], blobs: {} },
        USER,
        cloudExpiredAt + 1,
      ),
    ).rejects.toBeInstanceOf(NotLiveWriter);
  });

  it("9a53ea3 regression guard: notebook owner can push a log whose row_owners stamp drifted", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const NB_1 = "44444444-4444-4444-8444-444444444444";
    const blob = await makeZdlBlob([PAGE_1], 5);
    await r2.put(blob.hash, blob.bytes);
    await claimWriter(db, USER.userId, DEV_A, "Boox A", { now: 100 });
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [
          {
            id: NB_1,
            title: "Work",
            position: "a0",
            kind: "notebook",
            archived: 0,
            sort_order: 0,
            created_at: 100,
            updated_at: 100,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        logs: [],
        links: [],
        blobs: {},
      },
      USER,
      100,
    );
    // Simulate drifted row_owners entry on LOG_1 pointing to another user while NB_1 belongs to USER.
    db.state.row_owners.set(`notebook_logs:${LOG_1}`, "stale-other-user");
    const res = await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: NB_1,
            ink_hash: blob.hash,
            ink_bytes: blob.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 100,
            updated_at: 200,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      200,
    );
    expect(res[0].status).toBe("applied");
    expect(db.state.row_owners.get(`notebook_logs:${LOG_1}`)).toBe(USER.userId);
  });

  it("O(1) R2 subrequest budget: backupStatus uses 1 listHashes(), getWriterStatus uses 0 R2 calls, pull skips GET on >256 KiB blobs", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    await claimWriter(db, USER.userId, DEV_A, "Boox A", { now: 100 });

    // Seed 60 distinct logs (above Workers Free 50 external subrequest cap if done via HEADs!).
    const logs = [];
    for (let i = 0; i < 60; i++) {
      const id = `00000000-0000-4000-8000-${String(i + 1).padStart(12, "0")}`;
      const pageId = `10000000-0000-4000-8000-${String(i + 1).padStart(12, "0")}`;
      const blob = await makeZdlBlob([pageId], i + 1);
      await r2.put(blob.hash, blob.bytes);
      logs.push({
        id,
        notebook_id: null,
        ink_hash: blob.hash,
        ink_bytes: blob.bytes.byteLength,
        slice_height: 1420,
        conflict_of: null,
        created_at: 100,
        updated_at: 100,
        deleted_at: null,
        base_rev: 0,
      });
    }
    await push(
      db,
      r2,
      { schema_version: SCHEMA_VERSION, device_id: DEV_A, notebooks: [], logs, links: [], blobs: {} },
      USER,
      100,
    );

    r2.resetCounts();
    const status = await backupStatus(db, r2, USER);
    expect(status.ready_for_device_restore).toBe(true);
    expect(status.logs_with_ink).toBe(60);
    expect(r2.counts.list).toBe(1);
    expect(r2.counts.has).toBe(0);
    expect(r2.counts.get).toBe(0);

    r2.resetCounts();
    await getWriterStatus(db, USER.userId);
    expect(r2.counts).toEqual({ has: 0, get: 0, put: 0, size: 0, list: 0 });

    // Large >256 KiB blob on pull uses size() ONLY — 0 get() calls!
    const huge = new Uint8Array(300 * 1024);
    huge[0] = 0x5a;
    const hugeHash = "f".repeat(64);
    await r2.put(hugeHash, huge);
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_2,
            notebook_id: null,
            ink_hash: hugeHash,
            ink_bytes: huge.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 200,
            updated_at: 200,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      200,
    );
    const revBeforeHuge = db.state.notebook_logs.get(LOG_2)!.rev - 1;
    r2.resetCounts();
    const pulledHuge = await pull(db, r2, SCHEMA_VERSION, revBeforeHuge, 40, USER);
    expect(pulledHuge.logs).toHaveLength(1);
    expect(pulledHuge.blobs[hugeHash]).toBeUndefined();
    expect(r2.counts.size).toBe(1);
    expect(r2.counts.get).toBe(0);
  });

  it("MissingBlobsError surfaces exact missing hashes on dirty cloud and leaves DB clean", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const b1 = await makeZdlBlob([PAGE_1], 1);
    await r2.put(b1.hash, b1.bytes);
    await claimWriter(db, USER.userId, DEV_A, "Boox A", { now: 100 });
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: null,
            ink_hash: b1.hash,
            ink_bytes: b1.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 100,
            updated_at: 100,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      100,
    );
    // Simulate dirty cloud: blob vanished from R2 while metadata remained in Postgres.
    r2.blobs.delete(b1.hash);
    try {
      await prepareSeal(db, r2, USER, DEV_A, "Boox A", [{ id: LOG_1, ink_hash: b1.hash }], 120);
      expect.fail("expected MissingBlobsError");
    } catch (err) {
      expect(err).toBeInstanceOf(MissingBlobsError);
      expect((err as MissingBlobsError).missingHashes).toEqual([b1.hash]);
    }
    expect((await getWriterStatus(db, USER.userId)).lease_state).toBe("device_live");

    // Re-uploading just that missing hash lets prepareSeal succeed.
    await r2.put(b1.hash, b1.bytes);
    const sealed = await prepareSeal(db, r2, USER, DEV_A, "Boox A", [{ id: LOG_1, ink_hash: b1.hash }], 130);
    expect(sealed.status.lease_state).toBe("device_prepared");

    // Lost-device ack also enters explicit device_prepared(lost_device).
    await cancelHandOff(db, USER.userId, true);
    const lost = await ackLostDevice(db, USER.userId, true, 140);
    expect(lost.lease_state).toBe("device_prepared");
    expect(lost.prepare_reason).toBe("lost_device");
  });

  it("unifies live Render handOff: finishes open device-handoff window to cloud_live, refuses Hand-back window, preserves migrated Elton row", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const b1 = await makeZdlBlob([PAGE_1, PAGE_2, PAGE_3], 11);
    const bAfterDel = await makeZdlBlob([PAGE_1, PAGE_3], 12);
    await r2.put(b1.hash, b1.bytes);
    await r2.put(bAfterDel.hash, bAfterDel.bytes);

    await claimWriter(db, USER.userId, DEV_A, "GoColor7_2", { now: 1_000 });
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [],
        logs: [
          {
            id: LOG_1,
            notebook_id: null,
            ink_hash: b1.hash,
            ink_bytes: b1.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 1_000,
            updated_at: 1_000,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      1_000,
    );

    // 1) Open device handoff window -> "Make cloud the writer" (handOff target="cloud") finishes it into cloud_live.
    await prepareSeal(db, r2, USER, DEV_A, "GoColor7_2", [{ id: LOG_1, ink_hash: b1.hash }], 1_100);
    const openWin = await handOff(db, USER.userId, true, { target: "device", now: 1_200 });
    expect(openWin.lease_state).toBe("handoff_open");
    expect(openWin.writer_kind).toBe("device");

    const finished = await handOff(db, USER.userId, true, { target: "cloud", now: 1_250 });
    expect(finished.lease_state).toBe("cloud_live");
    expect(finished.state).toBe("cloud_live");
    expect(finished.writer_kind).toBe("cloud");
    expect(finished.handoff_until).toBeNull();
    expect(finished.cloud_edit_count).toBe(0);

    // 2) Hand back opens a cloud handoff window; handOff(cloud) MUST NOT hijack an open Hand-back window.
    const hb = await handBack(db, USER.userId, true, 1_300);
    expect(hb.lease_state).toBe("handoff_open");
    expect(hb.writer_kind).toBe("cloud");
    await expect(handOff(db, USER.userId, true, { target: "cloud", now: 1_310 })).rejects.toThrow(/already done/i);

    // 3) Simulate Elton's exact live migrated row after 0008 (cloud_live, cloud_edit_count=4, undo token populated).
    const row = db.state.live_writers.get(USER.userId)!;
    const log = db.state.notebook_logs.get(LOG_1)!;
    log.ink_hash = bAfterDel.hash;
    log.ink_bytes = bAfterDel.bytes.byteLength;
    log.rev = 3557;
    row.lease_state = "cloud_live";
    row.writer_kind = "cloud";
    row.handoff_until = null;
    row.return_state = null;
    row.handoff_rev = null;
    row.prepare_reason = null;
    row.prepared_rev = null;
    row.transfer_prepared_at = 1_797_056_493_670;
    row.cloud_edit_count = 4;
    row.cloud_undo_log = LOG_1;
    row.cloud_undo_page = PAGE_2;
    row.cloud_undo_prev = b1.hash;
    row.cloud_undo_after = bAfterDel.hash;

    const status = await getWriterStatus(db, USER.userId, undefined, 2_000);
    expect(status).toMatchObject({
      state: "cloud_live",
      lease_state: "cloud_live",
      writer_kind: "cloud",
      device_id: "cloud",
      cloud_edit_count: 4,
      can_hand_back: true,
      can_cancel_cloud: false,
      handoff_open: false,
    });

    // Boox push is still frozen with NotLiveWriter.
    await expect(
      push(
        db,
        r2,
        { schema_version: SCHEMA_VERSION, device_id: DEV_A, notebooks: [], logs: [], links: [], blobs: {} },
        USER,
        2_010,
      ),
    ).rejects.toBeInstanceOf(NotLiveWriter);

    // Existing undo token still works with 0 blob GETs and keeps cloud_edit_count >= 4 (cancel stays closed).
    r2.resetCounts();
    const undone = await undoDelete(db, r2, USER, PAGE_2, 2_020);
    expect(undone).toEqual({ ok: true, restored: true, page_id: PAGE_2 });
    expect(r2.counts.get).toBe(0);
    expect(db.state.notebook_logs.get(LOG_1)!.ink_hash).toBe(b1.hash);
    expect((await getWriterStatus(db, USER.userId, undefined, 2_030)).cloud_edit_count).toBe(4);
  });

  it("cloud movePage and placeNotebook keep delete undo only, and a loop drop repairs the ignored parent", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const NB_A = "aaaa1111-1111-4111-8111-111111111111";
    const NB_B = "bbbb2222-2222-4222-8222-222222222222";
    const NB_C = "cccc3333-3333-4333-8333-333333333333";
    const bA = await makeZdlBlob([PAGE_1, PAGE_2], 21, 2);
    const bB = await makeZdlBlob([PAGE_3], 22, 2);
    await r2.put(bA.hash, bA.bytes);
    await r2.put(bB.hash, bB.bytes);

    await claimWriter(db, USER.userId, DEV_A, "GoColor7_2", { now: 1_000 });
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [
          { id: NB_A, title: "A", position: "a0", parent_id: null, archived: false, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
          { id: NB_B, title: "B", position: "a1", parent_id: null, archived: false, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
          { id: NB_C, title: "C", position: "a2", parent_id: NB_A, archived: false, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
        ],
        logs: [
          { id: LOG_1, notebook_id: NB_A, ink_hash: bA.hash, ink_bytes: bA.bytes.byteLength, slice_height: 1420, conflict_of: null, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
          { id: LOG_2, notebook_id: NB_B, ink_hash: bB.hash, ink_bytes: bB.bytes.byteLength, slice_height: 1420, conflict_of: null, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
        ],
        links: [],
        blobs: {},
      },
      USER,
      1_000,
    );

    // Move & place MUST refuse before cloud_live.
    await expect(movePage(db, r2, USER, PAGE_2, NB_B, null, 1_050)).rejects.toBeInstanceOf(NotLiveWriter);
    await expect(placeNotebook(db, USER, NB_B, NB_A, null, 1_050)).rejects.toBeInstanceOf(NotLiveWriter);

    await prepareSeal(
      db,
      r2,
      USER,
      DEV_A,
      "GoColor7_2",
      [
        { id: LOG_1, ink_hash: bA.hash },
        { id: LOG_2, ink_hash: bB.hash },
      ],
      1_100,
    );
    await handOff(db, USER.userId, true, { target: "cloud", now: 1_200 });

    // Move PAGE_2 from NB_A -> NB_B (before PAGE_3).
    const moved = await movePage(db, r2, USER, PAGE_2, NB_B, PAGE_3, 1_300);
    expect(moved).toEqual({ ok: true, page_id: PAGE_2, notebook_id: NB_B });
    expect(readSliceIndex(await r2.get(db.state.notebook_logs.get(LOG_1)!.ink_hash!)).map((s) => s.id)).toEqual([PAGE_1]);
    expect(readSliceIndex(await r2.get(db.state.notebook_logs.get(LOG_2)!.ink_hash!)).map((s) => s.id)).toEqual([PAGE_2, PAGE_3]);
    expect(db.state.notebook_log_versions.map((v) => v.source)).toEqual(["cloud_move_dest", "cloud_move_src"]);

    // Move has no undo. Putting the page back is a second move.
    await expect(undoDelete(db, r2, USER, PAGE_2, 1_400)).rejects.toThrow();
    const movedBack = await movePage(db, r2, USER, PAGE_2, NB_A, null, 1_410);
    expect(movedBack.notebook_id).toBe(NB_A);
    expect(readSliceIndex(await r2.get(db.state.notebook_logs.get(LOG_1)!.ink_hash!)).map((s) => s.id)).toEqual([PAGE_1, PAGE_2]);
    expect(readSliceIndex(await r2.get(db.state.notebook_logs.get(LOG_2)!.ink_hash!)).map((s) => s.id)).toEqual([PAGE_3]);

    // Cycle guards on placeNotebook: cannot place NB_A under itself or under its child NB_C!
    await expect(placeNotebook(db, USER, NB_A, NB_A, null, 1_500)).rejects.toThrow(/under itself/i);
    await expect(placeNotebook(db, USER, NB_A, NB_C, null, 1_500)).rejects.toThrow(/own child/i);

    // Place has no undo, and it leaves an open delete undo in place.
    const deleted = await deletePage(db, r2, USER, PAGE_2, 1_550);
    expect(deleted.deleted).toBe(true);
    const placed = await placeNotebook(db, USER, NB_B, null, NB_A, 1_600);
    expect(placed.parent_id).toBeNull();
    expect(placed.position < "a0").toBe(true);
    expect(db.state.notebooks.get(NB_B)!.position).toBe(placed.position);
    await expect(undoDelete(db, r2, USER, NB_B, 1_700)).rejects.toThrow();
    const undone = await undoDelete(db, r2, USER, PAGE_2, 1_710);
    expect(undone.restored).toBe(true);

    // A loop shows both members at the top. Placing one under the other cuts the ignored pointer.
    db.state.notebooks.get(NB_A)!.parent_id = NB_B;
    db.state.notebooks.get(NB_B)!.parent_id = NB_A;
    const repaired = await placeNotebook(db, USER, NB_B, NB_A, null, 1_800);
    expect(repaired.parent_id).toBe(NB_A);
    expect(db.state.notebooks.get(NB_A)!.parent_id).toBeNull();
    expect(db.state.notebooks.get(NB_B)!.parent_id).toBe(NB_A);

    // Deleting the last page of a notebook is allowed, and undo restores that log.
    const only = await deletePage(db, r2, USER, PAGE_3, 1_900);
    expect(only.deleted).toBe(true);
    expect(readSliceIndex(await r2.get(db.state.notebook_logs.get(LOG_2)!.ink_hash!))).toEqual([]);
    const restoredOnly = await undoDelete(db, r2, USER, PAGE_3, 1_910);
    expect(restoredOnly.restored).toBe(true);
    expect(readSliceIndex(await r2.get(db.state.notebook_logs.get(LOG_2)!.ink_hash!)).map((s) => s.id)).toEqual([PAGE_3]);

    // Base-62 fractional indexing sanity check.
    expect(positionBetween(null, null)).toBe("a0");
    expect(positionBetween("a0", "a1")).toBe("a0V");
    expect(positionBetween(null, "a0")).toBe("Zz");
  });

  it("creates, renames, archives, and deletes a notebook without losing its pages", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const PARENT = "aaaa1111-1111-4111-8111-111111111111";
    const scratch = await makeZdlBlob([], 41, 0);
    const parentLog = await makeZdlBlob([], 42, 0);
    await r2.put(scratch.hash, scratch.bytes);
    await r2.put(parentLog.hash, parentLog.bytes);
    await claimWriter(db, USER.userId, DEV_A, "GoColor7_2", { now: 1_000 });
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [
          { id: PARENT, title: "Parent", position: "a0", parent_id: null, archived: false, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
        ],
        logs: [
          { id: LOG_1, notebook_id: null, ink_hash: scratch.hash, ink_bytes: scratch.bytes.byteLength, slice_height: 1420, conflict_of: null, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
          { id: LOG_2, notebook_id: PARENT, ink_hash: parentLog.hash, ink_bytes: parentLog.bytes.byteLength, slice_height: 1420, conflict_of: null, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
        ],
        links: [],
        blobs: {},
      },
      USER,
      1_000,
    );
    await prepareSeal(db, r2, USER, DEV_A, "GoColor7_2", [
      { id: LOG_1, ink_hash: scratch.hash },
      { id: LOG_2, ink_hash: parentLog.hash },
    ], 1_100);
    await handOff(db, USER.userId, true, { target: "cloud", now: 1_200 });

    await expect(createNotebook(db, r2, USER, "   ", null, 1_250)).rejects.toThrow(/name is required/i);
    const created = await createNotebook(db, r2, USER, "  Field   notes ", PARENT, 1_300);
    expect(created.title).toBe("Field notes");
    expect(created.parent_id).toBe(PARENT);
    expect(await listPages(db, created.notebook_id, USER, r2, false)).toEqual([]);

    const page = await makeZdlBlob([PAGE_1], 43, 1);
    await r2.put(page.hash, page.bytes);
    const childLog = [...db.state.notebook_logs.values()].find((l) => l.notebook_id === created.notebook_id)!;
    childLog.ink_hash = page.hash;
    childLog.ink_bytes = page.bytes.byteLength;

    await renameNotebook(db, USER, created.notebook_id, "Field notes 2", 1_400);
    await setNotebookArchived(db, USER, created.notebook_id, true, 1_500);
    const listed = await listNotebooks(db, USER, r2);
    expect(listed.find((n) => n.id === created.notebook_id)).toMatchObject({ title: "Field notes 2", archived: true, parent_id: PARENT });

    const deleted = await deleteNotebook(db, r2, USER, created.notebook_id, 1_600);
    expect(deleted.moved).toBe(1);
    expect(db.state.notebooks.get(created.notebook_id)!.deleted_at).toBe(1_600);
    expect((await listPages(db, "scratchpad", USER, r2, false)).map((p) => p.id)).toEqual([PAGE_1]);
    expect(await listPages(db, created.notebook_id, USER, r2, false).catch((err: Error) => err.message)).toBe("notebook not found");
  });

  it("creates and places notebooks when live rows use non-order-key positions", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const STRESS_A = "a1111111-1111-4111-8111-111111111111";
    const STRESS_B = "a3333333-3333-4333-8333-333333333333";
    const NORMAL = "aaaa1111-1111-4111-8111-111111111111";
    const scratch = await makeZdlBlob([], 41, 0);
    await r2.put(scratch.hash, scratch.bytes);
    await claimWriter(db, USER.userId, DEV_A, "GoColor7_2", { now: 1_000 });
    for (const row of [
      { id: STRESS_A, title: "stress 32mb", position: "zzzz-stress-a" },
      { id: STRESS_B, title: "stress dest", position: "zzzz-stress-b" },
    ]) {
      db.state.notebooks.set(row.id, {
        ...row,
        parent_id: null,
        archived: false,
        created_at: 1000,
        updated_at: 1000,
        deleted_at: null,
        rev: 1,
      });
      db.state.row_owners.set(`notebooks:${row.id}`, USER.userId);
    }
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV_A,
        notebooks: [
          { id: NORMAL, title: "Normal", position: "a0", parent_id: null, archived: false, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
          { id: STRESS_A, title: "stress 32mb", position: "zzzz-stress-a", parent_id: null, archived: false, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 1 },
          { id: STRESS_B, title: "stress dest", position: "zzzz-stress-b", parent_id: null, archived: false, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 1 },
        ],
        logs: [
          { id: LOG_1, notebook_id: null, ink_hash: scratch.hash, ink_bytes: scratch.bytes.byteLength, slice_height: 1420, conflict_of: null, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
        ],
        links: [],
        blobs: {},
      },
      USER,
      1_000,
    );
    await prepareSeal(db, r2, USER, DEV_A, "GoColor7_2", [{ id: LOG_1, ink_hash: scratch.hash }], 1_100);
    await handOff(db, USER.userId, true, { target: "cloud", now: 1_200 });

    expect(isOrderKey("zzzz-stress-a")).toBe(false);
    expect(isOrderKey("zzzz-stress-b")).toBe(false);
    expect(() => positionBetween("zzzz-stress-b", null)).toThrow(BadRequest);
    expect(() => positionBetween("zzzz-stress-b", null)).toThrow(/invalid order key: zzzz-stress-b/);

    const created = await createNotebook(db, r2, USER, "After junk", null, 1_300);
    const createdPos = db.state.notebooks.get(created.notebook_id)!.position;
    expect(isOrderKey(createdPos)).toBe(true);
    expect(createdPos > "a0").toBe(true);
    expect(db.state.notebooks.get(STRESS_A)!.position).toBe("zzzz-stress-a");
    expect(db.state.notebooks.get(STRESS_B)!.position).toBe("zzzz-stress-b");

    const placed = await placeNotebook(db, USER, NORMAL, null, STRESS_B, 1_400);
    expect(isOrderKey(placed.position)).toBe(true);
    expect(db.state.notebooks.get(STRESS_A)!.position).toBe("zzzz-stress-a");
    expect(db.state.notebooks.get(STRESS_B)!.position).toBe("zzzz-stress-b");

    const listed = await listNotebooks(db, USER, r2);
    expect(listed.find((n) => n.id === STRESS_A)?.position).toBe("zzzz-stress-a");
    expect(listed.find((n) => n.id === STRESS_B)?.position).toBe("zzzz-stress-b");
    expect(listed.find((n) => n.id === created.notebook_id)?.title).toBe("After junk");

    const renamed = await renameNotebook(db, USER, STRESS_A, "stress renamed", 1_500);
    expect(renamed.title).toBe("stress renamed");
    expect(db.state.notebooks.get(STRESS_A)!.position).toBe("zzzz-stress-a");
  });

  it("rejects a new invalid position and keeps an unchanged stored key", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const STRESS_A = "a1111111-1111-4111-8111-111111111111";
    const FRESH = "bbbb1111-1111-4111-8111-111111111111";
    await claimWriter(db, USER.userId, DEV_A, "GoColor7_2", { now: 1_000 });
    db.state.notebooks.set(STRESS_A, {
      id: STRESS_A,
      title: "stress 32mb",
      position: "zzzz-stress-a",
      parent_id: null,
      archived: false,
      created_at: 1000,
      updated_at: 1000,
      deleted_at: null,
      rev: 1,
    });
    db.state.row_owners.set(`notebooks:${STRESS_A}`, USER.userId);

    const pushNotebook = (id: string, title: string, position: string, updatedAt: number, baseRev: number) =>
      push(
        db,
        r2,
        {
          schema_version: SCHEMA_VERSION,
          device_id: DEV_A,
          notebooks: [
            { id, title, position, parent_id: null, archived: false, created_at: 1000, updated_at: updatedAt, deleted_at: null, base_rev: baseRev },
          ],
          logs: [],
          links: [],
          blobs: {},
        },
        USER,
        updatedAt,
      );

    await expect(pushNotebook(FRESH, "fresh", "zzzz-stress-b", 1_100, 0)).rejects.toThrow(BadRequest);
    await expect(pushNotebook(FRESH, "fresh", "zzzz-stress-b", 1_100, 0)).rejects.toThrow("invalid order key: zzzz-stress-b");
    expect(db.state.notebooks.has(FRESH)).toBe(false);

    await pushNotebook(STRESS_A, "stress kept", "zzzz-stress-a", 1_200, 1);
    expect(db.state.notebooks.get(STRESS_A)).toMatchObject({ title: "stress kept", position: "zzzz-stress-a" });

    await expect(pushNotebook(STRESS_A, "stress kept", "zzzz-stress-c", 1_300, db.state.notebooks.get(STRESS_A)!.rev)).rejects.toThrow(
      "invalid order key: zzzz-stress-c",
    );
    expect(db.state.notebooks.get(STRESS_A)!.position).toBe("zzzz-stress-a");
  });
});

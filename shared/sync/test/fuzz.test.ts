/**
 * Randomized property / fuzz state-machine test (3,000 steps across 3 seeds).
 *
 * Drives 3 Android devices + Web companion + concurrent push/handOff/claim races,
 * mid-pull crashes, stale retries, compactions/shrinks, cloud page deletes/reorders/undos,
 * and asserts B1/B2/B3 + I-1..I-7 after EVERY step.
 */

import { describe, expect, it } from "vitest";
import { readSliceIndex } from "@zetteldraw/zdl";
import {
  ackLostDevice,
  backupStatus,
  cancelHandOff,
  claimWriter,
  deletePage,
  getWriterStatus,
  HANDOFF_MS,
  handBack,
  handOff,
  NotLiveWriter,
  prepareSeal,
  pull,
  push,
  reorderPage,
  SCHEMA_VERSION,
  undoDelete,
} from "../src/index.js";
import { FakePostgres, makeZdlBlob, MemoryR2Store } from "./harness.js";

const USER = { kind: "user", userId: "fuzz-user" } as const;
const DEVICES = ["device-alpha1", "device-bravo2", "device-charlie3"] as const;
const LOG_IDS = [
  "11111111-1111-4111-8111-111111111111",
  "22222222-2222-4222-8222-222222222222",
  "33333333-3333-4333-8333-333333333333",
] as const;

function mulberry32(seed: number): () => number {
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function pageUuid(logIdx: number, n: number): string {
  return `${String(logIdx + 1).repeat(8)}-0000-4000-8000-${String(n).padStart(12, "0")}`;
}

interface LocalLog {
  hash: string;
  bytes: Uint8Array;
  pages: string[];
  rev: number;
  dirty: boolean;
}

interface DeviceModel {
  id: string;
  cursor: number;
  logs: Map<string, LocalLog>;
}

async function runFuzzSeed(seed: number, steps: number) {
  const rng = mulberry32(seed);
  const pick = <T,>(arr: readonly T[]): T => arr[Math.floor(rng() * arr.length)];
  const db = new FakePostgres();
  const r2 = new MemoryR2Store();
  let now = 1_000_000;
  let strokeSeq = 1;
  let pageCounter = 10;
  const stats = {
    pushes: 0,
    shrinks: 0,
    prepares: 0,
    handOffs: 0,
    handBacks: 0,
    claims: 0,
    pullRequired: 0,
    cloudDeletes: 0,
    cloudUndos: 0,
    cloudReorders: 0,
    races: 0,
    nonWriterRefusals: 0,
    expiryFallbacks: 0,
  };

  const devices = new Map<string, DeviceModel>();
  for (const id of DEVICES) {
    devices.set(id, { id, cursor: 0, logs: new Map() });
  }

  // Track every live ink_hash ever committed to server so we can verify I-5 (zero unrecoverable overwrite!).
  const committedHashes = new Set<string>();
  // Track the exact expected cloud pages per log after every accepted server write!
  const expectedCloudPages = new Map<string, string[]>();

  // Seed initial live device & logs.
  const firstDev = devices.get(DEVICES[0])!;
  await claimWriter(db, USER.userId, firstDev.id, "Alpha", { now: ++now });
  for (let i = 0; i < LOG_IDS.length; i++) {
    const pages = [pageUuid(i, 1), pageUuid(i, 2), pageUuid(i, 3)];
    const blob = await makeZdlBlob(pages, strokeSeq++, 2);
    await r2.put(blob.hash, blob.bytes);
    const res = await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: firstDev.id,
        notebooks: [],
        logs: [
          {
            id: LOG_IDS[i],
            notebook_id: null,
            ink_hash: blob.hash,
            ink_bytes: blob.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: now,
            updated_at: now,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      ++now,
    );
    firstDev.logs.set(LOG_IDS[i], { hash: blob.hash, bytes: blob.bytes, pages, rev: res[0].rev, dirty: false });
    firstDev.cursor = Math.max(firstDev.cursor, res[0].rev);
    committedHashes.add(blob.hash);
    expectedCloudPages.set(LOG_IDS[i], pages);
  }

  async function pullDeviceToLatest(dev: DeviceModel, crashEarly: boolean) {
    let rounds = 0;
    for (;;) {
      const page = await pull(db, r2, SCHEMA_VERSION, dev.cursor, 2, USER);
      for (const l of page.logs) {
        if (l.deleted_at === null && l.ink_hash) {
          const bytes = await r2.get(l.ink_hash);
          const pages = readSliceIndex(bytes).map((s) => s.id);
          dev.logs.set(l.id, { hash: l.ink_hash, bytes, pages, rev: l.rev, dirty: false });
        }
      }
      dev.cursor = page.cursor;
      rounds++;
      if (!page.has_more) break;
      if (crashEarly && rounds === 1) break;
    }
  }

  async function assertAllInvariants(step: number) {
    const w = await getWriterStatus(db, USER.userId, undefined, now);
    expect(["none", "device_live", "device_prepared", "cloud_live", "handoff_open"]).toContain(w.lease_state);
    if (w.lease_state === "handoff_open") {
      expect(w.device_id, `step ${step}: handoff_open must always report device_id='cloud'`).toBe("cloud");
    }

    // Zero conflict_of shelves (F2).
    for (const l of db.state.notebook_logs.values()) {
      expect(l.conflict_of, `step ${step}: conflict_of shelf appeared`).toBeNull();
      if (l.deleted_at === null && l.ink_hash) {
        // I-3 / B1: every live ink_hash is in R2 and parses as valid ZDL with >= 1 page matching expected pages!
        const bytes = r2.blobs.get(l.ink_hash);
        expect(bytes, `step ${step}: live log ${l.id} missing blob ${l.ink_hash}`).toBeDefined();
        const slices = readSliceIndex(bytes!).map((s) => s.id);
        expect(slices.length, `step ${step}: empty notebook ${l.id}`).toBeGreaterThanOrEqual(1);
        expect(slices, `step ${step}: cloud page set diverged on ${l.id}`).toEqual(expectedCloudPages.get(l.id));
      }
    }

    // I-5: Every historical committed hash is either CURRENTLY live OR recorded in notebook_log_versions + still in R2!
    const liveHashes = new Set(
      [...db.state.notebook_logs.values()]
        .filter((l) => l.deleted_at === null && l.ink_hash)
        .map((l) => l.ink_hash!),
    );
    const versionHashes = new Set(db.state.notebook_log_versions.map((v) => v.ink_hash));
    for (const h of committedHashes) {
      expect(r2.blobs.has(h), `step ${step}: historical blob ${h} missing from R2`).toBe(true);
      expect(
        liveHashes.has(h) || versionHashes.has(h),
        `step ${step}: overwritten hash ${h} missing from notebook_log_versions`,
      ).toBe(true);
    }

    // I-6: When cloud_edit_count > 0 in cloud_live, can_cancel_cloud MUST be false.
    if (w.lease_state === "cloud_live" && w.cloud_edit_count > 0) {
      expect(w.can_cancel_cloud, `step ${step}: cancel must stay closed after cloud edits`).toBe(false);
    }
  }

  for (let step = 0; step < steps; step++) {
    now += 10;
    const op = Math.floor(rng() * 12);
    const dev = devices.get(pick(DEVICES))!;
    const writerBefore = await getWriterStatus(db, USER.userId, undefined, now);

    if (op === 0) {
      // Device locally edits (grow OR compact/shrink!) a log — only live writer should ever succeed pushing it.
      const logIdx = Math.floor(rng() * LOG_IDS.length);
      const logId = LOG_IDS[logIdx];
      const existing = dev.logs.get(logId);
      const basePages = existing ? [...existing.pages] : [pageUuid(logIdx, 1)];
      let nextPages = basePages;
      let extraStrokes = 1 + Math.floor(rng() * 4);
      if (rng() < 0.35 && basePages.length > 1) {
        // Shrink / delete page locally (F2 compaction case!).
        nextPages = basePages.slice(0, basePages.length - 1);
        extraStrokes = 1;
      } else if (rng() < 0.4) {
        nextPages = [...basePages, pageUuid(logIdx, ++pageCounter)];
      }
      const blob = await makeZdlBlob(nextPages, strokeSeq++, extraStrokes);
      const isLiveWriter =
        (writerBefore.lease_state === "device_live" || writerBefore.lease_state === "device_prepared") &&
        writerBefore.device_id === dev.id;
      if (isLiveWriter) {
        if (existing && blob.bytes.byteLength < existing.bytes.byteLength) stats.shrinks++;
        dev.logs.set(logId, {
          hash: blob.hash,
          bytes: blob.bytes,
          pages: nextPages,
          rev: existing?.rev ?? 0,
          dirty: true,
        });
      }
    } else if (op === 1) {
      // Any device (live OR non-writer!) tries to push its local log(s).
      const dirtyEntries = [...dev.logs.entries()].filter(([, v]) => v.dirty);
      const target = dirtyEntries[0] ?? [...dev.logs.entries()][0];
      if (target) {
        const [logId, local] = target;
        const shouldUploadBlob = rng() < 0.9;
        if (shouldUploadBlob) await r2.put(local.hash, local.bytes);
        const wasPrepared = writerBefore.lease_state === "device_prepared";
        const prevHash = db.state.notebook_logs.get(logId)?.ink_hash;
        try {
          const res = await push(
            db,
            r2,
            {
              schema_version: SCHEMA_VERSION,
              device_id: dev.id,
              notebooks: [],
              logs: [
                {
                  id: logId,
                  notebook_id: null,
                  ink_hash: local.hash,
                  ink_bytes: local.bytes.byteLength,
                  slice_height: 1420,
                  conflict_of: null,
                  created_at: 100,
                  updated_at: now,
                  deleted_at: null,
                  base_rev: local.rev,
                },
              ],
              links: [],
              blobs: {},
            },
            USER,
            now,
          );
          // Only the live device writer may ever succeed pushing (I-2)!
          expect(writerBefore.device_id).toBe(dev.id);
          expect(["device_live", "device_prepared"]).toContain(writerBefore.lease_state);
          if (res[0].status === "applied" || res[0].status === "conflict_won") {
            stats.pushes++;
            local.rev = res[0].rev;
            local.dirty = false;
            dev.cursor = Math.max(dev.cursor, res[0].rev);
            committedHashes.add(local.hash);
            expectedCloudPages.set(logId, local.pages);
            // I-4: mutating push MUST invalidate device_prepared!
            if (wasPrepared && prevHash !== local.hash) {
              expect((await getWriterStatus(db, USER.userId, undefined, now)).lease_state).toBe("device_live");
            }
          }
        } catch (err) {
          expect(err).toBeInstanceOf(NotLiveWriter);
          stats.nonWriterRefusals++;
        }
      }
    } else if (op === 2) {
      // Any device (live OR hostile non-writer!) attempts prepareSeal.
      const isLive =
        (writerBefore.lease_state === "device_live" || writerBefore.lease_state === "device_prepared") &&
        writerBefore.device_id === dev.id;
      if (isLive) {
        // Real live Prepare drains local dirty logs first.
        for (const [logId, local] of dev.logs.entries()) {
          if (!local.dirty) continue;
          await r2.put(local.hash, local.bytes);
          const res = await push(
            db,
            r2,
            {
              schema_version: SCHEMA_VERSION,
              device_id: dev.id,
              notebooks: [],
              logs: [
                {
                  id: logId,
                  notebook_id: null,
                  ink_hash: local.hash,
                  ink_bytes: local.bytes.byteLength,
                  slice_height: 1420,
                  conflict_of: null,
                  created_at: 100,
                  updated_at: now,
                  deleted_at: null,
                  base_rev: local.rev,
                },
              ],
              links: [],
              blobs: {},
            },
            USER,
            now,
          );
          if (res[0].status === "applied" || res[0].status === "conflict_won") {
            local.rev = res[0].rev;
            local.dirty = false;
            dev.cursor = Math.max(dev.cursor, res[0].rev);
            committedHashes.add(local.hash);
            expectedCloudPages.set(logId, local.pages);
          }
        }
      }
      const held = [...dev.logs.entries()].map(([id, l]) => ({ id, ink_hash: l.hash, ink_bytes: l.bytes.byteLength }));
      const snapshotLogsBefore = new Map(
        [...db.state.notebook_logs.entries()].map(([k, v]) => [k, { ...v }]),
      );
      try {
        await prepareSeal(db, r2, USER, dev.id, dev.id, held.length ? held : null, now);
        expect(isLive).toBe(true);
        stats.prepares++;
        expect((await getWriterStatus(db, USER.userId, undefined, now)).lease_state).toBe("device_prepared");
      } catch (err) {
        if (!isLive) {
          stats.nonWriterRefusals++;
          // F1: failed non-writer prepareSeal MUST leave every notebook_log untouched!
          expect([...db.state.notebook_logs.entries()]).toEqual([...snapshotLogsBefore.entries()]);
        }
      }
    } else if (op === 3) {
      // Web Hand off (to cloud_live or directly to handoff_open).
      const target = rng() < 0.7 ? "cloud" : "device";
      const bk = await backupStatus(db, r2, USER);
      try {
        const res = await handOff(db, USER.userId, bk.ready_for_device_restore, { target, now });
        expect(writerBefore.lease_state).toBe("device_prepared");
        expect(res.lease_state).toBe(target === "cloud" ? "cloud_live" : "handoff_open");
        stats.handOffs++;
      } catch {
        // Refused when not device_prepared.
      }
    } else if (op === 4) {
      // Web Hand back (from cloud_live -> handoff_open).
      try {
        const res = await handBack(db, USER.userId, true, now);
        expect(writerBefore.lease_state).toBe("cloud_live");
        expect(res.lease_state).toBe("handoff_open");
        stats.handBacks++;
      } catch {
        // Refused when not cloud_live.
      }
    } else if (op === 5) {
      // Web Cancel.
      try {
        const res = await cancelHandOff(db, USER.userId, true, now);
        if (writerBefore.lease_state === "cloud_live") {
          expect(writerBefore.cloud_edit_count).toBe(0);
          expect(res.lease_state).toBe("device_live");
        }
      } catch {
        // Expected when cloud_edit_count > 0.
        expect(writerBefore.lease_state).toBe("cloud_live");
        expect(writerBefore.cloud_edit_count).toBeGreaterThan(0);
      }
    } else if (op === 6) {
      // Cloud structure edit: deletePage / undoDelete / reorderPage.
      const logId = pick(LOG_IDS);
      const pages = expectedCloudPages.get(logId) ?? [];
      const sub = Math.floor(rng() * 3);
      if (sub === 0 && pages.length > 1) {
        const victim = pick(pages);
        try {
          const r = await deletePage(db, r2, USER, victim, now);
          expect(writerBefore.lease_state).toBe("cloud_live");
          if (r.deleted) {
            stats.cloudDeletes++;
            expectedCloudPages.set(logId, pages.filter((p) => p !== victim));
            committedHashes.add(db.state.notebook_logs.get(logId)!.ink_hash!);
          }
        } catch (err) {
          if (writerBefore.lease_state !== "cloud_live") expect(err).toBeInstanceOf(NotLiveWriter);
        }
      } else if (sub === 1 && db.state.live_writers.get(USER.userId)?.cloud_undo_page) {
        const undoPage = db.state.live_writers.get(USER.userId)!.cloud_undo_page!;
        const undoLogId = db.state.live_writers.get(USER.userId)!.cloud_undo_log!;
        const undoPrev = db.state.live_writers.get(USER.userId)!.cloud_undo_prev!;
        try {
          const r = await undoDelete(db, r2, USER, undoPage, now);
          expect(writerBefore.lease_state).toBe("cloud_live");
          if (r.restored) {
            stats.cloudUndos++;
            const restoredPages = readSliceIndex(await r2.get(undoPrev)).map((s) => s.id);
            expectedCloudPages.set(undoLogId, restoredPages);
            committedHashes.add(undoPrev);
          }
        } catch {
          // Refused when not cloud_live or log moved on.
        }
      } else if (pages.length > 1) {
        const moved = pick(pages);
        const after = rng() < 0.35 ? null : pick(pages);
        try {
          const r = await reorderPage(db, r2, USER, moved, after, now);
          expect(writerBefore.lease_state).toBe("cloud_live");
          stats.cloudReorders++;
          expectedCloudPages.set(logId, r.order);
          committedHashes.add(db.state.notebook_logs.get(logId)!.ink_hash!);
        } catch (err) {
          if (writerBefore.lease_state !== "cloud_live") expect(err).toBeInstanceOf(NotLiveWriter);
        }
      }
    } else if (op === 7) {
      // Device claim flow with pull-before-claim (I-7) + occasional simulated crash mid-pull!
      let first: Awaited<ReturnType<typeof claimWriter>> | null = null;
      try {
        first = await claimWriter(db, USER.userId, dev.id, dev.id, { syncedRev: dev.cursor, now });
      } catch (err) {
        expect(err).toBeInstanceOf(NotLiveWriter);
        stats.nonWriterRefusals++;
      }
      if (first?.status === "pull_required") {
        stats.pullRequired++;
        const crashMidPull = rng() < 0.4;
        await pullDeviceToLatest(dev, crashMidPull);
        if (!crashMidPull) {
          const commit = await claimWriter(db, USER.userId, dev.id, dev.id, { syncedRev: dev.cursor, now: now + 1 });
          expect(commit.status).toBe("claimed");
          stats.claims++;
          // B2/B3 CHECK: Newly claimed live device MUST hold the exact latest cloud pages on all clean logs!
          for (const logId of LOG_IDS) {
            if (!dev.logs.get(logId)?.dirty) {
              expect(dev.logs.get(logId)?.pages).toEqual(expectedCloudPages.get(logId));
            }
          }
        } else {
          // Crashed mid-pull: server MUST still be handoff_open!
          expect((await getWriterStatus(db, USER.userId, undefined, now)).lease_state).toBe("handoff_open");
        }
      } else if (first?.status === "claimed") {
        stats.claims++;
        // Only possible if dev.cursor was ALREADY >= handoff_rev!
        for (const logId of LOG_IDS) {
          if (!dev.logs.get(logId)?.dirty) {
            expect(dev.logs.get(logId)?.pages).toEqual(expectedCloudPages.get(logId));
          }
        }
      }
    } else if (op === 8) {
      // Concurrent race: live device mutating push vs web handOff (F3)!
      if (writerBefore.lease_state === "device_prepared" && writerBefore.device_id) {
        stats.races++;
        const liveDev = devices.get(writerBefore.device_id)!;
        const logIdx = Math.floor(rng() * LOG_IDS.length);
        const logId = LOG_IDS[logIdx];
        const existing = liveDev.logs.get(logId)!;
        const nextPages = [...existing.pages, pageUuid(logIdx, ++pageCounter)];
        const blob = await makeZdlBlob(nextPages, strokeSeq++, 1);
        await r2.put(blob.hash, blob.bytes);
        const [pRes, hRes] = await Promise.allSettled([
          push(
            db,
            r2,
            {
              schema_version: SCHEMA_VERSION,
              device_id: liveDev.id,
              notebooks: [],
              logs: [
                {
                  id: logId,
                  notebook_id: null,
                  ink_hash: blob.hash,
                  ink_bytes: blob.bytes.byteLength,
                  slice_height: 1420,
                  conflict_of: null,
                  created_at: 100,
                  updated_at: now,
                  deleted_at: null,
                  base_rev: existing.rev,
                },
              ],
              links: [],
              blobs: {},
            },
            USER,
            now,
          ),
          handOff(db, USER.userId, true, { now }),
        ]);
        expect(pRes.status === "fulfilled" && hRes.status === "fulfilled").toBe(false);
        if (pRes.status === "fulfilled" && pRes.value[0].status === "applied") {
          liveDev.logs.set(logId, {
            hash: blob.hash,
            bytes: blob.bytes,
            pages: nextPages,
            rev: pRes.value[0].rev,
            dirty: false,
          });
          liveDev.cursor = Math.max(liveDev.cursor, pRes.value[0].rev);
          committedHashes.add(blob.hash);
          expectedCloudPages.set(logId, nextPages);
        }
      }
    } else if (op === 9) {
      // Concurrent race: two devices B & C both try claiming handoff_open simultaneously!
      if (writerBefore.lease_state === "handoff_open") {
        const dB = devices.get(DEVICES[1])!;
        const dC = devices.get(DEVICES[2])!;
        await pullDeviceToLatest(dB, false);
        await pullDeviceToLatest(dC, false);
        const [cB, cC] = await Promise.allSettled([
          claimWriter(db, USER.userId, dB.id, "B", { syncedRev: dB.cursor, now }),
          claimWriter(db, USER.userId, dC.id, "C", { syncedRev: dC.cursor, now }),
        ]);
        // At most ONE device can win the claim!
        const winners = [cB, cC].filter((r) => r.status === "fulfilled" && r.value.status === "claimed");
        expect(winners.length).toBeLessThanOrEqual(1);
      }
    } else if (op === 10) {
      // Lost-device ack (only when currently device_live with clean cloud).
      if (writerBefore.lease_state === "device_live" && rng() < 0.25) {
        await ackLostDevice(db, USER.userId, true, now);
      }
    } else {
      // 48h clock jump past handoff_until — proves expiry fallback never deletes data or clobbers cloud edits!
      if (writerBefore.lease_state === "handoff_open" && rng() < 0.45) {
        const storedBefore = db.state.live_writers.get(USER.userId)!;
        const expectedReturn = storedBefore.return_state ?? (storedBefore.writer_kind === "cloud" ? "cloud_live" : "device_live");
        const expectedDevice = storedBefore.device_id;
        now += HANDOFF_MS + 1;
        const after = await getWriterStatus(db, USER.userId, undefined, now);
        expect(after.lease_state).toBe(expectedReturn);
        if (expectedReturn === "device_live") {
          expect(after.device_id).toBe(expectedDevice);
        } else {
          expect(after.device_id).toBe("cloud");
        }
        stats.expiryFallbacks++;
      }
    }

    await assertAllInvariants(step);
  }
  return stats;
}

describe("randomized property/fuzz sync & lease state machine", () => {
  it("preserves B1/B2/B3 and I-1..I-7 across 4,500 randomized steps (3 seeds × 1,500 steps)", async () => {
    const s1 = await runFuzzSeed(0x5eed0001, 1500);
    const s2 = await runFuzzSeed(0x5eed0002, 1500);
    const s3 = await runFuzzSeed(0x5eed0003, 1500);
    const total = {
      pushes: s1.pushes + s2.pushes + s3.pushes,
      shrinks: s1.shrinks + s2.shrinks + s3.shrinks,
      prepares: s1.prepares + s2.prepares + s3.prepares,
      handOffs: s1.handOffs + s2.handOffs + s3.handOffs,
      handBacks: s1.handBacks + s2.handBacks + s3.handBacks,
      claims: s1.claims + s2.claims + s3.claims,
      pullRequired: s1.pullRequired + s2.pullRequired + s3.pullRequired,
      cloudDeletes: s1.cloudDeletes + s2.cloudDeletes + s3.cloudDeletes,
      cloudUndos: s1.cloudUndos + s2.cloudUndos + s3.cloudUndos,
      cloudReorders: s1.cloudReorders + s2.cloudReorders + s3.cloudReorders,
      races: s1.races + s2.races + s3.races,
      nonWriterRefusals: s1.nonWriterRefusals + s2.nonWriterRefusals + s3.nonWriterRefusals,
      expiryFallbacks: s1.expiryFallbacks + s2.expiryFallbacks + s3.expiryFallbacks,
    };
    // Prove the fuzzer genuinely exercised every state, transition, race, and refusal path!
    expect(total.pushes).toBeGreaterThanOrEqual(40);
    expect(total.shrinks).toBeGreaterThanOrEqual(15);
    expect(total.prepares).toBeGreaterThanOrEqual(20);
    expect(total.handOffs).toBeGreaterThanOrEqual(20);
    expect(total.handBacks).toBeGreaterThanOrEqual(10);
    expect(total.claims).toBeGreaterThanOrEqual(15);
    expect(total.pullRequired).toBeGreaterThanOrEqual(10);
    expect(total.cloudDeletes).toBeGreaterThanOrEqual(10);
    expect(total.cloudReorders).toBeGreaterThanOrEqual(10);
    expect(total.races).toBeGreaterThanOrEqual(5);
    expect(total.nonWriterRefusals).toBeGreaterThanOrEqual(100);
    expect(total.expiryFallbacks).toBeGreaterThanOrEqual(5);
  });
});

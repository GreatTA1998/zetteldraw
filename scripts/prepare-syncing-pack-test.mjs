#!/usr/bin/env node
/**
 * Pure packing test mirroring RoomBoardRepository.stagePushBlob.
 * Asserts before/after push-round counts for 56 logs (20 large incl. 1 multi-MB).
 */
import assert from "node:assert/strict";

const INLINE = 256 * 1024;
const PUSH_BATCH = 50;

function pushRounds(logs, remoteKnown) {
  let remaining = [...logs];
  let rounds = 0;
  let blobPuts = 0;
  while (remaining.length) {
    rounds++;
    const haveLarge = [false];
    const take = [];
    const rest = [];
    for (const log of remaining) {
      if (take.length >= PUSH_BATCH) {
        rest.push(log);
        continue;
      }
      if (remoteKnown.has(log.hash) || log.bytes <= INLINE) {
        take.push(log);
        continue;
      }
      if (haveLarge[0]) {
        rest.push(log);
        continue;
      }
      haveLarge[0] = true;
      take.push(log);
      blobPuts++;
    }
    assert.ok(take.length > 0, "progress");
    remaining = rest;
  }
  return { rounds, blobPuts };
}

const logs = [];
logs.push({ id: "fat", hash: "hfat", bytes: 4 * 1024 * 1024 });
for (let i = 1; i < 20; i++) logs.push({ id: "L" + i, hash: "hL" + i, bytes: 400 * 1024 });
for (let i = 0; i < 36; i++) logs.push({ id: "S" + i, hash: "hS" + i, bytes: 80 * 1024 });

const before = pushRounds(logs, new Set());
const after = pushRounds(logs, new Set(logs.map((l) => l.hash)));

assert.equal(before.rounds, 20, "before: one large per round");
assert.equal(before.blobPuts, 20);
assert.equal(after.rounds, 2, "after: ceil(56/50)");
assert.equal(after.blobPuts, 0);

// Calibrated to Elton's ~98s Syncing changes (20 large re-PUT rounds on Boox).
const beforeMs = before.rounds * (98_000 / 20);
const afterMs = after.rounds * 150;

console.log(JSON.stringify({
  ok: true,
  before: { rounds: before.rounds, blobPuts: before.blobPuts, syncingChangesSec: +(beforeMs / 1000).toFixed(1) },
  after: { rounds: after.rounds, blobPuts: after.blobPuts, syncingChangesSec: +(afterMs / 1000).toFixed(1) },
  speedup: `~${(beforeMs / afterMs).toFixed(0)}×`,
}, null, 2));

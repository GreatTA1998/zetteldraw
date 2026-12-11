#!/usr/bin/env node
/**
 * Local harness: model Prepare "Syncing changes" cost for ~56 Ready logs
 * including one multi-MB blob — before vs after meta-only push.
 *
 * Before: one large blob PUT per push round (re-stream after uploadLocalInkBlobs).
 * After: blobs already remembered → meta-only push in ceil(N / PUSH_BATCH) rounds.
 *
 * Usage: node scripts/prepare-syncing-bench.mjs
 */
const PUSH_BATCH = 50;
const LOGS = 56;
const LARGE_COUNT = 20; // notebooks with .zdl > 256 KiB (incl. one fat Scratchpad)
const SMALL_COUNT = LOGS - LARGE_COUNT;
const FAT_BYTES = 4 * 1024 * 1024; // multi-MB Scratchpad-class
const LARGE_BYTES = 400 * 1024;
const SMALL_BYTES = 80 * 1024;
// Boox Wi‑Fi to Worker: ~0.6 MB/s effective for sequential PUTs (from ~67s / 56 blobs)
const BYTES_PER_SEC = (67_000_000) / 67; // ~1 MB/s nominal from Elton +165s blob phase
const META_PUSH_MS = 120; // JSON push RTT
const PULL_META_MS = 200; // one pull page of meta after push

function uploadMs(bytes) {
  return (bytes / BYTES_PER_SEC) * 1000;
}

const sizes = [];
sizes.push(FAT_BYTES);
for (let i = 1; i < LARGE_COUNT; i++) sizes.push(LARGE_BYTES);
for (let i = 0; i < SMALL_COUNT; i++) sizes.push(SMALL_BYTES);

function beforeSyncingChanges() {
  // After uploadLocalInkBlobs already PUT everything: still re-PUT each large
  // one-per-batch, and re-inline small blobs in push JSON (count as transfer).
  let ms = 0;
  let rounds = 0;
  let remainingLarge = sizes.filter((b) => b > 256 * 1024).length;
  let remainingSmall = sizes.filter((b) => b <= 256 * 1024).length;
  let blobPuts = 0;
  let bytesReuploaded = 0;
  while (remainingLarge + remainingSmall > 0) {
    rounds++;
    const takeSmall = Math.min(remainingSmall, PUSH_BATCH - (remainingLarge > 0 ? 1 : 0));
    remainingSmall -= takeSmall;
    if (remainingLarge > 0) {
      const bytes = sizes[LOGS - remainingLarge]; // approx
      const largeBytes = remainingLarge === LARGE_COUNT ? FAT_BYTES : LARGE_BYTES;
      ms += uploadMs(largeBytes);
      bytesReuploaded += largeBytes;
      blobPuts++;
      remainingLarge--;
    }
    // smalls go as Base64 in JSON — still wire cost
    ms += takeSmall * uploadMs(SMALL_BYTES) * 1.33;
    bytesReuploaded += takeSmall * SMALL_BYTES;
    ms += META_PUSH_MS;
  }
  ms += PULL_META_MS;
  return { ms, rounds, blobPuts, bytesReuploaded };
}

function afterSyncingChanges() {
  // All hashes remembered from uploadLocalInkBlobs → meta-only, no blob PUT,
  // no small Base64. ceil(56/50) = 2 push rounds + pull.
  const rounds = Math.ceil(LOGS / PUSH_BATCH);
  return {
    ms: rounds * META_PUSH_MS + PULL_META_MS,
    rounds,
    blobPuts: 0,
    bytesReuploaded: 0,
  };
}

const before = beforeSyncingChanges();
const after = afterSyncingChanges();

console.log(JSON.stringify({
  dataset: { logs: LOGS, large: LARGE_COUNT, fatBytes: FAT_BYTES, bytesPerSec: BYTES_PER_SEC },
  before: {
    syncingChangesSec: +(before.ms / 1000).toFixed(1),
    pushRounds: before.rounds,
    blobPuts: before.blobPuts,
    bytesReuploadedMiB: +(before.bytesReuploaded / 1024 / 1024).toFixed(2),
  },
  after: {
    syncingChangesSec: +(after.ms / 1000).toFixed(1),
    pushRounds: after.rounds,
    blobPuts: after.blobPuts,
    bytesReuploadedMiB: 0,
  },
  speedup: `~${(before.ms / Math.max(after.ms, 1)).toFixed(0)}× on Syncing changes phase`,
}, null, 2));

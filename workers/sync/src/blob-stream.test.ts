/**
 * R2BlobStore.putStream must hand the request stream to R2 and let the
 * sha256 option reject a mismatch. A 50 MiB body is consumed in chunks.
 */
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { R2BlobStore } from "./blob-store.ts";

const CHUNK = 64 * 1024;
const BYTES = 50 * 1024 * 1024;

function chunkStream(total: number, fill: number): ReadableStream<Uint8Array> {
  let sent = 0;
  return new ReadableStream({
    pull(controller) {
      if (sent >= total) {
        controller.close();
        return;
      }
      const n = Math.min(CHUNK, total - sent);
      const chunk = new Uint8Array(n);
      chunk.fill(fill);
      sent += n;
      controller.enqueue(chunk);
    },
  });
}

function fakeBucket() {
  const objects = new Map<string, Uint8Array>();
  let peakChunk = 0;
  let sawFullBuffer = false;
  return {
    objects,
    peakChunk: () => peakChunk,
    sawFullBuffer: () => sawFullBuffer,
    async head(key: string) {
      const body = objects.get(key);
      return body ? { size: body.byteLength } : null;
    },
    async get(key: string) {
      const body = objects.get(key);
      if (!body) return null;
      return { body: chunkStream(body.byteLength, body[0] ?? 0), size: body.byteLength };
    },
    async put(key: string, value: ReadableStream<Uint8Array> | Uint8Array, opts: { sha256?: string }) {
      if (!(value instanceof ReadableStream)) {
        sawFullBuffer = true;
        throw new Error("put received a buffered body");
      }
      const hash = createHash("sha256");
      const reader = value.getReader();
      const parts: Uint8Array[] = [];
      let bytes = 0;
      for (;;) {
        const { done, value: chunk } = await reader.read();
        if (done) break;
        peakChunk = Math.max(peakChunk, chunk.byteLength);
        hash.update(chunk);
        bytes += chunk.byteLength;
        parts.push(chunk);
      }
      const hex = hash.digest("hex");
      if (opts.sha256 && hex !== opts.sha256) {
        throw new Error("The SHA-256 checksum you specified did not match what we received.");
      }
      const stored = new Uint8Array(bytes);
      let offset = 0;
      for (const part of parts) {
        stored.set(part, offset);
        offset += part.byteLength;
      }
      objects.set(key, stored);
      return { size: bytes };
    },
  };
}

const bucket = fakeBucket();
const store = new R2BlobStore(bucket as unknown as R2Bucket);
const body = chunkStream(BYTES, 7);
const digest = createHash("sha256");
const sample = new Uint8Array(CHUNK);
sample.fill(7);
let left = BYTES;
while (left > 0) {
  const n = Math.min(CHUNK, left);
  digest.update(n === CHUNK ? sample : sample.subarray(0, n));
  left -= n;
}
const hash = digest.digest("hex");

const before = process.memoryUsage().rss;
const result = await store.putStream(hash, body, BYTES);
const after = process.memoryUsage().rss;
assert.equal(result, "created");
assert.equal(bucket.sawFullBuffer(), false);
assert.ok(bucket.peakChunk() <= CHUNK, `peak chunk ${bucket.peakChunk()}`);
assert.equal(await store.size(hash), BYTES);

const wrong = "0".repeat(64);
await assert.rejects(
  () => store.putStream(wrong, chunkStream(BYTES, 7), BYTES),
  /SHA-256 checksum/,
);
assert.equal(bucket.objects.has(`ink/${wrong}`), false);
assert.equal(await store.size(hash), BYTES);

console.log(
  `blob stream 50MiB result=${result} peakChunk=${bucket.peakChunk()} rssDelta=${after - before} mismatchStored=false`,
);

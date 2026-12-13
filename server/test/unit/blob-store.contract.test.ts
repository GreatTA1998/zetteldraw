import { createHash } from "node:crypto";
import { describe, expect, it } from "vitest";
import { mkdtemp } from "node:fs/promises";
import { tmpdir } from "node:os";
import path from "node:path";
import {
  MemoryBlobStore,
  MissingBlobError,
  R2BlobStore,
  type BlobStore,
  type R2BlobBucket,
} from "../../src/blob-store.js";
import { FileBlobStore } from "../../src/file-blob-store.js";
import { DEFAULT_BACKUP_BASE, DEFAULT_TIP_BASE, loadStoragePortfolio } from "../../src/storage-config.js";

async function contract(store: BlobStore) {
  const body = new TextEncoder().encode("zetteldraw-blob-contract-v1");
  const hash = createHash("sha256").update(body).digest("hex");
  expect(await store.has(hash)).toBe(false);
  expect(await store.put(hash, body)).toBe("created");
  expect(await store.has(hash)).toBe(true);
  expect(Buffer.from(await store.get(hash))).toEqual(Buffer.from(body));
  expect(await store.put(hash, body)).toBe("exists");
  const missing = "0".repeat(64);
  expect(await store.has(missing)).toBe(false);
  await expect(store.get(missing)).rejects.toBeInstanceOf(MissingBlobError);
}

describe("BlobStore contract", () => {
  it("MemoryBlobStore", async () => {
    await contract(new MemoryBlobStore());
  });

  it("FileBlobStore", async () => {
    const root = await mkdtemp(path.join(tmpdir(), "zd-blobs-"));
    await contract(new FileBlobStore(root));
  });

  it("R2BlobStore fake bucket", async () => {
    const objects = new Map<string, Uint8Array>();
    const bucket: R2BlobBucket = {
      async head(key) {
        return objects.has(key) ? { key } : null;
      },
      async get(key) {
        const body = objects.get(key);
        if (!body) return null;
        return {
          arrayBuffer: async () => body.buffer.slice(body.byteOffset, body.byteOffset + body.byteLength),
        };
      },
      async put(key, value) {
        objects.set(key, value.slice());
      },
    };
    await contract(new R2BlobStore(bucket));
  });
});

describe("storage portfolio SoT", () => {
  it("defaults tip/backup hosts", () => {
    const p = loadStoragePortfolio({ BLOB_STORE: "memory" });
    expect(p.tipBaseUrl).toBe(DEFAULT_TIP_BASE);
    expect(p.backupBaseUrl).toBe(DEFAULT_BACKUP_BASE);
    expect(p.ink.kind).toBe("memory");
  });

  it("r2-s3 from R2_*", () => {
    const p = loadStoragePortfolio({
      R2_ACCOUNT_ID: "acct",
      R2_ACCESS_KEY_ID: "key",
      R2_SECRET_ACCESS_KEY: "secret",
    });
    expect(p.ink).toMatchObject({ kind: "r2-s3", accountId: "acct", bucket: "zetteldraw-ink" });
  });

  it("worker-http from INK_*", () => {
    const p = loadStoragePortfolio({
      INK_WORKER_URL: "https://zetteldraw-ink.example/",
      INK_TOKEN: "tok",
    });
    expect(p.ink).toEqual({
      kind: "worker-http",
      baseUrl: "https://zetteldraw-ink.example",
      token: "tok",
    });
  });

  it("errors without INK_* or memory", () => {
    expect(() => loadStoragePortfolio({})).toThrow(/Ink blob backend unset/);
  });
});

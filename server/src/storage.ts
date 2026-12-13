import type { Config } from "./config.js";
import {
  MemoryBlobStore,
  MissingBlobError,
  WorkerHttpBlobStore,
  type BlobStore,
} from "./blob-store.js";
import { FileBlobStore } from "./file-blob-store.js";
import { S3BlobStore } from "./s3-blob-store.js";
import { loadStoragePortfolio } from "./storage-config.js";

export { inkKey, MissingBlobError } from "./blob-store.js";
export type { BlobStore } from "./blob-store.js";

/** Content-addressed ink blobs: key ink/<sha256>. Objects are immutable. */
export interface InkStorage {
  has(hash: string): Promise<boolean>;
  put(hash: string, bytes: Buffer): Promise<void>;
  get(hash: string): Promise<Buffer>;
  size?(hash: string): Promise<number>;
}

export function asSharedBlobStore(storage: InkStorage): import("@zetteldraw/sync").BlobStore {
  return {
    has: (hash) => storage.has(hash),
    get: (hash) => storage.get(hash),
    put: (hash, bytes) =>
      storage.put(hash, Buffer.isBuffer(bytes) ? bytes : Buffer.from(bytes.buffer, bytes.byteOffset, bytes.byteLength)),
    size: storage.size
      ? async (hash) => {
          try {
            return await storage.size!(hash);
          } catch (err) {
            if (err instanceof MissingBlobError || (err instanceof Error && /missing object/.test(err.message))) {
              return null;
            }
            throw err;
          }
        }
      : undefined,
  };
}

/** Adapts BlobStore (Uint8Array) to the Buffer-based InkStorage used by Fastify routes. */
export class BlobStoreInkAdapter implements InkStorage {
  constructor(private readonly store: BlobStore) {}

  async has(hash: string): Promise<boolean> {
    return this.store.has(hash);
  }

  async put(hash: string, bytes: Buffer): Promise<void> {
    await this.store.put(hash, new Uint8Array(bytes));
  }

  async get(hash: string): Promise<Buffer> {
    return Buffer.from(await this.store.get(hash));
  }

  async size(hash: string): Promise<number> {
    return this.store.size ? this.store.size(hash) : (await this.store.get(hash)).byteLength;
  }
}

/** @deprecated Prefer BlobStoreInkAdapter(WorkerHttpBlobStore). */
export class WorkerInkStorage extends BlobStoreInkAdapter {
  constructor(baseUrl: string, token: string) {
    super(WorkerHttpBlobStore.fromUrlToken(baseUrl, token));
  }

  static fromConfig(config: NonNullable<Config["inkWorker"]>): WorkerInkStorage {
    return new WorkerInkStorage(config.baseUrl, config.token);
  }
}

/** Portfolio SoT → InkStorage. Prefer direct R2 S3; Worker HTTP remains for dual-run. */
export function inkStorageFromConfig(config: Config): InkStorage {
  const portfolio = config.storage ?? loadStoragePortfolio();
  if (portfolio.ink.kind === "memory") {
    return new BlobStoreInkAdapter(new MemoryBlobStore());
  }
  if (portfolio.ink.kind === "dir") {
    return new BlobStoreInkAdapter(new FileBlobStore(portfolio.ink.root));
  }
  if (portfolio.ink.kind === "r2-s3") {
    return new BlobStoreInkAdapter(new S3BlobStore(portfolio.ink));
  }
  if (portfolio.ink.kind === "worker-http") {
    return new BlobStoreInkAdapter(
      WorkerHttpBlobStore.fromUrlToken(portfolio.ink.baseUrl, portfolio.ink.token),
    );
  }
  const _exhaustive: never = portfolio.ink;
  throw new Error(`unsupported ink backend: ${JSON.stringify(_exhaustive)}`);
}

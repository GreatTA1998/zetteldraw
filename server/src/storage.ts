import {
  CreateBucketCommand,
  GetObjectCommand,
  HeadBucketCommand,
  HeadObjectCommand,
  PutObjectCommand,
  S3Client,
  type S3ClientConfig,
} from "@aws-sdk/client-s3";
import type { Config } from "./config.js";
import {
  inkKey,
  MemoryBlobStore,
  WorkerHttpBlobStore,
  type BlobStore,
  MissingBlobError,
} from "./blob-store.js";
import { loadStoragePortfolio } from "./storage-config.js";

export { inkKey, MissingBlobError } from "./blob-store.js";
export type { BlobStore } from "./blob-store.js";

/** Content-addressed ink blobs: key ink/<sha256>. Objects are immutable. */
export interface InkStorage {
  has(hash: string): Promise<boolean>;
  put(hash: string, bytes: Buffer): Promise<void>;
  get(hash: string): Promise<Buffer>;
  /** Optional boot check (S3 creates the bucket; Worker is a no-op). */
  ensureBucket?(): Promise<void>;
}

/** Arbitrary objects by key (derived images such as thumb/<ink_hash>.png). */
export interface ObjectStore {
  hasObject(key: string): Promise<boolean>;
  putObject(key: string, bytes: Buffer, contentType: string): Promise<void>;
  /** null when the key does not exist. */
  getObject(key: string): Promise<Buffer | null>;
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
    try {
      return Buffer.from(await this.store.get(hash));
    } catch (err) {
      if (err instanceof MissingBlobError) {
        throw new Error(err.message);
      }
      throw err;
    }
  }

  async ensureBucket(): Promise<void> {
    // Provisioned out of band for Worker/R2/memory.
  }
}

/**
 * Client options that always carry the keys from config.
 * `credentials: undefined` selects the AWS default chain, which only reads
 * AWS_ACCESS_KEY_ID / AWS_SECRET_ACCESS_KEY and then throws
 * CredentialsProviderError. Render sets S3_ACCESS_KEY_ID / S3_SECRET_ACCESS_KEY.
 */
export function s3ClientOptions(config: Config["s3"]): S3ClientConfig {
  const accessKeyId = config.accessKeyId?.trim() ?? "";
  const secretAccessKey = config.secretAccessKey?.trim() ?? "";
  if (!accessKeyId || !secretAccessKey) {
    throw new Error(
      "S3 credentials are required. Set S3_ACCESS_KEY_ID and S3_SECRET_ACCESS_KEY, or S3_ACCESS_KEY and S3_SECRET_KEY.",
    );
  }
  const credentials = { accessKeyId, secretAccessKey };
  return {
    region: config.region,
    endpoint: config.endpoint,
    forcePathStyle: Boolean(config.endpoint),
    credentials: async () => credentials,
  };
}

function isNotFound(err: unknown): boolean {
  const status = (err as { $metadata?: { httpStatusCode?: number } }).$metadata?.httpStatusCode;
  const name = (err as Error).name;
  return status === 404 || name === "NotFound" || name === "NoSuchKey";
}

function isMissingBucket(err: unknown): boolean {
  if (!err || typeof err !== "object") {
    return false;
  }
  const e = err as { name?: string; Code?: string; code?: string; $metadata?: { httpStatusCode?: number } };
  const code = e.name || e.Code || e.code || "";
  if (code === "NotFound" || code === "NoSuchBucket") {
    return true;
  }
  return e.$metadata?.httpStatusCode === 404;
}

/** Supabase Fair Use / billing restriction — every Storage call returns 402. */
function isStorageRestricted(err: unknown): boolean {
  return (err as { $metadata?: { httpStatusCode?: number } })?.$metadata?.httpStatusCode === 402;
}

export class S3InkStorage implements InkStorage, ObjectStore {
  constructor(
    private readonly s3: S3Client,
    private readonly bucket: string,
  ) {}

  static fromConfig(config: Config["s3"]): S3InkStorage {
    return new S3InkStorage(new S3Client(s3ClientOptions(config)), config.bucket);
  }

  async ensureBucket(): Promise<void> {
    try {
      await this.s3.send(new HeadBucketCommand({ Bucket: this.bucket }));
    } catch (err) {
      // Bucket already exists; Fair Use 402 must not kill boot (Render exit 1 emails).
      if (isStorageRestricted(err)) {
        console.warn(`S3 HeadBucket ${this.bucket}: storage restricted (402); continuing without ensure`);
        return;
      }
      // A credential failure must not fall through to CreateBucket. That second
      // call is what left the process with an uncaught CredentialsProviderError.
      if (!isMissingBucket(err)) {
        throw err;
      }
      await this.s3.send(new CreateBucketCommand({ Bucket: this.bucket }));
    }
  }

  async has(hash: string): Promise<boolean> {
    return this.hasObject(inkKey(hash));
  }

  async hasObject(key: string): Promise<boolean> {
    try {
      await this.s3.send(new HeadObjectCommand({ Bucket: this.bucket, Key: key }));
      return true;
    } catch (err) {
      // Treat Fair Use 402 as missing so Prepare can re-upload from the live Boox.
      if (isNotFound(err) || isStorageRestricted(err)) {
        return false;
      }
      throw err;
    }
  }

  async putObject(key: string, bytes: Buffer, contentType: string): Promise<void> {
    await this.s3.send(new PutObjectCommand({ Bucket: this.bucket, Key: key, Body: bytes, ContentType: contentType }));
  }

  async getObject(key: string): Promise<Buffer | null> {
    try {
      const res = await this.s3.send(new GetObjectCommand({ Bucket: this.bucket, Key: key }));
      return res.Body ? Buffer.from(await res.Body.transformToByteArray()) : null;
    } catch (err) {
      if (isNotFound(err) || isStorageRestricted(err)) {
        return null;
      }
      throw err;
    }
  }

  async put(hash: string, bytes: Buffer): Promise<void> {
    if (await this.has(hash)) {
      return;
    }
    await this.s3.send(
      new PutObjectCommand({
        Bucket: this.bucket,
        Key: inkKey(hash),
        Body: bytes,
        ContentType: "application/octet-stream",
      }),
    );
  }

  async get(hash: string): Promise<Buffer> {
    const bytes = await this.getObject(inkKey(hash));
    if (!bytes) {
      throw new Error(`missing object ${inkKey(hash)}`);
    }
    return bytes;
  }
}

/** @deprecated Prefer BlobStoreInkAdapter(WorkerHttpBlobStore) — kept as named export for tests. */
export class WorkerInkStorage extends BlobStoreInkAdapter {
  constructor(baseUrl: string, token: string) {
    super(WorkerHttpBlobStore.fromUrlToken(baseUrl, token));
  }

  static fromConfig(config: NonNullable<Config["inkWorker"]>): WorkerInkStorage {
    return new WorkerInkStorage(config.baseUrl, config.token);
  }
}

/** Portfolio SoT → InkStorage. Worker HTTP when set; else legacy S3. */
export function inkStorageFromConfig(config: Config): InkStorage {
  const portfolio = config.storage ?? loadStoragePortfolio();
  if (portfolio.ink.kind === "memory") {
    return new BlobStoreInkAdapter(new MemoryBlobStore());
  }
  if (portfolio.ink.kind === "worker-http") {
    return new BlobStoreInkAdapter(
      WorkerHttpBlobStore.fromUrlToken(portfolio.ink.baseUrl, portfolio.ink.token),
    );
  }
  return S3InkStorage.fromConfig(config.s3);
}

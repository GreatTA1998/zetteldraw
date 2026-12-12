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

/** Content-addressed ink blobs: key ink/<sha256>. Objects are immutable. */
export interface InkStorage {
  has(hash: string): Promise<boolean>;
  put(hash: string, bytes: Buffer): Promise<void>;
  get(hash: string): Promise<Buffer>;
  /** Byte length without downloading the object. */
  size(hash: string): Promise<number>;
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

export function inkKey(hash: string): string {
  return `ink/${hash}`;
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

  async size(hash: string): Promise<number> {
    const res = await this.s3.send(new HeadObjectCommand({ Bucket: this.bucket, Key: inkKey(hash) }));
    if (res.ContentLength == null) {
      throw new Error(`missing length ${inkKey(hash)}`);
    }
    return res.ContentLength;
  }

  async get(hash: string): Promise<Buffer> {
    const bytes = await this.getObject(inkKey(hash));
    if (!bytes) {
      throw new Error(`missing object ${inkKey(hash)}`);
    }
    return bytes;
  }
}

/**
 * Private Cloudflare Worker door in front of R2 bucket {@code zetteldraw-ink}.
 * Same auth shape as tip/backup Workers: Bearer token, path /ink/<sha256>.
 */
export class WorkerInkStorage implements InkStorage {
  constructor(
    private readonly baseUrl: string,
    private readonly token: string,
  ) {}

  static fromConfig(config: NonNullable<Config["inkWorker"]>): WorkerInkStorage {
    return new WorkerInkStorage(config.baseUrl.replace(/\/$/, ""), config.token);
  }

  async ensureBucket(): Promise<void> {
    // Worker + R2 bucket are provisioned out of band.
  }

  private url(hash: string): string {
    return `${this.baseUrl}/ink/${hash}`;
  }

  private headers(extra?: HeadersInit): HeadersInit {
    return { authorization: `Bearer ${this.token}`, ...extra };
  }

  async has(hash: string): Promise<boolean> {
    const res = await fetch(this.url(hash), { method: "HEAD", headers: this.headers() });
    if (res.status === 404) {
      return false;
    }
    if (!res.ok) {
      throw new Error(`ink HEAD ${hash} -> ${res.status}`);
    }
    return true;
  }

  async put(hash: string, bytes: Buffer): Promise<void> {
    if (await this.has(hash)) {
      return;
    }
    const res = await fetch(this.url(hash), {
      method: "PUT",
      headers: this.headers({
        "content-type": "application/octet-stream",
        "content-length": String(bytes.length),
      }),
      body: new Uint8Array(bytes),
    });
    if (res.status === 201 || res.status === 204) {
      return;
    }
    throw new Error(`ink PUT ${hash} -> ${res.status}: ${await res.text()}`);
  }

  async size(hash: string): Promise<number> {
    const res = await fetch(this.url(hash), { method: "HEAD", headers: this.headers() });
    if (!res.ok) {
      throw new Error(`ink HEAD ${hash} -> ${res.status}`);
    }
    const n = Number(res.headers.get("content-length"));
    if (!Number.isFinite(n)) {
      throw new Error(`missing length ${inkKey(hash)}`);
    }
    return n;
  }

  async get(hash: string): Promise<Buffer> {
    const res = await fetch(this.url(hash), { method: "GET", headers: this.headers() });
    if (res.status === 404) {
      throw new Error(`missing object ${inkKey(hash)}`);
    }
    if (!res.ok) {
      throw new Error(`ink GET ${hash} -> ${res.status}`);
    }
    return Buffer.from(await res.arrayBuffer());
  }
}

/** Worker (R2) when INK_WORKER_URL is set; else S3 (Supabase). 402 on S3 → missing. */
export function inkStorageFromConfig(config: Config): InkStorage {
  if (config.inkWorker) {
    return WorkerInkStorage.fromConfig(config.inkWorker);
  }
  return S3InkStorage.fromConfig(config.s3);
}

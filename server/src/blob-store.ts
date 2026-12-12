/**
 * Content-addressed ink: key ink/<sha256>. Consumers use BlobStore — not raw S3/R2.
 */

export const SHA256 = /^[0-9a-f]{64}$/;
export const MAX_BLOB_BYTES = 256 * 1024 * 1024;

export function inkKey(hash: string): string {
  return `ink/${hash}`;
}

export class MissingBlobError extends Error {
  constructor(hash: string) {
    super(`missing object ${inkKey(hash)}`);
    this.name = "MissingBlobError";
  }
}

export type PutResult = "created" | "exists";

export interface BlobStore {
  has(hash: string): Promise<boolean>;
  put(hash: string, bytes: Uint8Array): Promise<PutResult>;
  get(hash: string): Promise<Uint8Array>;
  size?(hash: string): Promise<number>;
}

export class MemoryBlobStore implements BlobStore {
  readonly map = new Map<string, Uint8Array>();

  async has(hash: string): Promise<boolean> {
    return this.map.has(hash);
  }

  async put(hash: string, bytes: Uint8Array): Promise<PutResult> {
    assertHash(hash);
    assertSize(bytes);
    if (this.map.has(hash)) return "exists";
    this.map.set(hash, bytes.slice());
    return "created";
  }

  async get(hash: string): Promise<Uint8Array> {
    const b = this.map.get(hash);
    if (!b) throw new MissingBlobError(hash);
    return b;
  }

  async size(hash: string): Promise<number> {
    const b = this.map.get(hash);
    if (!b) throw new MissingBlobError(hash);
    return b.byteLength;
  }
}

/** HTTP door to workers/ink (Render path). */
export class WorkerHttpBlobStore implements BlobStore {
  constructor(
    private readonly baseUrl: string,
    private readonly token: string,
  ) {}

  static fromUrlToken(baseUrl: string, token: string): WorkerHttpBlobStore {
    return new WorkerHttpBlobStore(baseUrl.replace(/\/$/, ""), token);
  }

  private url(hash: string): string {
    return `${this.baseUrl}/ink/${hash}`;
  }

  private headers(extra?: HeadersInit): HeadersInit {
    return { authorization: `Bearer ${this.token}`, ...extra };
  }

  async has(hash: string): Promise<boolean> {
    assertHash(hash);
    const res = await fetch(this.url(hash), { method: "HEAD", headers: this.headers() });
    if (res.status === 404) return false;
    if (!res.ok) throw new Error(`ink HEAD ${hash} -> ${res.status}`);
    return true;
  }

  async put(hash: string, bytes: Uint8Array): Promise<PutResult> {
    assertHash(hash);
    assertSize(bytes);
    if (await this.has(hash)) return "exists";
    const res = await fetch(this.url(hash), {
      method: "PUT",
      headers: this.headers({
        "content-type": "application/octet-stream",
        "content-length": String(bytes.byteLength),
      }),
      body: new Uint8Array(bytes),
    });
    if (res.status === 201) return "created";
    if (res.status === 204) return "exists";
    throw new Error(`ink PUT ${hash} -> ${res.status}: ${await res.text()}`);
  }

  async get(hash: string): Promise<Uint8Array> {
    assertHash(hash);
    const res = await fetch(this.url(hash), { method: "GET", headers: this.headers() });
    if (res.status === 404) throw new MissingBlobError(hash);
    if (!res.ok) throw new Error(`ink GET ${hash} -> ${res.status}`);
    return new Uint8Array(await res.arrayBuffer());
  }

  async size(hash: string): Promise<number> {
    assertHash(hash);
    const res = await fetch(this.url(hash), { method: "HEAD", headers: this.headers() });
    if (res.status === 404) throw new MissingBlobError(hash);
    if (!res.ok) throw new Error(`ink HEAD ${hash} -> ${res.status}`);
    const len = Number(res.headers.get("content-length"));
    if (Number.isFinite(len) && len >= 0) return len;
    return (await this.get(hash)).byteLength;
  }
}

/** Minimal R2 surface (Workers binding or test fake). */
export interface R2BlobBucket {
  head(key: string): Promise<unknown | null>;
  get(key: string): Promise<{ arrayBuffer(): Promise<ArrayBuffer> } | null>;
  put(
    key: string,
    value: Uint8Array,
    options?: { sha256?: string; httpMetadata?: { contentType?: string } },
  ): Promise<unknown>;
}

export class R2BlobStore implements BlobStore {
  constructor(private readonly bucket: R2BlobBucket) {}

  async has(hash: string): Promise<boolean> {
    assertHash(hash);
    return (await this.bucket.head(inkKey(hash))) != null;
  }

  async put(hash: string, bytes: Uint8Array): Promise<PutResult> {
    assertHash(hash);
    assertSize(bytes);
    if (await this.has(hash)) return "exists";
    await this.bucket.put(inkKey(hash), bytes, {
      sha256: hash,
      httpMetadata: { contentType: "application/octet-stream" },
    });
    return "created";
  }

  async get(hash: string): Promise<Uint8Array> {
    assertHash(hash);
    const obj = await this.bucket.get(inkKey(hash));
    if (!obj) throw new MissingBlobError(hash);
    return new Uint8Array(await obj.arrayBuffer());
  }

  async size(hash: string): Promise<number> {
    assertHash(hash);
    const head = (await this.bucket.head(inkKey(hash))) as { size?: number } | null;
    if (!head) throw new MissingBlobError(hash);
    if (typeof head.size === "number") return head.size;
    return (await this.get(hash)).byteLength;
  }
}

function assertHash(hash: string): void {
  if (!SHA256.test(hash)) throw new Error("bad hash");
}

function assertSize(bytes: Uint8Array): void {
  if (bytes.byteLength < 1 || bytes.byteLength > MAX_BLOB_BYTES) throw new Error("bad size");
}

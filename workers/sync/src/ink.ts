const SHA256 = /^[0-9a-f]{64}$/;
const MAX_BYTES = 256 * 1024 * 1024;

export type PutResult = "created" | "exists";

/** Matches server BlobStore (put returns created|exists). */
export interface InkStore {
  has(hash: string): Promise<boolean>;
  put(hash: string, bytes: Uint8Array): Promise<PutResult>;
  get(hash: string): Promise<Uint8Array>;
}

/** Content-addressed R2 door: key ink/<sha256>, create-or-idempotent. */
export class R2InkStore implements InkStore {
  constructor(private readonly bucket: R2Bucket) {}

  private key(hash: string): string {
    return `ink/${hash}`;
  }

  async has(hash: string): Promise<boolean> {
    return (await this.bucket.head(this.key(hash))) != null;
  }

  async put(hash: string, bytes: Uint8Array): Promise<PutResult> {
    if (!SHA256.test(hash)) throw new Error("bad hash");
    if (bytes.byteLength < 1 || bytes.byteLength > MAX_BYTES) throw new Error("bad size");
    if (await this.has(hash)) return "exists";
    await this.bucket.put(this.key(hash), bytes, {
      sha256: hash,
      httpMetadata: { contentType: "application/octet-stream" },
    });
    return "created";
  }

  async get(hash: string): Promise<Uint8Array> {
    const obj = await this.bucket.get(this.key(hash));
    if (!obj) throw new Error(`missing ${this.key(hash)}`);
    return new Uint8Array(await obj.arrayBuffer());
  }
}

export async function sha256Hex(bytes: Uint8Array): Promise<string> {
  const dig = await crypto.subtle.digest("SHA-256", bytes);
  return [...new Uint8Array(dig)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

export { SHA256, MAX_BYTES };

/** Same contract as server/src/blob-store.ts (R2 binding path). */
export type PutResult = "created" | "exists";

export interface BlobStore {
  has(hash: string): Promise<boolean>;
  put(hash: string, bytes: Uint8Array): Promise<PutResult>;
  get(hash: string): Promise<Uint8Array>;
}

export function inkKey(hash: string): string {
  return `ink/${hash}`;
}

const SHA256 = /^[0-9a-f]{64}$/;
const MAX_BYTES = 256 * 1024 * 1024;

export class R2BlobStore implements BlobStore {
  constructor(private readonly bucket: R2Bucket) {}

  async has(hash: string): Promise<boolean> {
    return (await this.bucket.head(inkKey(hash))) != null;
  }

  async put(hash: string, bytes: Uint8Array): Promise<PutResult> {
    if (!SHA256.test(hash)) throw new Error("bad hash");
    if (bytes.byteLength < 1 || bytes.byteLength > MAX_BYTES) throw new Error("bad size");
    if (await this.has(hash)) return "exists";
    await this.bucket.put(inkKey(hash), bytes, {
      sha256: hash,
      httpMetadata: { contentType: "application/octet-stream" },
    });
    return "created";
  }

  async get(hash: string): Promise<Uint8Array> {
    const obj = await this.bucket.get(inkKey(hash));
    if (!obj) throw new Error(`missing ${inkKey(hash)}`);
    return new Uint8Array(await obj.arrayBuffer());
  }
}

export async function sha256Hex(bytes: Uint8Array): Promise<string> {
  const dig = await crypto.subtle.digest("SHA-256", bytes);
  return [...new Uint8Array(dig)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

export { SHA256, MAX_BYTES };

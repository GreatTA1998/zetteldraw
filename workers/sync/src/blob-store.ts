/** Same contract as server/src/blob-store.ts (R2 binding path). */
export type PutResult = "created" | "exists";

export interface BlobStore {
  has(hash: string): Promise<boolean>;
  put(hash: string, bytes: Uint8Array): Promise<PutResult>;
  get(hash: string): Promise<Uint8Array>;
  /** Byte length from R2 HEAD. Null when the hash is absent. */
  size(hash: string): Promise<number | null>;
  /** Single-list presence index (1 R2 subrequest for up to 1,000 blobs). */
  listHashes(): Promise<Set<string>>;
  /** Stream the object body. Null when the hash is absent. */
  open(hash: string): Promise<{ body: ReadableStream; size: number } | null>;
  /** Store a known-length body. R2 checks sha256 and rejects a mismatch without keeping the object. */
  putStream(hash: string, body: ReadableStream, bytes: number): Promise<PutResult>;
}

export function inkKey(hash: string): string {
  return `ink/${hash}`;
}

const SHA256 = /^[0-9a-f]{64}$/;
const MAX_BYTES = 256 * 1024 * 1024;

export class R2BlobStore implements BlobStore {
  private readonly bucket: R2Bucket;

  constructor(bucket: R2Bucket) {
    this.bucket = bucket;
  }

  async has(hash: string): Promise<boolean> {
    return (await this.bucket.head(inkKey(hash))) != null;
  }

  async putJoined(hash: string, head: Uint8Array, tail: Uint8Array): Promise<PutResult> {
    if (!SHA256.test(hash)) throw new Error("bad hash");
    const bytes = head.byteLength + tail.byteLength;
    if (bytes < 1 || bytes > MAX_BYTES) throw new Error("bad size");
    if (await this.has(hash)) return "exists";
    const fixed = new FixedLengthStream(bytes);
    const writer = fixed.writable.getWriter();
    const writing = (async () => {
      await writer.write(head);
      await writer.write(tail);
      await writer.close();
    })();
    await this.bucket.put(inkKey(hash), fixed.readable, {
      sha256: hash,
      httpMetadata: { contentType: "application/octet-stream" },
    });
    await writing;
    return "created";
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

  async size(hash: string): Promise<number | null> {
    const head = await this.bucket.head(inkKey(hash));
    return head ? head.size : null;
  }

  async listHashes(): Promise<Set<string>> {
    const out = new Set<string>();
    let cursor: string | undefined;
    for (;;) {
      const page = await this.bucket.list({ prefix: "ink/", limit: 1000, cursor });
      for (const obj of page.objects) {
        if (obj.key.startsWith("ink/")) out.add(obj.key.slice(4));
      }
      if (!page.truncated || !page.cursor) break;
      cursor = page.cursor;
    }
    return out;
  }

  async open(hash: string): Promise<{ body: ReadableStream; size: number } | null> {
    const obj = await this.bucket.get(inkKey(hash));
    if (!obj) return null;
    return { body: obj.body, size: obj.size };
  }

  async putStream(hash: string, body: ReadableStream, bytes: number): Promise<PutResult> {
    if (!SHA256.test(hash)) throw new Error("bad hash");
    if (bytes < 1 || bytes > MAX_BYTES) throw new Error("bad size");
    const existed = await this.has(hash);
    await this.bucket.put(inkKey(hash), body, {
      sha256: hash,
      httpMetadata: { contentType: "application/octet-stream" },
    });
    return existed ? "exists" : "created";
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

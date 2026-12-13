/**
 * Direct R2 S3 API. Path-style: https://<account>.r2.cloudflarestorage.com/<bucket>/ink/<sha256>.
 * Create-only: HEAD, then PUT. Same hash is left untouched.
 */
import { createHash, createHmac } from "node:crypto";
import {
  inkKey,
  MissingBlobError,
  SHA256,
  type BlobStore,
  type PutResult,
} from "./blob-store.js";

const EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

export interface R2S3Config {
  accountId: string;
  accessKeyId: string;
  secretAccessKey: string;
  bucket: string;
  sessionToken?: string;
}

export class S3BlobStore implements BlobStore {
  constructor(private readonly cfg: R2S3Config) {}

  async has(hash: string): Promise<boolean> {
    const res = await this.signed("HEAD", hash);
    if (res.status === 404) return false;
    if (!res.ok) throw new Error(`r2 HEAD ${hash} -> ${res.status}`);
    return true;
  }

  async put(hash: string, bytes: Uint8Array): Promise<PutResult> {
    if (await this.has(hash)) return "exists";
    const res = await this.signed("PUT", hash, bytes);
    if (res.status === 200 || res.status === 201) return "created";
    throw new Error(`r2 PUT ${hash} -> ${res.status}: ${await res.text()}`);
  }

  async get(hash: string): Promise<Uint8Array> {
    const res = await this.signed("GET", hash);
    if (res.status === 404) throw new MissingBlobError(hash);
    if (!res.ok) throw new Error(`r2 GET ${hash} -> ${res.status}`);
    return new Uint8Array(await res.arrayBuffer());
  }

  async size(hash: string): Promise<number> {
    const res = await this.signed("HEAD", hash);
    if (res.status === 404) throw new MissingBlobError(hash);
    if (!res.ok) throw new Error(`r2 HEAD ${hash} -> ${res.status}`);
    const len = Number(res.headers.get("content-length"));
    if (Number.isFinite(len) && len >= 0) return len;
    return (await this.get(hash)).byteLength;
  }

  private signed(method: string, hash: string, body?: Uint8Array): Promise<Response> {
    if (!SHA256.test(hash)) throw new Error("bad hash");
    const key = inkKey(hash);
    const host = `${this.cfg.accountId}.r2.cloudflarestorage.com`;
    const url = `https://${host}/${this.cfg.bucket}/${key}`;
    const now = new Date();
    const amzDate = now.toISOString().replace(/[-:]/g, "").replace(/\.\d+Z$/, "Z");
    const date = amzDate.slice(0, 8);
    const payloadHash = body ? createHash("sha256").update(body).digest("hex") : EMPTY_SHA256;
    const headers: Record<string, string> = {
      host,
      "x-amz-content-sha256": payloadHash,
      "x-amz-date": amzDate,
    };
    if (this.cfg.sessionToken) headers["x-amz-security-token"] = this.cfg.sessionToken;
    if (body) headers["content-type"] = "application/octet-stream";
    const signedHeaders = Object.keys(headers).sort().join(";");
    const canonicalHeaders = Object.keys(headers)
      .sort()
      .map((k) => `${k}:${headers[k]}\n`)
      .join("");
    const canonical = [method, `/${this.cfg.bucket}/${key}`, "", canonicalHeaders, signedHeaders, payloadHash].join("\n");
    const scope = `${date}/auto/s3/aws4_request`;
    const stringToSign = ["AWS4-HMAC-SHA256", amzDate, scope, createHash("sha256").update(canonical).digest("hex")].join("\n");
    const signingKey = hmac(
      hmac(hmac(hmac(`AWS4${this.cfg.secretAccessKey}`, date), "auto"), "s3"),
      "aws4_request",
    );
    const signature = createHmac("sha256", signingKey).update(stringToSign).digest("hex");
    headers.authorization = `AWS4-HMAC-SHA256 Credential=${this.cfg.accessKeyId}/${scope}, SignedHeaders=${signedHeaders}, Signature=${signature}`;
    return fetch(url, { method, headers, body: body ? Buffer.from(body) : undefined });
  }
}

function hmac(key: string | Buffer, data: string): Buffer {
  return createHmac("sha256", key).update(data).digest();
}

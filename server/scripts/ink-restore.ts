/**
 * Additive restore of the two Scratchpad blobs. Default is a dry run: hash each
 * store backup and print the action. A PUT happens only with --execute and
 * ELTON_APPROVED_INK_RESTORE=yes.
 * Existing objects are never overwritten or deleted. A source is used only when
 * sha256(bytes) equals the hash in the file name.
 *
 *   npx tsx scripts/ink-restore.ts --heads-dir <dir>
 *
 * Heads are read from <dir>/<hash>.zdl. R2 writes, when approved, use
 * R2_ACCOUNT_ID, R2_ACCESS_KEY_ID, R2_SECRET_ACCESS_KEY, and R2_BUCKET
 * (default zetteldraw-ink) on the default endpoint
 * https://<account>.r2.cloudflarestorage.com.
 */
import { createHash, createHmac } from "node:crypto";
import { readFileSync } from "node:fs";

const HEADS = [
  "7bfe058fd8fbaaf82148cb2e065bbd25b7a5d20c29463da60cf18137fcfbb7d5",
  "8d7e4c4ea5f5d2dda4befa5d81f0b5446715322809ccdccb6fcaa4ccfa70832a",
];
const EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

function arg(name: string): string | undefined {
  const i = process.argv.indexOf(name);
  return i >= 0 ? process.argv[i + 1] : undefined;
}

function digest(bytes: Uint8Array): string {
  return createHash("sha256").update(bytes).digest("hex");
}

function hmac(key: string | Buffer, data: string): Buffer {
  return createHmac("sha256", key).update(data).digest();
}

type R2 = {
  accountId: string;
  accessKeyId: string;
  secretAccessKey: string;
  bucket: string;
};

function r2FromEnv(): R2 | null {
  const accountId = process.env.R2_ACCOUNT_ID?.trim();
  const accessKeyId = process.env.R2_ACCESS_KEY_ID?.trim();
  const secretAccessKey = process.env.R2_SECRET_ACCESS_KEY?.trim();
  if (!accountId && !accessKeyId && !secretAccessKey) return null;
  if (!accountId || !accessKeyId || !secretAccessKey) {
    throw new Error("R2_ACCOUNT_ID, R2_ACCESS_KEY_ID, and R2_SECRET_ACCESS_KEY must be set together");
  }
  return {
    accountId,
    accessKeyId,
    secretAccessKey,
    bucket: process.env.R2_BUCKET?.trim() || "zetteldraw-ink",
  };
}

async function signed(
  r2: R2,
  method: string,
  hash: string,
  body?: Uint8Array,
  extra?: Record<string, string>,
): Promise<Response> {
  const key = `ink/${hash}`;
  const host = `${r2.accountId}.r2.cloudflarestorage.com`;
  const url = `https://${host}/${r2.bucket}/${key}`;
  const now = new Date();
  const amzDate = now.toISOString().replace(/[-:]/g, "").replace(/\.\d+Z$/, "Z");
  const date = amzDate.slice(0, 8);
  const payloadHash = body ? digest(body) : EMPTY_SHA256;
  const headers: Record<string, string> = {
    host,
    "x-amz-content-sha256": payloadHash,
    "x-amz-date": amzDate,
    ...extra,
  };
  if (body) headers["content-type"] = "application/octet-stream";
  const signedHeaders = Object.keys(headers).sort().join(";");
  const canonicalHeaders = Object.keys(headers)
    .sort()
    .map((k) => `${k}:${headers[k]}\n`)
    .join("");
  const canonical = [method, `/${r2.bucket}/${key}`, "", canonicalHeaders, signedHeaders, payloadHash].join("\n");
  const scope = `${date}/auto/s3/aws4_request`;
  const stringToSign = ["AWS4-HMAC-SHA256", amzDate, scope, createHash("sha256").update(canonical).digest("hex")].join("\n");
  const signingKey = hmac(hmac(hmac(hmac(`AWS4${r2.secretAccessKey}`, date), "auto"), "s3"), "aws4_request");
  const signature = createHmac("sha256", signingKey).update(stringToSign).digest("hex");
  headers.authorization = `AWS4-HMAC-SHA256 Credential=${r2.accessKeyId}/${scope}, SignedHeaders=${signedHeaders}, Signature=${signature}`;
  return fetch(url, { method, headers, body: body ? Buffer.from(body) : undefined });
}

async function existingDigest(r2: R2, hash: string): Promise<string | null> {
  const head = await signed(r2, "HEAD", hash);
  if (head.status === 404) return null;
  if (!head.ok) throw new Error(`r2 HEAD ${hash} -> ${head.status}`);
  const got = await signed(r2, "GET", hash);
  if (!got.ok) throw new Error(`r2 GET ${hash} -> ${got.status}`);
  return digest(new Uint8Array(await got.arrayBuffer()));
}

async function putIfAbsent(r2: R2, hash: string, bytes: Uint8Array): Promise<"created" | "exists"> {
  const already = await existingDigest(r2, hash);
  if (already !== null) {
    if (already !== hash) throw new Error(`refusing to overwrite ${hash}: existing object sha256 is ${already}`);
    return "exists";
  }
  const put = await signed(r2, "PUT", hash, bytes, { "if-none-match": "*" });
  if (put.status === 412) {
    const raced = await existingDigest(r2, hash);
    if (raced !== hash) throw new Error(`refusing to overwrite ${hash} after a concurrent create`);
    return "exists";
  }
  if (put.status !== 200 && put.status !== 201) throw new Error(`r2 PUT ${hash} -> ${put.status}: ${await put.text()}`);
  const stored = await existingDigest(r2, hash);
  if (stored !== hash) throw new Error(`read-back sha256 mismatch for ${hash}`);
  return "created";
}

const headsDir = arg("--heads-dir");
const execute = process.argv.includes("--execute");
if (!headsDir) {
  console.error("usage: npx tsx scripts/ink-restore.ts --heads-dir <dir> [--execute]");
  process.exit(2);
}
if (execute && process.env.ELTON_APPROVED_INK_RESTORE !== "yes") {
  console.error("refusing write: set ELTON_APPROVED_INK_RESTORE=yes only after Elton approves");
  process.exit(2);
}

const r2 = r2FromEnv();
if (execute && !r2) {
  console.error("refusing write: R2 keys are required");
  process.exit(2);
}

let bad = 0;
for (const hash of HEADS) {
  const bytes = new Uint8Array(readFileSync(`${headsDir}/${hash}.zdl`));
  const got = digest(bytes);
  if (got !== hash) {
    console.error(`mismatch ${hash} from store backup: sha256 ${got}`);
    bad++;
    continue;
  }
  if (!execute) {
    console.log(`dry-run ${hash} source store backup bytes ${bytes.byteLength} sha256 match`);
    continue;
  }
  const result = await putIfAbsent(r2!, hash, bytes);
  console.log(`${result} ${hash} source store backup bytes ${bytes.byteLength}`);
}

console.log(`${execute ? "execute" : "dry-run"} heads ${HEADS.length} bad ${bad}`);
if (bad) process.exit(1);

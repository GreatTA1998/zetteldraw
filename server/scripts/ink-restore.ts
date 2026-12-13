/**
 * Additive ink restore. Default is a dry run: hash each source and print the action.
 * A PUT happens only with --execute and ELTON_APPROVED_INK_RESTORE=yes.
 * Existing objects are never overwritten or deleted. A source is used only when
 * sha256(bytes) equals the hash in the file name or list.
 *
 *   npx tsx scripts/ink-restore.ts --heads-dir <dir> --supabase-hashes <file>
 *
 * Heads are read from <dir>/<hash>.zdl. Supabase objects are read from
 * storage bucket zetteldraw-ink, key ink/<hash>, and only when SUPABASE_URL and
 * SUPABASE_SERVICE_ROLE_KEY are set. R2 writes, when approved, use R2_ACCOUNT_ID,
 * R2_ACCESS_KEY_ID, R2_SECRET_ACCESS_KEY, and R2_BUCKET (default zetteldraw-ink)
 * on the default endpoint https://<account>.r2.cloudflarestorage.com.
 */
import { createHash, createHmac } from "node:crypto";
import { readFileSync } from "node:fs";

const SHA256 = /^[0-9a-f]{64}$/;
const HEADS = [
  "7bfe058fd8fbaaf82148cb2e065bbd25b7a5d20c29463da60cf18137fcfbb7d5",
  "8d7e4c4ea5f5d2dda4befa5d81f0b5446715322809ccdccb6fcaa4ccfa70832a",
];
const EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

function arg(name: string): string | undefined {
  const i = process.argv.indexOf(name);
  return i >= 0 ? process.argv[i + 1] : undefined;
}

function hashesFrom(path: string): string[] {
  const hashes = readFileSync(path, "utf8")
    .split(/\r?\n/)
    .map((line) => line.trim().toLowerCase())
    .filter(Boolean);
  for (const hash of hashes) {
    if (!SHA256.test(hash)) throw new Error(`not a sha256: ${hash}`);
  }
  return hashes;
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

async function readSupabase(hash: string): Promise<Uint8Array> {
  const base = process.env.SUPABASE_URL?.trim().replace(/\/$/, "");
  const key = process.env.SUPABASE_SERVICE_ROLE_KEY?.trim();
  if (!base || !key) throw new Error("SUPABASE_URL and SUPABASE_SERVICE_ROLE_KEY are required to read Supabase Storage");
  const res = await fetch(`${base}/storage/v1/object/zetteldraw-ink/ink/${hash}`, {
    headers: { authorization: `Bearer ${key}`, apikey: key },
  });
  if (!res.ok) throw new Error(`supabase GET ${hash} -> ${res.status}`);
  return new Uint8Array(await res.arrayBuffer());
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
const supabaseList = arg("--supabase-hashes");
const execute = process.argv.includes("--execute");
if (!headsDir || !supabaseList) {
  console.error("usage: npx tsx scripts/ink-restore.ts --heads-dir <dir> --supabase-hashes <file> [--execute]");
  process.exit(2);
}
if (execute && process.env.ELTON_APPROVED_INK_RESTORE !== "yes") {
  console.error("refusing write: set ELTON_APPROVED_INK_RESTORE=yes only after Elton approves");
  process.exit(2);
}

const supabaseHashes = hashesFrom(supabaseList);
const r2 = r2FromEnv();
if (execute && !r2) {
  console.error("refusing write: R2 keys are required");
  process.exit(2);
}

let bad = 0;
async function accept(hash: string, bytes: Uint8Array, source: string): Promise<void> {
  const got = digest(bytes);
  if (got !== hash) {
    console.error(`mismatch ${hash} from ${source}: sha256 ${got}`);
    bad++;
    return;
  }
  if (!execute) {
    console.log(`dry-run ${hash} source ${source} bytes ${bytes.byteLength} sha256 match`);
    return;
  }
  const result = await putIfAbsent(r2!, hash, bytes);
  console.log(`${result} ${hash} source ${source} bytes ${bytes.byteLength}`);
}

for (const hash of HEADS) {
  const bytes = new Uint8Array(readFileSync(`${headsDir}/${hash}.zdl`));
  await accept(hash, bytes, "store backup");
}

const canReadSupabase = Boolean(process.env.SUPABASE_URL?.trim() && process.env.SUPABASE_SERVICE_ROLE_KEY?.trim());
if (!canReadSupabase) {
  console.log(`supabase hashes ${supabaseHashes.length}: not read, SUPABASE_URL or SUPABASE_SERVICE_ROLE_KEY unset`);
  if (execute) {
    console.error("refusing write: Supabase read credentials are required for the 156 objects");
    process.exit(2);
  }
} else {
  for (const hash of supabaseHashes) {
    try {
      await accept(hash, await readSupabase(hash), "supabase");
    } catch (err) {
      console.error(`miss ${hash} ${err instanceof Error ? err.message : err}`);
      bad++;
    }
  }
}

console.log(`${execute ? "execute" : "dry-run"} heads ${HEADS.length} supabase ${supabaseHashes.length} bad ${bad}`);
if (bad) process.exit(1);

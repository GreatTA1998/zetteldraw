/**
 * Cutover gate from a JSON hash list. No database.
 * GET each hash through this process's blob client and require sha256(bytes) to match.
 * Exit 1 on a miss or a mismatch. A recorded size is printed when it differs; it is not the pass rule.
 *
 * Cutover input is the serving list: live primary notebook log heads, undo
 * pointers, and any live board hash that no live primary log covers. The
 * reference export of every Postgres hash is not the cutover list.
 *
 *   npx tsx scripts/ink-gate.ts /path/to/ink-gate-serving.json
 *   INK_GATE_LIST=/path/to/ink-gate-serving.json npx tsx scripts/ink-gate.ts
 */
import { readFileSync } from "node:fs";
import { createHash } from "node:crypto";
import type { Config } from "../src/config.js";
import { inkStorageFromConfig } from "../src/storage.js";
import { loadStoragePortfolio } from "../src/storage-config.js";

type Entry = { hash: string; expected: string; size: number | null };

function entriesFrom(raw: unknown): Entry[] {
  const rows = Array.isArray(raw) ? raw : raw && typeof raw === "object" && "hashes" in raw ? (raw as { hashes: unknown }).hashes : null;
  if (!Array.isArray(rows) || rows.length === 0) {
    throw new Error("list file must be a non-empty array, or an object with a hashes array");
  }
  return rows.map((row, i) => {
    const hash = typeof row === "string" ? row : row && typeof row === "object" ? String((row as { hash?: unknown }).hash ?? "") : "";
    const expectedRaw =
      typeof row === "string"
        ? row
        : row && typeof row === "object"
          ? String((row as { expected_sha256?: unknown }).expected_sha256 ?? hash)
          : "";
    const hashNorm = hash.trim().toLowerCase();
    const expected = expectedRaw.trim().toLowerCase();
    if (!/^[0-9a-f]{64}$/.test(hashNorm) || !/^[0-9a-f]{64}$/.test(expected)) {
      throw new Error(`entry ${i} is not a 64-hex hash`);
    }
    const size = row && typeof row === "object" && typeof (row as { size?: unknown }).size === "number" ? (row as { size: number }).size : null;
    return { hash: hashNorm, expected, size };
  });
}

const listPath = process.argv[2] || process.env.INK_GATE_LIST;
if (!listPath) {
  console.error("usage: npx tsx scripts/ink-gate.ts <ink-gate-serving.json>");
  process.exit(2);
}

const parsed = JSON.parse(readFileSync(listPath, "utf8"));
if (parsed && typeof parsed === "object" && !Array.isArray(parsed) && "hash_count" in parsed && !("gate" in parsed)) {
  console.error("refusing the reference export: cutover checks the serving list, gate serving");
  process.exit(2);
}
const entries = entriesFrom(parsed);
const storage = inkStorageFromConfig({ storage: loadStoragePortfolio() } as Config);
let bad = 0;
let sizeNotes = 0;
for (const entry of entries) {
  try {
    const bytes = await storage.get(entry.hash);
    const digest = createHash("sha256").update(bytes).digest("hex");
    if (digest !== entry.expected) {
      console.error(`mismatch ${entry.hash} expected ${entry.expected} got ${digest}`);
      bad++;
    } else if (entry.size != null && bytes.byteLength !== entry.size) {
      console.error(`size ${entry.hash} recorded ${entry.size} got ${bytes.byteLength}`);
      sizeNotes++;
    }
  } catch (err) {
    console.error(`miss ${entry.hash} ${err instanceof Error ? err.message : err}`);
    bad++;
  }
}
console.log(`checked ${entries.length} hashes, bad ${bad}, size notes ${sizeNotes}`);
if (bad) process.exit(1);

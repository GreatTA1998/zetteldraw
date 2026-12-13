import { createHash } from "node:crypto";
import { readFileSync } from "node:fs";
import { readSliceIndex, replayZdl } from "../src/zdl.ts";

export const testdata = new URL("../testdata/", import.meta.url);

export interface LogBytes {
  deletePage: string;
  reorderPage: string;
  reorderFinalIndex: number;
  movePage: string;
  moveBefore: string;
  files: Record<string, { bytes: number; sha256: string }>;
  /** Replay of each fixture: live page ids, surviving strokes, sha256 of the replay re-encoded compact. */
  replay: Record<string, { pages: string[]; strokes: number; compactSha256: string }>;
  place: {
    notebooks: Array<{ name: string; parent: string | null; position: string }>;
    notebook: string;
    parent: string | null;
    before: string | null;
    expectParent: Record<string, string | null>;
    expectPosition: Record<string, string>;
  };
}

export function loadManifest(): LogBytes {
  return JSON.parse(readFileSync(new URL("log-bytes.json", testdata), "utf8")) as LogBytes;
}

export function loadLog(name: string): Uint8Array {
  return new Uint8Array(readFileSync(new URL(name, testdata)));
}

export function sha256(bytes: Uint8Array): string {
  return createHash("sha256").update(bytes).digest("hex");
}

export function assertFixture(name: string, manifest: LogBytes): Uint8Array {
  const bytes = loadLog(name);
  const expect = manifest.files[name];
  if (!expect) throw new Error("missing fixture " + name);
  if (bytes.byteLength !== expect.bytes || sha256(bytes) !== expect.sha256) {
    throw new Error(name + " does not match its sha256");
  }
  return bytes;
}

function geom(points: Array<{ x: number; y: number; t: number }>, widths: number[]): string {
  return points.map((p, i) => `${p.x},${p.y},${p.t},${widths[i]}`).join(";");
}

function tearIds(bytes: Uint8Array, prefix: number): string[] {
  if (bytes.byteLength <= prefix) return [];
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  let o = prefix;
  if (view.getUint8(o) !== 4) return [];
  o += 5;
  o += 5;
  const n = view.getInt32(o);
  o += 4;
  const ids: string[] = [];
  for (let i = 0; i < n; i++) {
    const len = view.getUint16(o);
    o += 2;
    ids.push(new TextDecoder().decode(bytes.subarray(o, o + len)));
    o += len;
  }
  return ids;
}

/** Minted split ids are random. Rewrite them onto the fixture ids for the same piece, then the bytes must match. */
export function alignMinted(actual: Uint8Array, expected: Uint8Array, inputs: Uint8Array[]): Uint8Array {
  const known = new Set<string>();
  for (const input of inputs) {
    for (const slice of readSliceIndex(input)) known.add(slice.id);
    for (const stroke of replayZdl(input).strokes) known.add(stroke.id);
  }
  const rename = new Map<string, string>();
  const expectIds = new Map<string, string>();
  for (const stroke of replayZdl(expected).strokes) {
    if (!known.has(stroke.id)) expectIds.set(geom(stroke.points, stroke.widths), stroke.id);
  }
  for (const stroke of replayZdl(actual).strokes) {
    if (known.has(stroke.id)) continue;
    const id = expectIds.get(geom(stroke.points, stroke.widths));
    if (!id) throw new Error("split piece is not in the golden log");
    rename.set(stroke.id, id);
  }
  const prefix = inputs[0]?.byteLength ?? 0;
  const minted = tearIds(actual, prefix);
  const golden = tearIds(expected, prefix);
  if (minted.length !== golden.length) throw new Error("tear id count " + minted.length + " != " + golden.length);
  for (let i = 0; i < minted.length; i++) rename.set(minted[i], golden[i]);
  let text = Buffer.from(actual).toString("latin1");
  for (const [from, to] of rename) {
    if (from.length !== to.length) throw new Error("split id length changed");
    text = text.split(from).join(to);
  }
  return new Uint8Array(Buffer.from(text, "latin1"));
}

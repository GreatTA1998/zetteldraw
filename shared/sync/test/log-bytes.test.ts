import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import {
  claimWriter,
  deletePage,
  handOff,
  listPages,
  movePage,
  placeNotebook,
  prepareSeal,
  push,
  reorderPage,
  SCHEMA_VERSION,
  sha256Hex,
  undoDelete,
} from "../src/index.js";
import { FakePostgres, MemoryR2Store } from "./harness.js";

const manifest = JSON.parse(readFileSync(new URL("../../zdl/testdata/log-bytes.json", import.meta.url), "utf8")) as {
  deletePage: string;
  reorderPage: string;
  movePage: string;
  moveBefore: string;
  files: Record<string, { bytes: number; sha256: string }>;
  place: {
    notebooks: Array<{ name: string; parent: string | null; position: string }>;
    notebook: string;
    parent: string | null;
    before: string | null;
    expectParent: Record<string, string | null>;
    expectPosition: Record<string, string>;
  };
};

const USER = { kind: "user", userId: "user-bytes" } as const;
const DEV = "device-bytes";
const NB_A = "aaaa1111-1111-4111-8111-111111111111";
const NB_B = "bbbb2222-2222-4222-8222-222222222222";
const LOG_A = NB_A;
const LOG_B = NB_B;

function fixture(name: string): Uint8Array {
  const bytes = new Uint8Array(readFileSync(new URL("../../zdl/testdata/" + name, import.meta.url)));
  const expect = manifest.files[name];
  if (bytes.byteLength !== expect.bytes) throw new Error(name + " length");
  return bytes;
}

function geom(points: Array<{ x: number; y: number; t: number }>, widths: number[]): string {
  return points.map((p, i) => `${p.x},${p.y},${p.t},${widths[i]}`).join(";");
}

async function align(actual: Uint8Array, expectedName: string, inputs: Uint8Array[]): Promise<Uint8Array> {
  const { readSliceIndex, replayZdl } = await import("@zetteldraw/zdl");
  const expected = fixture(expectedName);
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
  const prefix = inputs[0].byteLength;
  const tear = (bytes: Uint8Array) => {
    if (bytes.byteLength <= prefix || bytes[prefix] !== 4) return [] as string[];
    const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
    let o = prefix + 10;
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
  };
  const minted = tear(actual);
  const golden = tear(expected);
  expect(minted.length).toBe(golden.length);
  for (let i = 0; i < minted.length; i++) rename.set(minted[i], golden[i]);
  let text = Buffer.from(actual).toString("latin1");
  for (const [from, to] of rename) text = text.split(from).join(to);
  return new Uint8Array(Buffer.from(text, "latin1"));
}

async function library() {
  const db = new FakePostgres();
  const r2 = new MemoryR2Store();
  const source = fixture("bytes-source.zdl");
  const dest = fixture("bytes-dest.zdl");
  const sourceHash = await sha256Hex(source);
  const destHash = await sha256Hex(dest);
  expect(sourceHash).toBe(manifest.files["bytes-source.zdl"].sha256);
  expect(destHash).toBe(manifest.files["bytes-dest.zdl"].sha256);
  await r2.put(sourceHash, source);
  await r2.put(destHash, dest);
  await claimWriter(db, USER.userId, DEV, "golden", { now: 1_000 });
  const notebooks = manifest.place.notebooks;
  await push(
    db,
    r2,
    {
      schema_version: SCHEMA_VERSION,
      device_id: DEV,
      notebooks: [
        { id: NB_A, title: "A", position: notebooks[0].position, parent_id: null, archived: false, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
        { id: NB_B, title: "B", position: notebooks[1].position, parent_id: null, archived: false, created_at: 1001, updated_at: 1001, deleted_at: null, base_rev: 0 },
      ],
      logs: [
        { id: LOG_A, notebook_id: NB_A, ink_hash: sourceHash, ink_bytes: source.byteLength, slice_height: 800, conflict_of: null, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
        { id: LOG_B, notebook_id: NB_B, ink_hash: destHash, ink_bytes: dest.byteLength, slice_height: 800, conflict_of: null, created_at: 1000, updated_at: 1000, deleted_at: null, base_rev: 0 },
      ],
      links: [],
      blobs: {},
    },
    USER,
    1_000,
  );
  await prepareSeal(db, r2, USER, DEV, "golden", [{ id: LOG_A, ink_hash: sourceHash }, { id: LOG_B, ink_hash: destHash }], 1_100);
  await handOff(db, USER.userId, true, { target: "cloud", now: 1_200 });
  return { db, r2, source, dest };
}

async function stored(db: FakePostgres, r2: MemoryR2Store, logId: string): Promise<Uint8Array> {
  const hash = db.state.notebook_logs.get(logId)!.ink_hash!;
  return r2.get(hash);
}

describe("shared log bytes through sync", () => {
  it("delete and undo leave the fixture bytes in place", async () => {
    const { db, r2, source } = await library();
    const before = (await listPages(db, NB_A, USER, r2, false)).map((page) => page.id);
    await deletePage(db, r2, USER, manifest.deletePage, 1_300, NB_A);
    expect(Buffer.from(await stored(db, r2, LOG_A))).toEqual(Buffer.from(source));
    expect((await listPages(db, NB_A, USER, r2, false)).map((page) => page.id)).toEqual(
      before.filter((id) => id !== manifest.deletePage),
    );
    await undoDelete(db, r2, USER, manifest.deletePage, 1_400);
    expect(Buffer.from(await stored(db, r2, LOG_A))).toEqual(Buffer.from(source));
    expect((await listPages(db, NB_A, USER, r2, false)).map((page) => page.id)).toEqual(before);
  });

  it("reorder leaves the fixture bytes in place", async () => {
    const { db, r2, source } = await library();
    const out = await reorderPage(db, r2, USER, manifest.reorderPage, "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2", 1_300, NB_A);
    expect(Buffer.from(await stored(db, r2, LOG_A))).toEqual(Buffer.from(source));
    expect((await listPages(db, NB_A, USER, r2, false)).map((page) => page.id)).toEqual(out.order);
  });

  it("move leaves both fixture logs in place", async () => {
    const { db, r2, source, dest } = await library();
    await movePage(db, r2, USER, manifest.movePage, NB_B, manifest.moveBefore, 1_300, NB_A);
    expect(Buffer.from(await stored(db, r2, LOG_A))).toEqual(Buffer.from(source));
    expect(Buffer.from(await stored(db, r2, LOG_B))).toEqual(Buffer.from(dest));
    expect((await listPages(db, NB_B, USER, r2, false)).some((page) => page.id === manifest.movePage)).toBe(true);
    expect((await listPages(db, NB_A, USER, r2, false)).some((page) => page.id === manifest.movePage)).toBe(false);
  });

  it("notebook place leaves the log bytes unchanged", async () => {
    const { db, r2, source } = await library();
    const before = await stored(db, r2, LOG_A);
    const placed = await placeNotebook(db, USER, NB_B, null, NB_A, 1_300);
    expect(placed.parent_id).toBe(manifest.place.expectParent.B ?? null);
    expect(placed.position).toBe(manifest.place.expectPosition.B);
    expect(db.state.notebooks.get(NB_A)!.position).toBe(manifest.place.expectPosition.A);
    const after = await stored(db, r2, LOG_A);
    expect(Buffer.from(after)).toEqual(Buffer.from(before));
    expect(await sha256Hex(after)).toBe(manifest.files["bytes-source.zdl"].sha256);
    expect(Buffer.from(after)).toEqual(Buffer.from(source));
  });
});

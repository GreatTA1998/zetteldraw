import { describe, expect, it } from "vitest";
import {
  cancelHandOff,
  claimWriter,
  deletePage,
  discardPageEdits,
  getWriterStatus,
  handBack,
  handOff,
  listPages,
  movePage,
  NotLiveWriter,
  prepareSeal,
  push,
  reorderPage,
  SCHEMA_VERSION,
  undoDelete,
} from "../src/index.js";
import { baseKeys, comparePlace } from "../src/placements.js";
import { FakePostgres, makeZdlBlob, MemoryR2Store } from "./harness.js";

const USER = { kind: "user", userId: "user-place" } as const;
const DEV = "device-place1";
const NOTEBOOKS = [
  "b1111111-1111-4111-8111-111111111111",
  "b2222222-2222-4222-8222-222222222222",
  "b3333333-3333-4333-8333-333333333333",
] as const;
const LOGS = NOTEBOOKS;

function pageId(log: number, n: number): string {
  return `${String(log + 1).repeat(8)}-0000-4000-8000-${String(n).padStart(12, "0")}`;
}

async function cloudLibrary() {
  const db = new FakePostgres();
  const r2 = new MemoryR2Store();
  await claimWriter(db, USER.userId, DEV, "Boox", { now: 10 });
  const hashes: string[] = [];
  for (let i = 0; i < 3; i++) {
    const pages = [pageId(i, 1), pageId(i, 2), pageId(i, 3)];
    const blob = await makeZdlBlob(pages, i + 1, 2);
    await r2.put(blob.hash, blob.bytes);
    hashes.push(blob.hash);
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV,
        notebooks: [
          {
            id: NOTEBOOKS[i],
            title: `NB ${i}`,
            position: `a${i}`,
            parent_id: null,
            archived: false,
            created_at: 20,
            updated_at: 20,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        logs: [
          {
            id: LOGS[i],
            notebook_id: NOTEBOOKS[i],
            ink_hash: blob.hash,
            ink_bytes: blob.bytes.byteLength,
            slice_height: 1420,
            conflict_of: null,
            created_at: 20,
            updated_at: 20,
            deleted_at: null,
            base_rev: 0,
          },
        ],
        links: [],
        blobs: {},
      },
      USER,
      20,
    );
  }
  await prepareSeal(
    db,
    r2,
    USER,
    DEV,
    "Boox",
    LOGS.map((id, i) => ({ id, ink_hash: hashes[i] })),
    30,
  );
  await handOff(db, USER.userId, true, { now: 40 });
  return { db, r2, hashes };
}

async function lists(db: FakePostgres, r2: MemoryR2Store): Promise<string[][]> {
  const out: string[][] = [];
  for (const notebook of NOTEBOOKS) {
    out.push((await listPages(db, notebook, USER, r2, false)).map((page) => page.id));
  }
  return out;
}

describe("page placements", () => {
  it("matches a list model across delete, undo, reorder, and move", async () => {
    const { db, r2 } = await cloudLibrary();
    const model = await lists(db, r2);
    let undo: { notebook: number; page: string; index: number } | null = null;
    let seed = 7;
    const rand = () => {
      seed = (seed * 1664525 + 1013904223) >>> 0;
      return seed / 4294967296;
    };
    for (let step = 0; step < 40; step++) {
      const from = Math.floor(rand() * 3);
      const pages = model[from];
      const kind = Math.floor(rand() * 4);
      if (kind === 0 && pages.length > 1) {
        const index = Math.floor(rand() * pages.length);
        const page = pages[index];
        const result = await deletePage(db, r2, USER, page, 100 + step, NOTEBOOKS[from]);
        expect(result.deleted).toBe(true);
        pages.splice(index, 1);
        undo = { notebook: from, page, index };
        const restored = await undoDelete(db, r2, USER, page, 200 + step);
        expect(restored.restored).toBe(true);
        pages.splice(index, 0, page);
        undo = null;
      } else if (kind === 1 && pages.length > 1) {
        const page = pages[Math.floor(rand() * pages.length)];
        const after = rand() < 0.4 ? null : pages[Math.floor(rand() * pages.length)];
        const result = await reorderPage(db, r2, USER, page, after, 100 + step, NOTEBOOKS[from]);
        const without = pages.filter((id) => id !== page);
        const at = after == null || after === page ? 0 : without.indexOf(after) + 1;
        without.splice(after === page ? pages.indexOf(page) : at, 0, page);
        if (after !== page) model[from] = without;
        expect(result.order).toEqual(model[from]);
        undo = null;
      } else if (kind === 2 && pages.length > 0) {
        const to = (from + 1) % 3;
        const page = pages[Math.floor(rand() * pages.length)];
        const before = model[to].length && rand() < 0.5 ? model[to][0] : null;
        await movePage(db, r2, USER, page, NOTEBOOKS[to], before, 100 + step, NOTEBOOKS[from]);
        model[from] = pages.filter((id) => id !== page);
        const at = before == null ? model[to].length : model[to].indexOf(before);
        model[to].splice(at < 0 ? model[to].length : at, 0, page);
        undo = null;
      } else if (undo) {
        await undoDelete(db, r2, USER, undo.page, 100 + step);
        undo = null;
      }
      expect(await lists(db, r2)).toEqual(model);
      const seen = model.flat();
      expect(new Set(seen).size).toBe(seen.length);
    }
  });

  it("refuses structure edits during hand back, purges rows on hand off, and ignores rows on a device lease", async () => {
    const { db, r2, hashes } = await cloudLibrary();
    const page = pageId(0, 2);
    await deletePage(db, r2, USER, page, 50, NOTEBOOKS[0]);
    await handBack(db, USER.userId, true, 60);
    await expect(deletePage(db, r2, USER, pageId(0, 1), 61, NOTEBOOKS[0])).rejects.toBeInstanceOf(NotLiveWriter);
    await expect(reorderPage(db, r2, USER, pageId(0, 1), null, 62, NOTEBOOKS[0])).rejects.toBeInstanceOf(NotLiveWriter);
    const rev = (await getWriterStatus(db, USER.userId, true, 70)).handoff_rev ?? 0;
    const stale = await claimWriter(db, USER.userId, DEV, "Boox", { syncedRev: rev, pageOrder: 2, now: 70 });
    expect(stale.status).toBe("converge_required");
    const claimed = await claimWriter(db, USER.userId, DEV, "Boox", {
      syncedRev: rev,
      pageOrder: 2,
      pageOrderRev: stale.page_order_rev,
      now: 71,
    });
    expect(claimed.status).toBe("claimed");
    expect(db.state.page_placements.size).toBe(0);

    db.state.page_placements.set(`${USER.userId}:${page}`, {
      user_id: USER.userId,
      page_id: page,
      home_log: LOGS[0],
      home_hash: hashes[0],
      log_id: LOGS[0],
      log_hash: hashes[0],
      position: "a0",
      deleted_at: 80,
      epoch: 1,
      rev: 80,
    });
    expect((await listPages(db, NOTEBOOKS[0], USER, r2, false)).map((row) => row.id)).toEqual([
      pageId(0, 1),
      pageId(0, 2),
      pageId(0, 3),
    ]);

    await prepareSeal(
      db,
      r2,
      USER,
      DEV,
      "Boox",
      LOGS.map((id, i) => ({ id, ink_hash: hashes[i] })),
      90,
    );
    await handOff(db, USER.userId, true, { now: 91 });
    expect(db.state.page_placements.size).toBe(1);
  });

  it("refuses a page list when a pending row no longer matches the head", async () => {
    const { db, r2 } = await cloudLibrary();
    await deletePage(db, r2, USER, pageId(0, 2), 50, NOTEBOOKS[0]);
    const other = await makeZdlBlob([pageId(0, 1), pageId(0, 3)], 9, 1);
    await r2.put(other.hash, other.bytes);
    db.state.notebook_logs.get(LOGS[0])!.ink_hash = other.hash;
    expect((await listPages(db, NOTEBOOKS[0], USER, r2, false)).map((row) => row.id)).toEqual([
      pageId(0, 1),
      pageId(0, 3),
    ]);
  });

  it("ignores a placement row from an earlier cloud session", async () => {
    const { db, r2, hashes } = await cloudLibrary();
    const page = pageId(0, 2);
    db.state.page_placements.set(`${USER.userId}:${page}`, {
      user_id: USER.userId,
      page_id: page,
      home_log: LOGS[0],
      home_hash: hashes[0],
      log_id: LOGS[0],
      log_hash: hashes[0],
      position: "a0",
      deleted_at: 10,
      epoch: 1,
      rev: 10,
    });
    expect((await listPages(db, NOTEBOOKS[0], USER, r2, false)).map((row) => row.id)).toContain(page);
  });

  it("treats a repeated delete, undo, and move as the same result", async () => {
    const { db, r2 } = await cloudLibrary();
    const page = pageId(0, 1);
    await deletePage(db, r2, USER, page, 50, NOTEBOOKS[0]);
    expect((await deletePage(db, r2, USER, page, 51, NOTEBOOKS[0])).deleted).toBe(false);
    await undoDelete(db, r2, USER, page, 52);
    expect((await undoDelete(db, r2, USER, page, 53)).restored).toBe(false);
    await movePage(db, r2, USER, page, NOTEBOOKS[1], null, 54, NOTEBOOKS[0]);
    const again = await movePage(db, r2, USER, page, NOTEBOOKS[1], null, 55, NOTEBOOKS[0]);
    expect(again.notebook_id).toBe(NOTEBOOKS[1]);
    expect((await listPages(db, NOTEBOOKS[1], USER, r2, false)).map((row) => row.id)).toContain(page);
    expect((await listPages(db, NOTEBOOKS[0], USER, r2, false)).map((row) => row.id)).not.toContain(page);
  });

  it("claims with page_order 2, echoes converged_rev, and discards without changing the edit count", async () => {
    const { db, r2 } = await cloudLibrary();
    const page = pageId(0, 2);
    await deletePage(db, r2, USER, page, 50, NOTEBOOKS[0]);
    const edits = (await getWriterStatus(db, USER.userId, true, 51)).cloud_edit_count;
    expect((await getWriterStatus(db, USER.userId, true, 51)).page_edits).toBe(1);
    await handBack(db, USER.userId, true, 60);
    const rev = (await getWriterStatus(db, USER.userId, true, 61)).handoff_rev ?? 0;
    await expect(claimWriter(db, USER.userId, DEV, "Boox", { syncedRev: rev, pageOrder: 1, now: 62 })).rejects.toThrow(
      /discard the web page edits/,
    );
    const stale = await claimWriter(db, USER.userId, DEV, "Boox", { syncedRev: rev, pageOrder: 2, now: 63 });
    expect(stale.status).toBe("converge_required");
    expect(stale.logs?.[0]?.base_page_ids).toEqual([pageId(0, 1), pageId(0, 2), pageId(0, 3)]);
    expect(stale.logs?.[0]?.head.id).toBe(NOTEBOOKS[0]);
    expect(stale.deleted).toEqual([page]);
    const claimed = await claimWriter(db, USER.userId, DEV, "Boox", {
      syncedRev: rev,
      pageOrder: 2,
      pageOrderRev: stale.page_order_rev,
      now: 64,
    });
    expect(claimed.status).toBe("claimed");
    expect(claimed.converged_rev).toBe(stale.page_order_rev);
    expect(db.state.page_placements.size).toBe(0);
    const again = await claimWriter(db, USER.userId, DEV, "Boox", { syncedRev: rev, pageOrder: 2, now: 65 });
    expect(again.status).toBe("already");
    expect(again.converged_rev).toBe(stale.page_order_rev);

    await prepareSeal(db, r2, USER, DEV, "Boox", NOTEBOOKS.map((id, i) => ({ id, ink_hash: db.state.notebook_logs.get(id)!.ink_hash! })), 70);
    await handOff(db, USER.userId, true, { now: 71 });
    await deletePage(db, r2, USER, page, 72, NOTEBOOKS[0]);
    const before = (await getWriterStatus(db, USER.userId, true, 73)).cloud_edit_count;
    const discarded = await discardPageEdits(db, USER.userId, 74);
    expect(discarded.page_edits).toBe(0);
    expect(discarded.cloud_edit_count).toBe(before);
    expect(discarded.lease_state).toBe("cloud_live");
    expect((await listPages(db, NOTEBOOKS[0], USER, r2, false)).map((row) => row.id)).toContain(page);
    await handBack(db, USER.userId, true, 75);
    const open = await discardPageEdits(db, USER.userId, 76);
    expect(open.lease_state).toBe("handoff_open");
    await cancelHandOff(db, USER.userId, true, 77).catch(() => undefined);
    void edits;
  });

  it("keeps byte order for more than 62 pages and a front insert", () => {
    const keys = baseKeys(80);
    const ordered = keys.map((position, i) => ({ position, id: String(i).padStart(2, "0") })).sort(comparePlace);
    expect(ordered.map((row) => row.position)).toEqual(keys);
    const front = "Zz";
    expect(comparePlace({ position: front, id: "f" }, { position: keys[0], id: "0" })).toBeLessThan(0);
    expect([keys[0], front].sort()).toEqual([front, keys[0]]);
  });
});

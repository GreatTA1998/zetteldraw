import { readdirSync, readFileSync } from "node:fs";
import { readSliceIndex } from "@zetteldraw/zdl";
import pg from "pg";
import { afterAll, beforeAll, describe, expect, it } from "vitest";
import {
  claimWriter,
  deletePage,
  handBack,
  handOff,
  movePage,
  NotLiveWriter,
  placeNotebook,
  prepareSeal,
  push,
  reorderPage,
  SCHEMA_VERSION,
  undoDelete,
  withUserLock,
  type SqlClient,
  type SqlRunner,
  type SyncScope,
} from "../src/index.js";
import { makeZdlBlob, MemoryR2Store } from "./harness.js";

/** Structure ops against real Postgres: ZD_PG_URL=postgres://… npm test. Each run uses a throwaway schema. */
const url = process.env.ZD_PG_URL;
const schema = `zd_structure_${process.pid}`;
const DEV = "device-postgres";

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

describe.skipIf(!url)("structure ops on Postgres", () => {
  let pool: pg.Pool;
  let trips = 0;
  const client = (conn: pg.Pool | pg.PoolClient): SqlClient => ({
    async query<T = Record<string, unknown>>(sql: string, params: readonly unknown[] = []) {
      trips++;
      return { rows: (await conn.query(sql, [...params])).rows as T[] };
    },
  });
  const db: SqlRunner = {
    query: <T = Record<string, unknown>>(sql: string, params?: readonly unknown[]) => client(pool).query<T>(sql, params),
    async transaction(fn) {
      const conn = await pool.connect();
      trips += 2;
      try {
        await conn.query("BEGIN");
        const out = await fn(client(conn));
        await conn.query("COMMIT");
        return out;
      } catch (err) {
        await conn.query("ROLLBACK");
        throw err;
      } finally {
        conn.release();
      }
    },
  };

  beforeAll(async () => {
    const admin = new pg.Client({ connectionString: url });
    await admin.connect();
    await admin.query(`DROP SCHEMA IF EXISTS ${schema} CASCADE; CREATE SCHEMA ${schema}`);
    await admin.end();
    pool = new pg.Pool({ connectionString: url, options: `-c search_path=${schema}` });
    for (const dir of ["migrations", "account-migrations"]) {
      const root = new URL(`../../../server/${dir}/`, import.meta.url);
      for (const file of readdirSync(root).filter((f) => f.endsWith(".sql")).sort()) {
        await pool.query(readFileSync(new URL(file, root), "utf8"));
      }
    }
  });

  afterAll(async () => {
    await pool?.query(`DROP SCHEMA IF EXISTS ${schema} CASCADE`);
    await pool?.end();
  });

  /** A cloud_live library: notebook A holds p1 and p2, notebook B holds p3, the Scratchpad holds p0. */
  async function cloudLibrary() {
    const [userId, nbA, nbB, logA, logB, logS, p0, p1, p2, p3] = Array.from({ length: 10 }, () => crypto.randomUUID());
    const scope = { kind: "user", userId } as const;
    const r2 = new MemoryR2Store();
    const a = await makeZdlBlob([p1, p2], 31, 2);
    const b = await makeZdlBlob([p3], 32, 2);
    const s = await makeZdlBlob([p0], 30, 2);
    for (const blob of [a, b, s]) await r2.put(blob.hash, blob.bytes);
    await pool.query("INSERT INTO users (id, created_at) VALUES ($1, 0)", [userId]);
    await claimWriter(db, userId, DEV, "Boox", { now: 100 });
    const notebook = (id: string, position: string) => ({
      id, title: id, position, parent_id: null, archived: false, created_at: 100, updated_at: 100, deleted_at: null, base_rev: 0,
    });
    const log = (id: string, notebookId: string | null, blob: { hash: string; bytes: Uint8Array }) => ({
      id, notebook_id: notebookId, ink_hash: blob.hash, ink_bytes: blob.bytes.byteLength, slice_height: 1420,
      conflict_of: null, created_at: 100, updated_at: 100, deleted_at: null, base_rev: 0,
    });
    await push(
      db,
      r2,
      {
        schema_version: SCHEMA_VERSION,
        device_id: DEV,
        notebooks: [notebook(nbA, "a0"), notebook(nbB, "a1")],
        logs: [log(logA, nbA, a), log(logB, nbB, b), log(logS, null, s)],
        links: [],
        blobs: {},
      },
      scope,
      100,
    );
    const held = [{ id: logA, ink_hash: a.hash }, { id: logB, ink_hash: b.hash }, { id: logS, ink_hash: s.hash }];
    await prepareSeal(db, r2, scope, DEV, "Boox", held, 120);
    await handOff(db, userId, true, { target: "cloud", now: 130 });
    const pages = async (logId: string) => {
      const head = (await pool.query("SELECT ink_hash FROM notebook_logs WHERE id = $1", [logId])).rows[0].ink_hash;
      return readSliceIndex(await r2.get(head)).map((s) => s.id);
    };
    return { scope, r2, nbA, nbB, logA, logB, logS, p0, p1, p2, p3, pages };
  }

  /** Holds the next blob read until released, so another write can land between an op's read and its commit. */
  function holdFirstRead(r2: MemoryR2Store) {
    const get = r2.get.bind(r2);
    let release!: () => void;
    const released = new Promise<void>((resolve) => (release = resolve));
    let held!: () => void;
    const reading = new Promise<void>((resolve) => (held = resolve));
    r2.get = async (hash: string) => {
      r2.get = get;
      held();
      await released;
      return get(hash);
    };
    return { reading, release };
  }

  it("takes the user lock and its timeouts in one round trip", async () => {
    const version = Number((await pool.query("SHOW server_version_num")).rows[0].server_version_num);
    const userId = crypto.randomUUID();
    for (const [scope, key] of [
      [{ kind: "user", userId }, "hashtext($1)"],
      [{ kind: "unowned" }, "0"],
    ] as Array<[SyncScope, string]>) {
      const before = trips;
      const seen = await withUserLock(db, scope, async (tx) => {
        const free = await pool.query(`SELECT pg_try_advisory_xact_lock(7144, ${key}) AS free`, key === "0" ? [] : [userId]);
        const settings = await tx.query(
          "SELECT current_setting('idle_in_transaction_session_timeout') AS idle, current_setting('transaction_timeout', true) AS total",
        );
        return { free: free.rows[0].free, ...settings.rows[0] };
      });
      expect(seen).toEqual({ free: false, idle: "30s", total: version >= 170000 ? "45s" : null });
      expect(trips - before).toBe(4);
    }
  });

  it("runs each op in two round trips and records versions and audit rows", async () => {
    const lib = await cloudLibrary();
    const count = async (op: () => Promise<unknown>) => {
      const before = trips;
      await op();
      return trips - before;
    };
    expect(await count(() => deletePage(db, lib.r2, lib.scope, lib.p2, 200, lib.nbA))).toBe(2);
    expect(await count(() => undoDelete(db, lib.r2, lib.scope, lib.p2, 210))).toBe(2);
    expect(await count(() => reorderPage(db, lib.r2, lib.scope, lib.p2, null, 220, lib.nbA))).toBe(2);
    expect(await count(() => movePage(db, lib.r2, lib.scope, lib.p2, lib.nbB, null, 230, lib.nbA))).toBe(2);
    expect(await count(() => placeNotebook(db, lib.scope, lib.nbB, null, lib.nbA, 240))).toBe(2);
    expect(await count(() => deletePage(db, lib.r2, lib.scope, lib.p0, 250, "scratchpad"))).toBe(2);
    expect(await count(() => deletePage(db, lib.r2, lib.scope, lib.p3, 260))).toBe(2);

    expect(await lib.pages(lib.logA)).toEqual([lib.p1]);
    expect(await lib.pages(lib.logB)).toEqual([lib.p2]);
    expect(await lib.pages(lib.logS)).toEqual([]);
    const user = [lib.scope.userId];
    const ops = await pool.query("SELECT kind FROM structure_ops WHERE user_id = $1 ORDER BY created_at", user);
    expect(ops.rows.map((r) => r.kind)).toEqual(["delete", "undo", "reorder", "move", "place_notebook", "delete", "delete"]);
    const versions = await pool.query("SELECT source FROM notebook_log_versions WHERE user_id = $1 ORDER BY source", user);
    expect(versions.rows.map((r) => r.source)).toEqual([
      "cloud_move_dest", "cloud_move_src", "cloud_structure", "cloud_structure", "cloud_structure", "cloud_structure", "cloud_undo",
    ]);
    const writer = await pool.query("SELECT cloud_edit_count, lease_state, cloud_undo_page FROM live_writers WHERE user_id = $1", user);
    expect(writer.rows[0]).toEqual({ cloud_edit_count: 6, lease_state: "cloud_live", cloud_undo_page: lib.p3 });
    const placed = await pool.query("SELECT id FROM notebooks WHERE id = ANY($1::uuid[]) ORDER BY position", [[lib.nbA, lib.nbB]]);
    expect(placed.rows.map((r) => r.id)).toEqual([lib.nbB, lib.nbA]);
  });

  it("waits while another write holds the user lock, then commits", async () => {
    const lib = await cloudLibrary();
    const holder = await pool.connect();
    await holder.query("BEGIN");
    await holder.query("SELECT pg_advisory_xact_lock(7144, hashtext($1))", [lib.scope.userId]);
    let settled = false;
    const deleted = deletePage(db, lib.r2, lib.scope, lib.p2, 200, lib.nbA).finally(() => (settled = true));
    await sleep(500);
    expect(settled).toBe(false);
    await holder.query("COMMIT");
    holder.release();
    await expect(deleted).resolves.toMatchObject({ deleted: true });
    expect(await lib.pages(lib.logA)).toEqual([lib.p1]);
  });

  it("plans again when another op lands between its read and its commit", async () => {
    const lib = await cloudLibrary();
    const hold = holdFirstRead(lib.r2);
    const deleted = deletePage(db, lib.r2, lib.scope, lib.p1, 200, lib.nbA);
    await hold.reading;
    await reorderPage(db, lib.r2, lib.scope, lib.p2, null, 210, lib.nbA);
    hold.release();
    await expect(deleted).resolves.toMatchObject({ deleted: true });
    expect(await lib.pages(lib.logA)).toEqual([lib.p2]);
  });

  it("plans again when a log head moves without a lease change", async () => {
    const lib = await cloudLibrary();
    const p4 = crypto.randomUUID();
    const grown = await makeZdlBlob([lib.p1, lib.p2, p4], 33, 2);
    await lib.r2.put(grown.hash, grown.bytes);
    const hold = holdFirstRead(lib.r2);
    const deleted = deletePage(db, lib.r2, lib.scope, lib.p1, 200, lib.nbA);
    await hold.reading;
    await pool.query("UPDATE notebook_logs SET ink_hash = $2, ink_bytes = $3 WHERE id = $1", [
      lib.logA, grown.hash, grown.bytes.byteLength,
    ]);
    hold.release();
    await expect(deleted).resolves.toMatchObject({ deleted: true });
    expect(await lib.pages(lib.logA)).toEqual([lib.p2, p4]);
  });

  it("refuses an op when Hand back lands between its read and its commit", async () => {
    const lib = await cloudLibrary();
    const before = await lib.pages(lib.logA);
    const hold = holdFirstRead(lib.r2);
    const deleted = deletePage(db, lib.r2, lib.scope, lib.p2, 200, lib.nbA);
    await hold.reading;
    await handBack(db, lib.scope.userId, true, 210);
    hold.release();
    await expect(deleted).rejects.toBeInstanceOf(NotLiveWriter);
    expect(await lib.pages(lib.logA)).toEqual(before);
    const ops = await pool.query("SELECT count(*)::int AS n FROM structure_ops WHERE user_id = $1", [lib.scope.userId]);
    expect(ops.rows[0].n).toBe(0);
  });

  it("checks the newest lease row when a write commits while the commit waits on it", async () => {
    const lib = await cloudLibrary();
    const other = await pool.connect();
    await other.query("BEGIN");
    await other.query("UPDATE live_writers SET last_seen_at = last_seen_at + 1 WHERE user_id = $1", [lib.scope.userId]);
    const before = trips;
    const deleted = deletePage(db, lib.r2, lib.scope, lib.p2, 200, lib.nbA);
    for (let waited = 0; ; waited += 20) {
      const waiting = await pool.query(
        "SELECT 1 FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE 'WITH plan AS%'",
      );
      if (waiting.rows.length > 0) break;
      if (waited > 5_000) throw new Error("commit never waited on the lease row");
      await sleep(20);
    }
    await other.query("COMMIT");
    other.release();
    await expect(deleted).resolves.toMatchObject({ deleted: true });
    expect(trips - before).toBe(4);
  });
});

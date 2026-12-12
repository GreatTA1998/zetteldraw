import { describe, expect, it } from "vitest";
import { resolveLink, resolveLog, resolveNotebook, type LogRow } from "../../src/lww.js";

const ID = "11111111-1111-4111-8111-111111111111";
const HASH_A = "a".repeat(64);
const HASH_B = "b".repeat(64);

describe("resolveLog", () => {
  function log(over: Partial<LogRow> = {}): LogRow {
    return {
      id: ID,
      notebook_id: null,
      ink_hash: HASH_A,
      ink_bytes: 40,
      slice_height: 1420,
      conflict_of: null,
      created_at: 1,
      updated_at: 100,
      deleted_at: null,
      rev: 5,
      ...over,
    };
  }

  it("accepts a shorter live incoming from the live writer (compaction / page deletion, F2 fix)", () => {
    const existing = log({ rev: 9, ink_bytes: 17_000_000, ink_hash: HASH_A, updated_at: 100 });
    const { rev: _rev, ...shortRow } = log({
      ink_hash: HASH_B,
      ink_bytes: 500_000,
      updated_at: 999_999,
    });
    const applied = resolveLog(existing, { ...shortRow, base_rev: 9 });
    expect(applied).toEqual({ status: "applied", write: shortRow, restamp: false });
  });

  it("treats identical retry as idempotent noop without rewriting", () => {
    const existing = log({ rev: 9 });
    const { rev: _rev, ...same } = existing;
    expect(resolveLog(existing, { ...same, base_rev: 4 })).toEqual({
      status: "applied",
      write: null,
      restamp: false,
    });
  });

  it("resolves stale base_rev by updated_at without conflict_of shelves (history goes to notebook_log_versions)", () => {
    const { rev: _rev, ...row } = log({ ink_hash: HASH_B, ink_bytes: 80, updated_at: 200 });
    const won = resolveLog(log({ rev: 9 }), { ...row, base_rev: 4 });
    expect(won).toEqual({ status: "conflict_won", write: row, restamp: false });

    const lost = resolveLog(log({ rev: 9 }), { ...row, updated_at: 50, base_rev: 4 });
    expect(lost).toEqual({ status: "conflict_lost", write: null, restamp: true });
  });
});

describe("resolveNotebook", () => {
  const parent = "33333333-3333-4333-8333-333333333333";
  const nb = {
    id: ID,
    title: "comedy",
    position: "a0",
    parent_id: null as string | null,
    created_at: 1,
    updated_at: 100,
    deleted_at: null,
    archived: false,
    rev: 3,
  };
  it("LWW without copies", () => {
    expect(resolveNotebook(nb, { ...nb, title: "jokes", updated_at: 200, base_rev: 1 }).status).toBe("conflict_won");
    expect(resolveNotebook(nb, { ...nb, title: "jokes", updated_at: 50, base_rev: 1 })).toEqual({
      status: "conflict_lost",
      write: null,
      restamp: true,
    });
    expect(resolveNotebook(nb, { ...nb, base_rev: 1 }).status).toBe("applied");
  });

  it("treats a parent change as a real change", () => {
    const stored = { ...nb, rev: 9 };
    const won = resolveNotebook(stored, { ...stored, parent_id: parent, updated_at: 200, base_rev: 1 });
    expect(won.status).toBe("conflict_won");
    expect(won.write?.parent_id).toBe(parent);
  });

  it("keeps the stored parent when a newer push omits parent_id", () => {
    const stored = { ...nb, parent_id: parent, rev: 9 };
    const { parent_id: _drop, rev: _rev, ...flat } = stored;
    const won = resolveNotebook(stored, { ...flat, title: "jokes", updated_at: 200, base_rev: 1 });
    expect(won.status).toBe("conflict_won");
    expect(won.write?.parent_id).toBe(parent);
    expect(won.write?.title).toBe("jokes");
  });

  it("rejects untouched seed placeholders that would clobber a server notebook", () => {
    const stored = { ...nb, rev: 0, updated_at: 0, position: "a0" };
    const seed = {
      ...stored,
      position: "a0V",
      updated_at: 0,
      base_rev: 0,
    };
    expect(resolveNotebook(stored, seed)).toEqual({
      status: "conflict_lost",
      restamp: true,
      write: null,
    });
  });
});

describe("resolveLink", () => {
  const link = {
    id: ID,
    source_id: "11111111-1111-4111-8111-111111111111",
    target_id: "22222222-2222-4222-8222-222222222222",
    created_at: 1,
    updated_at: 100,
    deleted_at: null,
    rev: 3,
  };
  it("is last-write-wins and keeps no conflict copy", () => {
    expect(resolveLink(null, { ...link, base_rev: 0 }).status).toBe("applied");
    expect(resolveLink(link, { ...link, deleted_at: 200, updated_at: 200, base_rev: 1 }).status).toBe("conflict_won");
    expect(resolveLink(link, { ...link, deleted_at: 50, updated_at: 50, base_rev: 1 })).toEqual({
      status: "conflict_lost",
      write: null,
      restamp: true,
    });
    expect(resolveLink(link, { ...link, base_rev: 1 }).status).toBe("applied");
  });
});

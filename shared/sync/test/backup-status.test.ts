import { describe, expect, it } from "vitest";
import { backupStatus } from "../src/sync-core.js";
import type { BlobStore, SqlClient } from "../src/types.js";

function fakeDb(responses: Array<{ rows: unknown[] }>): SqlClient {
  let i = 0;
  return {
    async query<T>() {
      const next = responses[i++] ?? { rows: [] };
      return { rows: next.rows as T[] };
    },
  };
}

function fakeStorage(present: Set<string>): BlobStore {
  return {
    has: async (hash) => present.has(hash),
    put: async () => {},
    get: async (hash) => {
      if (!present.has(hash)) throw new Error("missing");
      return new TextEncoder().encode(hash);
    },
  };
}

describe("backupStatus", () => {
  it("blocks Hand-off while uncovered BOARD ink remains even if blobs exist", async () => {
    const hash = "ab".repeat(32);
    const status = await backupStatus(
      fakeDb([{ rows: [{ n: 1 }] }, { rows: [{ id: "b1", ink_hash: hash }] }, { rows: [{ id: "l1", ink_hash: hash }] }]),
      fakeStorage(new Set([hash])),
      { kind: "user", userId: "google-sub" },
    );
    expect(status.ok).toBe(true);
    expect(status.ready_for_device_restore).toBe(false);
    expect(status.boards_with_ink).toBe(1);
    expect(status.logs_with_ink).toBe(1);
    expect(status.missing).toEqual([]);
    expect(status.note).toMatch(/Uncovered page blob/i);
  });

  it("fails when a notebook_log blob is missing even if boards look fine", async () => {
    const boardHash = "cd".repeat(32);
    const logHash = "ef".repeat(32);
    const status = await backupStatus(
      fakeDb([
        { rows: [{ n: 1 }] },
        { rows: [{ id: "b1", ink_hash: boardHash }] },
        { rows: [{ id: "l1", ink_hash: logHash }] },
      ]),
      fakeStorage(new Set([boardHash])),
      { kind: "user", userId: "google-sub" },
    );
    expect(status.ok).toBe(false);
    expect(status.ready_for_device_restore).toBe(false);
    expect(status.missing).toEqual([{ table: "notebook_logs", id: "l1", ink_hash: logHash }]);
  });

  it("is ready only when Ready covers every inked notebook and log blobs exist", async () => {
    const logHash = "11".repeat(32);
    const status = await backupStatus(
      fakeDb([{ rows: [{ n: 1 }] }, { rows: [] }, { rows: [{ id: "l1", ink_hash: logHash }] }]),
      fakeStorage(new Set([logHash])),
      { kind: "user", userId: "google-sub" },
    );
    expect(status.ready_for_device_restore).toBe(true);
    expect(status.boards_with_ink).toBe(0);
    expect(status.logs_with_ink).toBe(1);
    expect(status.missing).toEqual([]);
    expect(status.note).toMatch(/Ready notebook logs cover every inked notebook/i);
  });
});

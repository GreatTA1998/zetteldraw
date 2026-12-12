import { describe, expect, it } from "vitest";
import type { Page } from "./api";
import { applyOp, busy, notebookOf, replay, rollback, type View, type WriteOp } from "./write-queue";

function page(id: string): Page {
  return { id, notebook_id: null, position: "0", ink_hash: null, ink_bytes: 0, created_at: 0, updated_at: 0, rev: 0 };
}

const a = page("a");
const b = page("b");
const c = page("c");
const start = (): View => ({ pages: { scratchpad: [a, b, c], other: [] }, undo: null });

describe("write queue", () => {
  it("applies deletes in order", () => {
    const ops: WriteOp[] = [
      { kind: "delete", page: a, notebookId: "scratchpad" },
      { kind: "delete", page: b, notebookId: "scratchpad" },
    ];
    expect(replay(start(), ops).pages.scratchpad.map((item) => item.id)).toEqual(["c"]);
  });

  it("undoes a delete that is still pending", () => {
    const ops: WriteOp[] = [
      { kind: "delete", page: b, notebookId: "scratchpad" },
      { kind: "undo", pageId: "b" },
    ];
    expect(replay(start(), ops).pages.scratchpad.map((item) => item.id)).toEqual(["a", "b", "c"]);
  });

  it("moves the same page from the notebook the previous move chose", () => {
    const ops: WriteOp[] = [
      { kind: "move", pageId: "b", to: "other" },
      { kind: "move", pageId: "b", to: "scratchpad" },
    ];
    const next = replay(start(), ops);
    expect(notebookOf(next, "b")).toBe("scratchpad");
    expect(next.pages.other).toEqual([]);
  });

  it("rolls back the failed op and later ops on the same notebook", () => {
    const ops: WriteOp[] = [
      { kind: "delete", page: a, notebookId: "scratchpad" },
      { kind: "undo", pageId: "a" },
      { kind: "delete", page: c, notebookId: "scratchpad" },
    ];
    expect(rollback(ops, 0, start())).toEqual([]);
  });

  it("keeps a later op on a different notebook", () => {
    const base: View = { pages: { scratchpad: [a], other: [b] }, undo: null };
    const ops: WriteOp[] = [
      { kind: "delete", page: a, notebookId: "scratchpad" },
      { kind: "delete", page: b, notebookId: "other" },
    ];
    expect(rollback(ops, 0, base)).toEqual([ops[1]]);
  });

  it("retries a busy lock and does not treat other errors as busy", () => {
    expect(busy(409)).toBe(true);
    expect(busy(503)).toBe(true);
    expect(busy(404)).toBe(false);
    expect(busy(400)).toBe(false);
  });
});

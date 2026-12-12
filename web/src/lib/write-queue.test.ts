import { describe, expect, it } from "vitest";
import type { Page } from "./api";
import { applyOp, replay, rollbackIds, settleDelete, settleMove, settleUndo, type View, type WriteOp } from "./write-queue";

function page(id: string): Page {
  return {
    id,
    notebook_id: null,
    position: "0",
    ink_hash: null,
    ink_bytes: 0,
    created_at: 0,
    updated_at: 0,
    rev: 0,
  };
}

const a = page("a");
const b = page("b");
const c = page("c");

function view(): View {
  return { pages: { scratchpad: [a, b, c], other: [] }, undo: null };
}

describe("write queue", () => {
  it("keeps later deletes after an earlier delete", () => {
    const ops: WriteOp[] = [
      { id: 1, kind: "delete", page: a, notebookId: "scratchpad" },
      { id: 2, kind: "delete", page: b, notebookId: "scratchpad" },
    ];
    expect(replay(view(), ops).pages.scratchpad.map((item) => item.id)).toEqual(["c"]);
  });

  it("undoes a delete that is still pending", () => {
    const ops: WriteOp[] = [
      { id: 1, kind: "delete", page: b, notebookId: "scratchpad" },
      { id: 2, kind: "undo", pageId: "b" },
    ];
    expect(replay(view(), ops).pages.scratchpad.map((item) => item.id)).toEqual(["a", "b", "c"]);
  });

  it("refuses a delete after that page was moved", () => {
    const moved = applyOp(view(), { id: 1, kind: "move", pageId: "b", to: "other" });
    expect(typeof moved).not.toBe("string");
    if (typeof moved === "string") return;
    expect(applyOp(moved, { id: 2, kind: "delete", page: b, notebookId: "scratchpad" })).toBe("That page was moved.");
    const deleted = applyOp(moved, { id: 3, kind: "delete", page: b, notebookId: "other" });
    expect(typeof deleted).not.toBe("string");
  });

  it("moves the same page twice from its current notebook", () => {
    const ops: WriteOp[] = [
      { id: 1, kind: "move", pageId: "b", to: "other" },
      { id: 2, kind: "move", pageId: "b", to: "scratchpad" },
    ];
    const next = replay(view(), ops);
    expect(next.pages.scratchpad.map((item) => item.id)).toEqual(["a", "c", "b"]);
    expect(next.pages.other).toEqual([]);
  });

  it("rolls back a failed op and later ops on the same page or notebook", () => {
    const ops: WriteOp[] = [
      { id: 1, kind: "delete", page: a, notebookId: "scratchpad" },
      { id: 2, kind: "undo", pageId: "a" },
      { id: 3, kind: "delete", page: c, notebookId: "scratchpad" },
      { id: 4, kind: "move", pageId: "b", to: "other" },
    ];
    expect([...rollbackIds(ops, 1, view())].sort()).toEqual([1, 2, 3, 4]);
  });

  it("leaves a later op alone when it shares no page or notebook", () => {
    const start: View = { pages: { scratchpad: [a], other: [b] }, undo: null };
    const ops: WriteOp[] = [
      { id: 1, kind: "delete", page: a, notebookId: "scratchpad" },
      { id: 2, kind: "delete", page: b, notebookId: "other" },
    ];
    expect([...rollbackIds(ops, 1, start)]).toEqual([1]);
    expect(replay(start, ops.filter((op) => op.id !== 1)).pages.other).toEqual([]);
  });

  it("treats a repeated delete as done", () => {
    expect(settleDelete(200, false)).toBe("ok");
    expect(settleDelete(404, undefined)).toBe("ok");
    expect(settleDelete(409, undefined)).toBe("fail");
    expect(settleUndo(200, false)).toBe("ok");
    expect(settleUndo(404, undefined)).toBe("fail");
    expect(settleMove(404, true)).toBe("ok");
    expect(settleMove(404, false)).toBe("fail");
  });
});

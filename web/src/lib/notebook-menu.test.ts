import { describe, expect, it } from "vitest";
import { cleanNotebookTitle, notebookMenuRows, subtreeIds } from "../../../shared/sync/src/tree";

const notebooks = [
  { id: "scratchpad", kind: "scratchpad" as const, title: "Scratchpad", parent_id: null },
  { id: "a", kind: "notebook" as const, title: "A", parent_id: null, archived: false },
  { id: "b", kind: "notebook" as const, title: "B", parent_id: "a", archived: false },
  { id: "c", kind: "notebook" as const, title: "C", parent_id: "a", archived: true },
];

describe("notebook menu", () => {
  it("cleans titles the way the Boox does", () => {
    expect(cleanNotebookTitle("  Field   notes ")).toBe("Field notes");
    expect(cleanNotebookTitle("   ")).toBeNull();
  });

  it("lists the live tree, and shows an archived child at the archive root when its parent is live", () => {
    expect(notebookMenuRows(notebooks, { archived: false, includeScratchpad: true }).map((r) => r.id)).toEqual([
      "scratchpad",
      "a",
      "b",
    ]);
    expect(notebookMenuRows(notebooks, { archived: true }).map((r) => [r.id, r.depth])).toEqual([["c", 0]]);
  });

  it("omits a notebook and its children from Place under", () => {
    const skip = subtreeIds(notebooks, "a");
    expect([...skip].sort()).toEqual(["a", "b", "c"]);
    expect(notebookMenuRows(notebooks, { archived: false, skip }).map((r) => r.id)).toEqual([]);
  });
});

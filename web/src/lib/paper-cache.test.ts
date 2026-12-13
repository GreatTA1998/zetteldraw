import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { notebookInkUrl } from "./api";

const DEST = "f9608790-c248-4335-a2f8-b5eccd29fcc0";

describe("moved page ink cache", () => {
  it("keys the companion ink URL on the notebook log rev", () => {
    expect(notebookInkUrl(DEST, 21)).toBe(`/api/zd/notebooks/${DEST}/ink?v=21`);
    const overview = readFileSync(new URL("../components/overview.tsx", import.meta.url), "utf8");
    expect(overview).toContain("notebookInkUrl(selected.id, pages?.[0]?.rev ?? selected.rev)");
    const canvas = readFileSync(new URL("../components/page-ink-canvas.tsx", import.meta.url), "utf8");
    expect(canvas).toContain("openEngine");
    expect(canvas).not.toContain("@zetteldraw/zdl");
  });
});

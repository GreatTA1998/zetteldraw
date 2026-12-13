import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { notebookInkUrl } from "./api";

const DEST = "f9608790-c248-4335-a2f8-b5eccd29fcc0";

describe("moved page ink cache", () => {
  it("keys the companion ink URL on the notebook log rev", () => {
    expect(notebookInkUrl(DEST, 21)).toBe(`/web/notebooks/${DEST}/ink?v=21`);
    const overview = readFileSync(new URL("../components/overview.tsx", import.meta.url), "utf8");
    expect(overview).toContain("notebookInkUrl(selected.id, pages?.[0]?.rev ?? selected.rev)");
    const canvas = readFileSync(new URL("../components/page-ink-canvas.tsx", import.meta.url), "utf8");
    expect(canvas).toContain("openEngine");
    expect(canvas).toContain("cancelOpen");
    expect(canvas).toContain("beginPaper");
    expect(canvas).toContain("paperGeneration");
    const pages = readFileSync(new URL("./pages.ts", import.meta.url), "utf8");
    expect(pages).toContain("paperGeneration");
    expect(canvas).toContain("Ink log incomplete");
    const worker = readFileSync(new URL("../../public/engine/worker.js", import.meta.url), "utf8");
    expect(worker).toContain("log has no pages");
    expect(worker).toContain("pageIds: []");
    expect(canvas).not.toContain("@zetteldraw/zdl");
    expect(overview).toContain('key.slice("/api/zd/notebooks/"');
    expect(overview).toContain("forgetPaper");
    expect(overview).toContain("opened !== paperGeneration()");
    expect(overview).toContain("!openCancelled");
  });
});

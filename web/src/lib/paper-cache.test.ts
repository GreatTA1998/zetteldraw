import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";

describe("moved page ink cache", () => {
  it("paints from the resident paper, not a second replay", () => {
    const canvas = readFileSync(new URL("../components/page-ink-canvas.tsx", import.meta.url), "utf8");
    expect(canvas).toContain("paperPages");
    expect(canvas).toContain("forgetNotebookPaper");
    expect(canvas).not.toContain("openEngine");
    const overview = readFileSync(new URL("../components/overview.tsx", import.meta.url), "utf8");
    expect(overview).toContain("forgetNotebookPaper(notebookId)");
    expect(overview).not.toContain("residentPaper");
    expect(overview).not.toContain("notebookHeld");
    const pages = readFileSync(new URL("./pages.ts", import.meta.url), "utf8");
    expect(pages).toContain("openNotebook");
    expect(pages).toContain("readyNotebook");
    expect(pages).toContain("loadLibrary");
    expect(pages).toContain("ink_url");
    expect(pages).not.toContain("notebookReady");
    expect(pages).not.toContain("loadPages(id");
    const worker = readFileSync(new URL("../../public/engine/worker.js", import.meta.url), "utf8");
    expect(worker).toContain("movePageToNotebook");
    expect(worker).toContain("appendStroke");
    expect(worker).toContain("openNotebook");
    expect(worker).toContain('data.op === "pages"');
    expect(worker).not.toContain("selectNotebook(data.id)");
    expect(worker).not.toContain("rewriteLog");
    expect(worker).not.toContain("exports.rewrite");
  });
});

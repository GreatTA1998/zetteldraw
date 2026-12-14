import { readFileSync } from "node:fs";
import { describe, expect, it } from "vitest";
import { busy, movedPagesToast } from "./write-queue";

describe("write queue", () => {
  it("retries a busy lock and does not treat other errors as busy", () => {
    expect(busy(409)).toBe(true);
    expect(busy(503)).toBe(true);
    expect(busy(404)).toBe(false);
    expect(busy(400)).toBe(false);
  });

  it("names the destination in the move confirmation", () => {
    expect(movedPagesToast(1, "Dest journal")).toBe("Moved 1 page to Dest journal");
    expect(movedPagesToast(2, "Dest journal")).toBe("Moved 2 pages to Dest journal");
    const overview = readFileSync(new URL("../components/overview.tsx", import.meta.url), "utf8");
    expect(overview).toContain("Deleted. Sync to apply.");
    expect(overview).toContain("Sync to apply.");
    expect(overview).toContain("Not synced");
    expect(overview).toContain("movePageToNotebook");
    expect(overview).not.toContain("applyOp");
  });
});

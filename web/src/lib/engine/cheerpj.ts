import type { PageInk, PaperEngine } from "./types";

/** Fallback runtime. The interface stays the same when TeaVM is the open path. */
export class CheerpJEngine implements PaperEngine {
  readonly runtime = "cheerpj" as const;

  async open(_bytes: Uint8Array): Promise<PageInk> {
    throw new Error("CheerpJ engine is the fallback runtime and is not loaded on this page.");
  }

  close(): void {}
}

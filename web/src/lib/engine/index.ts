import { CheerpJEngine } from "./cheerpj";
import { TeaVmEngine } from "./teavm";
import type { EngineRuntime, PaperEngine } from "./types";

export { acceptPush, movePage, pageSlice } from "./types";
export { cancelOpen, emptyLog, rewriteLog } from "./teavm";
export type { EngineRuntime, PageInk, PaperEngine, PushRequest } from "./types";

export function openEngine(runtime: EngineRuntime = "teavm"): PaperEngine {
  return runtime === "cheerpj" ? new CheerpJEngine() : new TeaVmEngine();
}

import { TeaVmEngine } from "./teavm";
import type { PaperEngine } from "./types";

export { acceptPush, movePage, pageSlice } from "./types";
export { cancelOpen, emptyLog, rewriteLog } from "./teavm";
export type { EngineRuntime, PageInk, PaperEngine, PushRequest } from "./types";

export function openEngine(): PaperEngine {
  return new TeaVmEngine();
}

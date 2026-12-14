import { CheerpJEngine } from "./cheerpj";
import { TeaVmEngine } from "./teavm";
import type { EngineRuntime, PaperEngine } from "./types";

export { acceptPush, movePage, pageSlice } from "./types";
export {
  appendStroke,
  cancelOpen,
  commitPendingDelete,
  deletePage,
  emptyLog,
  movePageToNotebook,
  forgetNotebook,
  notebookReady,
  openNotebook,
  paperPages,
  placePageBefore,
  rewriteLog,
  undoPendingDelete,
} from "./teavm";
export type { EngineRuntime, PageInk, PaperEngine, PushRequest } from "./types";

export function openEngine(runtime: EngineRuntime = "teavm"): PaperEngine {
  return runtime === "cheerpj" ? new CheerpJEngine() : new TeaVmEngine();
}

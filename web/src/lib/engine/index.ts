import { TeaVmEngine } from "./teavm";
import type { EngineRuntime, PaperEngine } from "./types";

export { acceptPush, movePage, pageSlice } from "./types";
export {
  appendStroke,
  commitPendingDelete,
  deletePage,
  emptyLog,
  movePageToNotebook,
  forgetNotebook,
  notebookHeld,
  notebookReady,
  openNotebook,
  paperPages,
  rememberPaper,
  restorePaper,
  placePageBefore,
  rewriteLog,
  undoPendingDelete,
} from "./teavm";
export type { EngineRuntime, PageInk, PaperEngine, PushRequest } from "./types";

export function openEngine(_runtime: EngineRuntime = "teavm"): PaperEngine {
  return new TeaVmEngine();
}

import { replayZdl } from "./zdl-paper";

self.onmessage = (event: MessageEvent<ArrayBuffer>) => {
  try {
    self.postMessage({ ok: true, paper: replayZdl(event.data) });
  } catch (err) {
    self.postMessage({ ok: false, message: err instanceof Error ? err.message : "replay failed" });
  }
};

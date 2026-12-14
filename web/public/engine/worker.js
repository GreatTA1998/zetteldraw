self.window = self;
importScripts("/engine/boox.wasm-runtime.js");

function copyNumbers(value) {
  if (!value) return null;
  const out = new Float32Array(value.length);
  for (let i = 0; i < value.length; i++) out[i] = value[i];
  return out;
}

function copyInts(value) {
  if (!value) return null;
  const out = new Int32Array(value.length);
  for (let i = 0; i < value.length; i++) out[i] = value[i];
  return out;
}

function copyBytes(value) {
  if (!value) return null;
  const out = new Uint8Array(value.length);
  for (let i = 0; i < value.length; i++) out[i] = value[i];
  return out;
}

let teavm = null;
let current = "";

function engineError(err) {
  const line = String(err && err.message || err).split("\n")[0].replace(/^Error:\s*/, "").trim();
  if (!line || /\bat\b|worker\.js|onmessage/.test(line)) return "Ink engine failed";
  if (line === "Move refused") return "Move failed: the engine refused this page.";
  if (line === "Reorder refused") return "Reorder failed: the engine refused this page.";
  if (line === "Stroke refused") return "Stroke failed: the engine refused this stroke.";
  if (line === "Delete refused") return "Delete failed: the engine refused this page.";
  if (line === "Notebook is not Ready") return "That notebook is not open.";
  if (line === "Move did not rewrite both logs") return "Move failed: the notebooks were not rewritten.";
  return line;
}

async function boot() {
  if (teavm) return teavm;
  self.__zdl = null;
  self.__digest = null;
  teavm = await TeaVM.wasmGC.load("/engine/boox.wasm");
  const entry = teavm.exports.main;
  if (!entry) throw new Error("no main export");
  await new Promise((resolve, reject) => {
    try {
      if (entry.length >= 2) entry([], (err) => err ? reject(err) : resolve());
      else { entry([]); resolve(); }
    } catch (err) { reject(err); }
  });
  const started = performance.now();
  while (!self.__digest && performance.now() - started < 60000) {
    await new Promise((r) => setTimeout(r, 10));
  }
  if (!self.__digest || String(self.__digest).includes("FAIL")) {
    throw new Error(String(self.__digest || "engine did not start"));
  }
  return teavm;
}

function pages(engine) {
  const pageIds = [];
  const count = engine.exports.pageCount ? engine.exports.pageCount() : 0;
  for (let i = 0; i < count; i++) pageIds.push(String(engine.exports.pageId(i)));
  const xy = copyNumbers(self.__pageXY) || new Float32Array(0);
  const widths = copyNumbers(self.__pageWidths) || new Float32Array(0);
  const counts = copyInts(self.__pageCounts) || new Int32Array(0);
  const heights = copyInts(self.__pageHeights) || new Int32Array(0);
  const origins = copyNumbers(self.__pageOrigins) || new Float32Array(0);
  const strokeAt = copyInts(self.__pageStrokeAt) || new Int32Array(0);
  return {
    ok: true,
    digest: String(self.__digest || ""),
    xy, widths, counts, heights, origins, strokeAt, pageIds,
    pageWidth: engine.exports.pageWidth ? engine.exports.pageWidth() : 1264,
    sliceHeight: engine.exports.sliceHeight ? engine.exports.sliceHeight() : 1420,
    ready: engine.exports.readyCount ? engine.exports.readyCount() : 0,
  };
}

function bytesOf(value) {
  if (value instanceof Uint8Array) return value;
  if (value instanceof ArrayBuffer) return new Uint8Array(value);
  return null;
}

onmessage = async (event) => {
  const t0 = performance.now();
  try {
    const data = event.data || {};
    const engine = await boot();
    if (data.op === "empty") {
      const bytes = copyBytes(engine.exports.emptyLog(data.pageWidth || 1264, data.sliceHeight || 1420));
      if (!bytes) throw new Error("empty log missing");
      postMessage({ ok: true, bytes }, [bytes.buffer]);
      return;
    }
    if (data.op === "open") {
      const bytes = bytesOf(data.bytes);
      if (!bytes || !data.id) throw new Error("ink bytes missing");
      self.__zdl = bytes;
      try {
        engine.exports.openNotebook(data.id);
      } catch (err) {
        const text = String(err && err.message || err);
        if (!text.includes("log has no pages")) throw err;
      }
      current = data.id;
      const reply = pages(engine);
      postMessage({ ...reply, notebook: current, worker_ms: performance.now() - t0 }, [reply.xy.buffer, reply.widths.buffer, reply.counts.buffer, reply.heights.buffer, reply.origins.buffer, reply.strokeAt.buffer]);
      return;
    }
    if (data.op === "ready") {
      const bytes = bytesOf(data.bytes);
      if (!bytes || !data.id) throw new Error("ink bytes missing");
      self.__zdl = bytes;
      try {
        engine.exports.openNotebook(data.id);
      } catch (err) {
        const text = String(err && err.message || err);
        if (!text.includes("log has no pages")) throw err;
      }
      if (current && current !== data.id && engine.exports.selectNotebook(current) < 0) {
        throw new Error("The open notebook was lost.");
      }
      postMessage({ ok: true, notebook: current });
      return;
    }
    if (data.op === "pages") {
      if (!current) throw new Error("No notebook is open.");
      const reply = pages(engine);
      postMessage({ ...reply, notebook: current, worker_ms: performance.now() - t0 }, [reply.xy.buffer, reply.widths.buffer, reply.counts.buffer, reply.heights.buffer, reply.origins.buffer, reply.strokeAt.buffer]);
      return;
    }
    if (data.op === "move") {
      if (!current) throw new Error("No notebook is open.");
      const ok = engine.exports.movePageToNotebook(data.pageId || "", data.to || "");
      if (!ok) throw new Error("Move refused");
      const bytes = copyBytes(self.__out);
      const dest = copyBytes(self.__destOut);
      if (!bytes || !dest) throw new Error("Move did not rewrite both logs");
      postMessage({ ok: true, bytes, dest }, [bytes.buffer, dest.buffer]);
      return;
    }
    if (data.op === "place") {
      const ok = engine.exports.placePageBefore(data.pageId || "", data.beforeId || null, data.notebookId || "");
      if (!ok) throw new Error("Reorder refused");
      const bytes = copyBytes(self.__out);
      const dest = copyBytes(self.__destOut);
      if (!bytes) throw new Error("Reorder did not rewrite the log");
      const transfers = [bytes.buffer];
      if (dest) transfers.push(dest.buffer);
      postMessage({ ok: true, bytes, dest }, transfers);
      return;
    }
    if (data.op === "stroke") {
      if (!current || data.id !== current) throw new Error("Stroke failed: that notebook is not open.");
      const xy = data.xy instanceof Float32Array ? data.xy : new Float32Array(data.xy || []);
      const pressure = data.pressure instanceof Float32Array ? data.pressure : new Float32Array(data.pressure || []);
      if (!engine.exports.appendStroke(data.id, data.pageId || "", data.strokeId || "", xy, pressure)) {
        throw new Error("Stroke refused");
      }
      const bytes = copyBytes(self.__out);
      if (!bytes) throw new Error("Stroke did not rewrite the log");
      const reply = pages(engine);
      postMessage({ ...reply, notebook: current, bytes }, [bytes.buffer, reply.xy.buffer, reply.widths.buffer, reply.counts.buffer, reply.heights.buffer, reply.origins.buffer, reply.strokeAt.buffer]);
      return;
    }
    if (data.op === "delete") {
      if (!engine.exports.deletePage(data.pageId || "")) throw new Error("Delete refused");
      const bytes = copyBytes(self.__out);
      if (!bytes) throw new Error("Delete did not rewrite the log");
      postMessage({ ok: true, bytes }, [bytes.buffer]);
      return;
    }
    if (data.op === "undo") {
      if (!engine.exports.undoPendingDelete()) throw new Error("Undo refused");
      const bytes = copyBytes(self.__out);
      postMessage({ ok: true, bytes }, bytes ? [bytes.buffer] : []);
      return;
    }
    if (data.op === "commitDelete") {
      engine.exports.commitPendingDelete();
      postMessage({ ok: true });
      return;
    }
    throw new Error("unknown engine call");
  } catch (err) {
    postMessage({ ok: false, error: engineError(err) });
  }
};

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

async function boot() {
  const teavm = await TeaVM.wasmGC.load("/engine/boox.wasm");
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
    throw new Error(String(self.__digest || "digest missing"));
  }
  return teavm;
}

onmessage = async (event) => {
  const t0 = performance.now();
  try {
    const data = event.data || {};
    if (data.op === "empty") {
      const teavm = await TeaVM.wasmGC.load("/engine/boox.wasm");
      const bytes = copyBytes(teavm.exports.emptyLog(data.pageWidth || 1264, data.sliceHeight || 1420));
      if (!bytes) throw new Error("empty log missing");
      postMessage({ ok: true, bytes }, [bytes.buffer]);
      return;
    }
    const incoming = data.bytes;
    const bytes = incoming instanceof Uint8Array
      ? incoming
      : incoming instanceof ArrayBuffer
        ? new Uint8Array(incoming)
        : null;
    if (!bytes) throw new Error("ink bytes missing");
    self.__zdl = bytes;
    self.__dest = data.dest instanceof ArrayBuffer ? new Uint8Array(data.dest) : data.dest || null;
    const teavm = await boot();
    if (data.op) {
      teavm.exports.rewrite(data.op, data.pageId || "", data.beforeId || "");
      const out = copyBytes(self.__out);
      const dest = copyBytes(self.__destOut);
      if (!out) throw new Error("rewritten log missing");
      const transfers = [out.buffer];
      if (dest) transfers.push(dest.buffer);
      postMessage({ ok: true, bytes: out, dest }, transfers);
      return;
    }
    const pageIds = [];
    const count = teavm.exports.pageCount ? teavm.exports.pageCount() : 0;
    for (let i = 0; i < count; i++) pageIds.push(String(teavm.exports.pageId(i)));
    const xy = copyNumbers(self.__pageXY);
    const widths = copyNumbers(self.__pageWidths);
    const counts = copyInts(self.__pageCounts);
    const heights = copyInts(self.__pageHeights);
    const strokeAt = copyInts(self.__pageStrokeAt);
    self.__zdl = null;
    const buffers = [xy, widths, counts, heights, strokeAt].filter(Boolean).map((item) => item.buffer);
    postMessage({
      ok: true,
      digest: String(self.__digest),
      xy,
      widths,
      counts,
      heights,
      strokeAt,
      pageIds,
      pageWidth: teavm.exports.pageWidth ? teavm.exports.pageWidth() : 1264,
      sliceHeight: teavm.exports.sliceHeight ? teavm.exports.sliceHeight() : 1420,
      worker_ms: performance.now() - t0,
    }, buffers);
  } catch (err) {
    const text = String(err && err.stack || err);
    if (text.includes("log has no pages")) {
      const empty = () => new Float32Array(0);
      const ints = () => new Int32Array(0);
      const xy = empty();
      const widths = empty();
      const counts = ints();
      const heights = ints();
      const strokeAt = ints();
      postMessage({
        ok: true,
        digest: "page1_sha256=empty",
        xy, widths, counts, heights, strokeAt,
        pageIds: [],
        pageWidth: 1264,
        sliceHeight: 1420,
        worker_ms: performance.now() - t0,
      }, [xy.buffer, widths.buffer, counts.buffer, heights.buffer, strokeAt.buffer]);
      return;
    }
    postMessage({ ok: false, error: text });
  }
};

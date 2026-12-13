self.window = self;
importScripts("/engine/boox.wasm-runtime.js");

function copyNumbers(value) {
  if (!value) return null;
  const out = new Float32Array(value.length);
  for (let i = 0; i < value.length; i++) out[i] = value[i];
  return out;
}

onmessage = async (event) => {
  const t0 = performance.now();
  try {
    const incoming = event.data && event.data.bytes;
    const bytes = incoming instanceof Uint8Array
      ? incoming
      : incoming instanceof ArrayBuffer
        ? new Uint8Array(incoming)
        : new Uint8Array(await (await fetch("/engine/scratchpad.zdl")).arrayBuffer());
    self.__zdl = bytes;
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
    const pageIds = [];
    const count = teavm.exports.pageCount ? teavm.exports.pageCount() : 0;
    for (let i = 0; i < count; i++) pageIds.push(String(teavm.exports.pageId(i)));
    const xy = copyNumbers(self.__pageXY);
    const counts = copyNumbers(self.__pageCounts);
    self.__zdl = null;
    postMessage({
      ok: true,
      digest: String(self.__digest),
      xy,
      counts,
      pageIds,
      worker_ms: performance.now() - t0,
    }, xy && counts ? [xy.buffer, counts.buffer] : []);
  } catch (err) {
    postMessage({ ok: false, error: String(err && err.stack || err) });
  }
};

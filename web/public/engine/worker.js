self.window = self;
importScripts("/engine/boox.wasm-runtime.js");

function copyNumbers(value) {
  if (!value) return null;
  const out = new Float64Array(value.length);
  for (let i = 0; i < value.length; i++) out[i] = value[i];
  return out;
}

onmessage = async (event) => {
  const t0 = performance.now();
  try {
    const bytes = event.data.bytes instanceof Uint8Array
      ? event.data.bytes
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
    postMessage({
      ok: true,
      digest: String(self.__digest),
      xy: copyNumbers(self.__pageXY),
      counts: copyNumbers(self.__pageCounts),
      pageIds,
      worker_ms: performance.now() - t0,
    });
  } catch (err) {
    postMessage({ ok: false, error: String(err && err.stack || err) });
  }
};

// Headless Chrome opens cached notebook logs through the engine worker.
// No Next server. A, B, A, B must keep the same page count and digest.
import { createHash } from "node:crypto";
import { createServer } from "node:http";
import { readFileSync } from "node:fs";
import { spawn } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

const root = join(dirname(fileURLToPath(import.meta.url)), "../..");
const engine = join(root, "web/public/engine");
const logs = {
  a: "/tmp/scratchpad.zdl",
  b: "/tmp/zd-read-logs/zetteldraw.zdl",
  empty: "/tmp/zd-read-logs/plans.zdl",
};
for (const [name, path] of Object.entries(logs)) {
  const bytes = readFileSync(path);
  if (name === "a" && (bytes.byteLength !== 32632512 || createHash("sha256").update(bytes).digest("hex") !== "de29900704530d757865e710218110340d06e65fca327f87baff6c75ebe02257")) {
    throw new Error("scratchpad cache is not the full log");
  }
}

const html = `<!doctype html><script>
async function openLog(name) {
  const bytes = await fetch("/logs/" + name).then((res) => res.arrayBuffer());
  const reply = await new Promise((resolve, reject) => {
    const worker = new Worker("/engine/worker.js");
    const timer = setTimeout(() => { worker.terminate(); reject(new Error("timeout " + name)); }, 90000);
    worker.onmessage = (event) => { clearTimeout(timer); worker.terminate(); resolve(event.data); };
    worker.onerror = (event) => { clearTimeout(timer); worker.terminate(); reject(new Error(event.message)); };
    worker.postMessage({ op: "open", id: name, bytes }, [bytes]);
  });
  if (!reply.ok) throw new Error(name + " " + (reply.error || "replay failed"));
  const line = String(reply.digest || "").split("\\n").find((item) => item.startsWith("page1_sha256="));
  return { pages: (reply.pageIds || []).length, digest: line ? line.slice(13) : "" };
}
window.run = async () => {
  const seen = {};
  for (const name of ["a", "b", "a", "b", "empty", "a"]) {
    const row = await openLog(name);
    if (seen[name] && (seen[name].pages !== row.pages || seen[name].digest !== row.digest)) {
      throw new Error(name + " changed " + JSON.stringify(row));
    }
    seen[name] = row;
  }
  if (seen.a.pages < 1 || seen.b.pages < 1 || seen.empty.pages !== 0) throw new Error(JSON.stringify(seen));
  return seen;
};
</script>`;

const server = createServer((req, res) => {
  const url = req.url || "/";
  if (url === "/") {
    res.writeHead(200, { "content-type": "text/html" });
    res.end(html);
    return;
  }
  const file = url.startsWith("/logs/") ? logs[url.slice(6)] : url.startsWith("/engine/") ? join(engine, url.slice(8)) : "";
  if (!file) {
    res.writeHead(404);
    res.end();
    return;
  }
  const type = file.endsWith(".wasm") ? "application/wasm" : file.endsWith(".js") ? "text/javascript" : "application/octet-stream";
  res.writeHead(200, { "content-type": type });
  res.end(readFileSync(file));
});
await new Promise((resolve) => server.listen(8823, "127.0.0.1", resolve));

const port = "9366";
const chrome = spawn("google-chrome", [
  "--headless=new", "--disable-gpu", "--no-sandbox", "--user-data-dir=/tmp/zd-open-loop",
  "--remote-debugging-port=" + port, "about:blank",
], { stdio: "ignore" });
try {
  let page;
  for (let i = 0; i < 40; i++) {
    try {
      const list = await (await fetch(`http://127.0.0.1:${port}/json/list`)).json();
      page = list.find((item) => item.type === "page");
      if (page) break;
    } catch {}
    await sleep(100);
  }
  if (!page) throw new Error("chrome missing");
  const ws = new WebSocket(page.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = reject; });
  let next = 0;
  const pending = new Map();
  ws.onmessage = (event) => {
    const msg = JSON.parse(event.data);
    if (msg.id && pending.has(msg.id)) { pending.get(msg.id)(msg); pending.delete(msg.id); }
  };
  const send = (method, params = {}) => {
    const id = ++next;
    ws.send(JSON.stringify({ id, method, params }));
    return new Promise((resolve) => pending.set(id, resolve));
  };
  await send("Page.enable");
  await send("Page.navigate", { url: "http://127.0.0.1:8823/" });
  await sleep(500);
  const result = await send("Runtime.evaluate", { expression: "window.run()", awaitPromise: true, returnByValue: true });
  if (result.result?.exceptionDetails) throw new Error(result.result.exceptionDetails.text || "loop failed");
  console.log(JSON.stringify(result.result.result.value));
  ws.close();
} finally {
  chrome.kill();
  server.close();
}

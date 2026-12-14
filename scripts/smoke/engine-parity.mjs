#!/usr/bin/env node
// Same move on the Boox JVM paper and the Wasm engine. Logs must match byte for byte.
import { execFileSync, spawn } from "node:child_process";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { setTimeout as sleep } from "node:timers/promises";

const here = dirname(fileURLToPath(import.meta.url));
const root = join(here, "../..");
const paperDir = mkdtempSync(join(tmpdir(), "zd-parity-"));
const paperClasses = join(root, "app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes");
const onyx = process.env.ZD_ONYX_BASE_JAR || "/tmp/onyx-base.jar";
execFileSync("javac", ["-cp", `${paperClasses}:${onyx}`, "-d", paperDir, join(here, "PaperCli.java")]);
function paper(args) {
  return execFileSync("java", ["-cp", `${paperDir}:${paperClasses}:${onyx}`, "com.zetteldraw.penpoc.PaperCli", ...args], { encoding: "utf8" }).trim();
}

const source = join(paperDir, "source.zdl");
const dest = join(paperDir, "dest.zdl");
paper(["empty", source, "1264", "1420"]);
paper(["empty", dest, "1264", "1420"]);
paper(["pages", source, "2", source]);
paper(["seed", dest, dest]);
const pageId = paper(["ids", source]).split("\n")[0];
const jvmSrc = join(paperDir, "jvm-src.zdl");
const jvmDst = join(paperDir, "jvm-dst.zdl");
paper(["move", source, dest, pageId, jvmSrc, jvmDst]);

const publicDir = join(root, "web/public");
const server = createServer((req, res) => {
  const path = req.url === "/" ? "/engine/worker.js" : req.url.split("?")[0];
  if (path === "/move.html") {
    res.writeHead(200, { "content-type": "text/html" });
    res.end("<!doctype html><title>parity</title>");
    return;
  }
  try {
    const bytes = readFileSync(join(publicDir, path));
    res.writeHead(200, { "content-type": path.endsWith(".wasm") ? "application/wasm" : "text/javascript" });
    res.end(bytes);
  } catch {
    res.writeHead(404);
    res.end();
  }
});
await new Promise((resolve) => server.listen(44771, "127.0.0.1", resolve));

const port = String(9510 + Math.floor(Math.random() * 20));
const chrome = spawn("google-chrome", [
  "--headless=new", "--disable-gpu", "--no-sandbox", "--no-first-run",
  "--user-data-dir=/tmp/zd-parity-chrome", "--remote-debugging-port=" + port,
  "about:blank",
], { stdio: "ignore" });

function b64(file) {
  return readFileSync(file).toString("base64");
}

try {
  let page;
  for (let i = 0; i < 50; i++) {
    try {
      page = (await (await fetch(`http://127.0.0.1:${port}/json/list`)).json()).find((item) => item.type === "page");
      if (page) break;
    } catch {}
    await sleep(100);
  }
  if (!page) throw new Error("chrome page missing");
  const ws = new WebSocket(page.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => { ws.onopen = resolve; ws.onerror = reject; });
  let nextId = 1;
  const pending = new Map();
  ws.onmessage = (event) => {
    const msg = JSON.parse(event.data);
    if (msg.id && pending.has(msg.id)) { pending.get(msg.id)(msg); pending.delete(msg.id); }
  };
  const send = (method, params = {}) => new Promise((resolve) => {
    const id = nextId++;
    pending.set(id, resolve);
    ws.send(JSON.stringify({ id, method, params }));
  });
  await send("Page.enable");
  await send("Page.navigate", { url: "http://127.0.0.1:44771/move.html" });
  await sleep(300);
  const got = await send("Runtime.evaluate", {
    awaitPromise: true,
    returnByValue: true,
    expression: `new Promise((resolve, reject) => {
      const worker = new Worker("/engine/worker.js");
      const call = (message) => new Promise((ok, bad) => {
        worker.onmessage = (event) => event.data.ok ? ok(event.data) : bad(new Error(event.data.error));
        worker.onerror = (event) => bad(new Error(event.message));
        worker.postMessage(message);
      });
      const bytes = (text) => Uint8Array.from(atob(text), (ch) => ch.charCodeAt(0));
      (async () => {
        await call({ op: "open", id: "source", bytes: bytes(${JSON.stringify(b64(source))}) });
        await call({ op: "open", id: "dest", bytes: bytes(${JSON.stringify(b64(dest))}) });
        const moved = await call({ op: "move", pageId: ${JSON.stringify(pageId)}, to: "dest" });
        const enc = (buf) => btoa(String.fromCharCode(...new Uint8Array(buf)));
        resolve({ source: enc(moved.bytes), dest: enc(moved.dest) });
      })().catch((err) => reject(String(err && err.stack || err)));
    })`,
  });
  if (got.result?.exceptionDetails) throw new Error(got.result.exceptionDetails.exception?.description || got.result.exceptionDetails.text);
  const wasm = got.result.result.value;
  const wasmSrc = Buffer.from(wasm.source, "base64");
  const wasmDst = Buffer.from(wasm.dest, "base64");
  writeFileSync(join(paperDir, "wasm-src.zdl"), wasmSrc);
  writeFileSync(join(paperDir, "wasm-dst.zdl"), wasmDst);
  if (!wasmSrc.equals(readFileSync(jvmSrc))) throw new Error("wasm source bytes differ from the JVM move");
  if (!wasmDst.equals(readFileSync(jvmDst))) throw new Error("wasm dest bytes differ from the JVM move");
  console.log("wasm move matches the JVM paper byte for byte");
} finally {
  chrome.kill();
  server.close();
}

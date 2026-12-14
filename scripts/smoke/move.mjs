#!/usr/bin/env node
// Move one page to another notebook in the library UI, then switch and reload.
import { spawn, execFileSync } from "node:child_process";
import { mkdtempSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { setTimeout as sleep } from "node:timers/promises";

const origin = (process.env.ZD_SMOKE_ORIGIN || "https://zetteldraw.com").replace(/\/$/, "");
const cookie = process.env.ZD_SMOKE_COOKIE;
const sourceId = process.env.ZD_SMOKE_NOTEBOOK;
const destId = process.env.ZD_SMOKE_OTHER;
if (!cookie || !sourceId || !destId) throw new Error("move smoke needs a cookie and two notebooks");

const paperDir = mkdtempSync(join(tmpdir(), "zd-move-"));
const paperClasses = join(dirname(fileURLToPath(import.meta.url)), "../../app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes");
const onyx = process.env.ZD_ONYX_BASE_JAR || "/tmp/onyx-base.jar";
execFileSync("javac", ["-cp", `${paperClasses}:${onyx}`, "-d", paperDir, join(dirname(fileURLToPath(import.meta.url)), "PaperCli.java")]);
function paper(args) {
  return execFileSync("java", ["-cp", `${paperDir}:${paperClasses}:${onyx}`, "com.zetteldraw.penpoc.PaperCli", ...args], { encoding: "utf8" }).trim();
}
async function logIds(notebookId) {
  const meta = await fetch(`${origin}/api/zd/notebooks/${notebookId}/pages`, { headers: { cookie } }).then((res) => res.json());
  const bytes = Buffer.from(await fetch(`${origin}/web/notebooks/${notebookId}/ink?v=${meta.rev}`, { headers: { cookie } }).then((res) => res.arrayBuffer()));
  const file = join(paperDir, notebookId + ".zdl");
  writeFileSync(file, bytes);
  const ids = paper(["ids", file]);
  return { ids: ids ? ids.split("\n") : [], file };
}

const port = String(9460 + Math.floor(Math.random() * 30));
const chrome = spawn("google-chrome", [
  "--headless=new", "--disable-gpu", "--no-sandbox", "--no-first-run",
  "--user-data-dir=/tmp/zd-move-chrome", "--remote-debugging-port=" + port,
  "--window-size=1400,900", "about:blank",
], { stdio: "ignore" });

try {
  let page;
  for (let i = 0; i < 50; i++) {
    try {
      const list = await (await fetch(`http://127.0.0.1:${port}/json/list`)).json();
      page = list.find((item) => item.type === "page");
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
  const send = (method, params = {}) => {
    const id = nextId++;
    ws.send(JSON.stringify({ id, method, params }));
    return new Promise((resolve) => pending.set(id, resolve));
  };
  const evalJs = async (expression) => {
    const got = await send("Runtime.evaluate", { expression, returnByValue: true, awaitPromise: true });
    if (got.result?.exceptionDetails) throw new Error(got.result.exceptionDetails.exception?.description || got.result.exceptionDetails.text);
    return got.result?.result?.value;
  };
  await send("Network.enable");
  await send("Runtime.enable");
  await send("Page.enable");
  const eq = cookie.indexOf("=");
  await send("Network.setCookie", { name: cookie.slice(0, eq), value: cookie.slice(eq + 1), url: origin, path: "/" });
  await send("Page.navigate", { url: origin + "/" });
  let ready = "";
  for (let i = 0; i < 80; i++) {
    ready = await evalJs(`document.body ? document.body.innerText : ""`);
    if (/Cloud is the source of truth|Sign in|Couldn't load/.test(ready)) break;
    await sleep(250);
  }
  if (!/Cloud is the source of truth/.test(ready)) throw new Error("move smoke needs a cloud lease");

  async function openNotebook(id) {
    for (let i = 0; i < 20; i++) {
      await evalJs(`[...document.querySelectorAll("button")].find((el) => el.className.includes("truncate"))?.click()`);
      await sleep(200);
      const how = await evalJs(`(() => {
        const row = document.getElementById(${JSON.stringify("notebook-row-")} + ${JSON.stringify(id)});
        if (!row) return "missing";
        row.click();
        return "row";
      })()`);
      if (how === "row") return;
    }
    throw new Error("notebook row missing " + id);
  }
  async function cards() {
    return evalJs(`document.querySelectorAll('button[aria-label^="Open page"]').length`);
  }
  async function cardsBecome(want, label) {
    for (let i = 0; i < 80; i++) {
      if ((await cards()) === want) return;
      await sleep(250);
    }
    const toast = await evalJs("document.body ? document.body.innerText.slice(0, 240) : ''");
    throw new Error(label + ": " + (await cards()) + " pages, wanted " + want + ". " + toast);
  }
  async function saved() {
    for (let i = 0; i < 80; i++) {
      const text = await evalJs(`document.querySelector("header p")?.textContent || ""`);
      if (text.startsWith("Saved")) return;
      await sleep(250);
    }
    throw new Error("move did not finish syncing");
  }

  const before = { source: await logIds(sourceId), dest: await logIds(destId) };
  if (before.source.ids.length < 1) throw new Error("source notebook has no page to move");
  const pageId = before.source.ids[0];
  const strokes = Number(paper(["strokes", before.source.file, pageId]));
  await openNotebook(destId);
  await openNotebook(sourceId);
  for (let i = 0; i < 40 && (await cards()) < before.source.ids.length; i++) await sleep(250);
  const sourceCards = await cards();
  let picked = "missing";
  for (let i = 0; i < 40 && picked !== "row"; i++) {
    picked = await evalJs(`(() => {
      const move = document.querySelector('button[aria-label="Move page 1"]');
      if (!document.body.innerText.includes("Move page to notebook")) { move?.click(); return "waiting"; }
      const row = document.getElementById(${JSON.stringify("notebook-row-")} + ${JSON.stringify(destId)});
      if (!row) return "waiting";
      row.click();
      return "row";
    })()`);
    if (picked !== "row") await sleep(250);
  }
  if (picked !== "row") throw new Error("destination row missing: " + (await evalJs(`document.body.innerText.slice(0, 240)`)));
  await cardsBecome(sourceCards - 1, "source still shows");
  await openNotebook(destId);
  await cardsBecome(before.dest.ids.length + 1, "destination shows");
  await openNotebook(sourceId);
  await cardsBecome(sourceCards - 1, "source page returned after the switch");
  await saved();
  await send("Page.reload");
  await sleep(500);
  for (let i = 0; i < 80; i++) {
    const text = await evalJs(`document.body ? document.body.innerText : ""`);
    if (/Cloud is the source of truth/.test(text)) break;
    await sleep(250);
  }
  await openNotebook(destId);
  await cardsBecome(before.dest.ids.length + 1, "destination lost the page after reload");
  await openNotebook(sourceId);
  await cardsBecome(sourceCards - 1, "source regained the page after reload");
  const after = { source: await logIds(sourceId), dest: await logIds(destId) };
  if (after.source.ids.includes(pageId) || !after.dest.ids.includes(pageId)) throw new Error("moved page is not in exactly one log");
  if (Number(paper(["strokes", after.dest.file, pageId])) !== strokes) throw new Error("moved page strokes changed");
  console.log(`move ok: ${pageId} left the source and stayed on the destination`);
} finally {
  chrome.kill("SIGKILL");
}

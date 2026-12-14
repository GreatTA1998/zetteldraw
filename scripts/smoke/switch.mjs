#!/usr/bin/env node
// Open two notebooks with pages, and an empty notebook, back and forth.
// Each settled open must show that notebook's page count and the engine digest.
import { spawn } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";

const origin = (process.env.ZD_SMOKE_ORIGIN || "https://zetteldraw.com").replace(/\/$/, "");
const cookie = process.env.ZD_SMOKE_COOKIE;
if (!cookie) throw new Error("switch smoke needs a cookie");

const port = String(9350 + Math.floor(Math.random() * 40));
const chrome = spawn("google-chrome", [
  "--headless=new", "--disable-gpu", "--no-sandbox", "--no-first-run",
  "--user-data-dir=/tmp/zd-smoke-chrome", "--remote-debugging-port=" + port,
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
    if (got.result?.exceptionDetails) {
      const detail = got.result.exceptionDetails;
      throw new Error(detail.exception?.description || detail.text || "evaluate failed");
    }
    return got.result?.result?.value;
  };
  await send("Network.enable");
  await send("Runtime.enable");
  await send("Page.enable");
  const eq = cookie.indexOf("=");
  await send("Network.setCookie", { name: cookie.slice(0, eq), value: cookie.slice(eq + 1), url: origin, path: "/" });
  await send("Page.navigate", { url: origin + "/" });
  let ready = "";
  for (let i = 0; i < 40; i++) {
    ready = await evalJs(`document.body ? document.body.innerText : ""`);
    if (/Source of truth|Sign in|did not load|Couldn't load/.test(ready)) break;
    await sleep(250);
  }
  if (!/Source of truth/.test(ready)) throw new Error(`library did not open: ${ready.slice(0, 180)}`);
  await evalJs(`localStorage.setItem("zd.columns", "8")`);

  const found = await evalJs(`(async () => {
    const notebooks = await fetch("/api/zd/notebooks").then((res) => res.json()).then((body) => body.notebooks);
    const filled = [];
    let empty = null;
    for (const notebook of notebooks) {
      const pages = await fetch("/api/zd/notebooks/" + notebook.id + "/pages");
      if (!pages.ok) continue;
      const meta = await pages.json();
      const ink = await fetch("/web/notebooks/" + notebook.id + "/ink?v=" + meta.rev);
      if (!ink.ok) continue;
      const bytes = await ink.arrayBuffer();
      const reply = await new Promise((resolve) => {
        const worker = new Worker("/engine/worker.js");
        const timer = setTimeout(() => { worker.terminate(); resolve({ ok: false }); }, 90000);
        worker.onmessage = (event) => { clearTimeout(timer); worker.terminate(); resolve(event.data); };
        worker.onerror = () => { clearTimeout(timer); worker.terminate(); resolve({ ok: false }); };
        worker.postMessage({ op: "open", id: notebook.id, bytes }, [bytes]);
      });
      if (!reply.ok) continue;
      const text = String(reply.digest || "");
      const digest = text.split("\\n").find((line) => line.startsWith("page1_sha256="));
      const row = { id: notebook.id, title: notebook.title, pages: (reply.pageIds || []).length, digest: digest ? digest.slice("page1_sha256=".length) : text };
      if (row.pages > 0 && filled.length < 2) filled.push(row);
      else if (row.pages === 0 && !empty) empty = row;
      if (filled.length === 2 && empty) break;
    }
    return { filled, empty };
  })()`);
  const forced = [process.env.ZD_SMOKE_NOTEBOOK, process.env.ZD_SMOKE_OTHER].filter(Boolean);
  const chosen = forced.length === 2
    ? await evalJs(`(async () => {
        const ids = ${JSON.stringify(forced)};
        const rows = [];
        for (const id of ids) {
          const meta = await fetch("/api/zd/notebooks/" + id + "/pages").then((res) => res.json());
          const bytes = await fetch("/web/notebooks/" + id + "/ink?v=" + meta.rev).then((res) => res.arrayBuffer());
          const reply = await new Promise((resolve, reject) => {
            const worker = new Worker("/engine/worker.js");
            worker.onmessage = (event) => { worker.terminate(); resolve(event.data); };
            worker.onerror = (event) => { worker.terminate(); reject(new Error(event.message)); };
            worker.postMessage({ op: "open", id, bytes }, [bytes]);
          });
          if (!reply.ok) throw new Error("replay failed for " + id);
          const text = String(reply.digest || "");
          const digest = text.split("\\n").find((line) => line.startsWith("page1_sha256="));
          const listed = await fetch("/api/zd/notebooks").then((res) => res.json());
          const title = (listed.notebooks || []).find((row) => row.id === id)?.title || id;
          rows.push({ id, title, pages: (reply.pageIds || []).length, digest: digest ? digest.slice("page1_sha256=".length) : text });
        }
        return rows;
      })()`)
    : found?.filled;
  if (!chosen || chosen.length < 2 || chosen.some((row) => row.pages < 1)) throw new Error("switch smoke needs two notebooks with pages");
  const [a, b] = chosen;
  console.log(`switch expect: ${a.title} ${a.pages} ${a.digest} | ${b.title} ${b.pages} ${b.digest}`);

  async function openNotebook(id) {
    await evalJs(`[...document.querySelectorAll("button")].find((el) => el.className.includes("truncate"))?.click()`);
    await sleep(150);
    const how = await evalJs(`(() => {
      const row = document.getElementById(${JSON.stringify("notebook-row-")} + ${JSON.stringify(id)});
      if (row) { row.click(); return "row"; }
      const scratch = [...document.querySelectorAll("button")].find((el) => el.textContent === "Scratchpad");
      if (${JSON.stringify(id)} === "scratchpad" && scratch) { scratch.click(); return "scratch"; }
      return "missing";
    })()`);
    if (how === "missing") throw new Error("notebook row missing: " + id);
  }

  async function settle(expect) {
    const started = Date.now();
    let last = null;
    while (Date.now() - started < 90000) {
      last = await evalJs(`(() => {
        const text = document.body.innerText;
        return {
          title: [...document.querySelectorAll("button")].find((el) => el.className.includes("truncate"))?.textContent || "",
          cards: document.querySelectorAll('button[aria-label^="Open page"]').length,
          digest: document.documentElement.dataset.paperDigest || "",
          pages: document.documentElement.dataset.paperPages || "",
          error: /Couldn't load the library/.test(text),
          empty: /No pages in /.test(text),
          snippet: text.replace(/\\s+/g, " ").slice(0, 180),
        };
      })()`);
      if (last.error) throw new Error(`${expect.title} showed a library error: ${last.snippet}`);
      if (expect.pages === 0 && last.empty && last.digest === expect.digest && Number(last.pages) === 0) return last;
      if (expect.pages > 0 && last.cards === expect.pages && last.digest === expect.digest && Number(last.pages) === expect.pages) return last;
      await sleep(250);
    }
    throw new Error(`${expect.title} did not settle: ${JSON.stringify(last)}`);
  }

  for (const notebook of [a, b, a, b]) {
    await openNotebook(notebook.id);
    const got = await settle(notebook);
    console.log(`switch ok: ${notebook.title} pages ${got.cards} digest ${got.digest}`);
  }
  for (let round = 0; round < 3; round++) {
    await openNotebook(a.id);
    await sleep(80);
    await openNotebook(b.id);
    await sleep(80);
  }
  await openNotebook(a.id);
  await settle(a);
  await openNotebook(b.id);
  await settle(b);
  console.log(`rapid switch ok: ${a.title} ${a.pages}, ${b.title} ${b.pages}`);
  if (found.empty) {
    await openNotebook(found.empty.id);
    await settle(found.empty);
    await openNotebook(a.id);
    await settle(a);
    console.log(`empty switch ok: ${found.empty.title} then ${a.title}`);
  }
} finally {
  chrome.kill("SIGKILL");
}

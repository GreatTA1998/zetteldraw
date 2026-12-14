#!/usr/bin/env node
// Read the signed-in library and require every page card, plus ink on the last thumbnail.
import { spawn } from "node:child_process";
import { setTimeout as sleep } from "node:timers/promises";

const origin = (process.env.ZD_SMOKE_ORIGIN || "https://zetteldraw.com").replace(/\/$/, "");
const cookie = process.env.ZD_SMOKE_COOKIE;
const notebook = process.env.ZD_SMOKE_NOTEBOOK;
const expectPages = Number(process.env.ZD_SMOKE_PAGES || 0);
if (!cookie || !notebook || expectPages < 2) throw new Error("page smoke needs a cookie, notebook, and page count");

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
  await evalJs(`localStorage.setItem("zd.notebook", ${JSON.stringify(JSON.stringify(notebook))}); localStorage.setItem("zd.columns", "8")`);
  await send("Page.navigate", { url: origin + "/" });
  let cards = 0;
  let text = "";
  for (let i = 0; i < 80; i++) {
    cards = await evalJs(`document.querySelectorAll('button[aria-label^="Open page"]').length`);
    if (cards >= expectPages) break;
    await sleep(500);
  }
  text = await evalJs(`document.body.innerText`);
  if (cards !== expectPages) throw new Error(`page cards ${cards}, expected ${expectPages}: ${text.slice(0, 180)}`);
  const status = await evalJs(`document.body.innerText`);
  if (/fresh device restore|ready for restore/i.test(status)) throw new Error("restore wording is on the library");
  await evalJs(`document.querySelector('button[aria-label="Open page ${expectPages} of ${expectPages}"]')?.scrollIntoView()`);
  let ink = 0;
  for (let i = 0; i < 40; i++) {
    ink = await evalJs(`(() => {
      const cards = [...document.querySelectorAll('button[aria-label^="Open page"]')].slice(1);
      let best = 0;
      for (const card of cards) {
        const canvas = card.querySelector("canvas");
        if (!canvas || !canvas.width) continue;
        const data = canvas.getContext("2d").getImageData(0, 0, canvas.width, canvas.height).data;
        let n = 0;
        for (let p = 0; p < data.length; p += 16) if (data[p] < 250 || data[p + 1] < 250 || data[p + 2] < 250) n++;
        if (n > best) best = n;
      }
      return best;
    })()`);
    if (ink > 8) break;
    await sleep(250);
  }
  if (ink <= 8) throw new Error(`later page thumbnail has no ink (${ink})`);
  await evalJs(`document.querySelector('button[aria-label="Open page ${expectPages} of ${expectPages}"]')?.click()`);
  let title = "";
  for (let i = 0; i < 20; i++) {
    title = await evalJs(`document.querySelector("[role=dialog]")?.innerText || ""`);
    if (title.includes(`· ${expectPages}`)) break;
    await sleep(200);
  }
  if (!title.includes(`· ${expectPages}`)) throw new Error("opened notebook did not show the last page");
  ws.close();
  console.log(`pages ok: ${expectPages} cards, later thumbnail ink ${ink}`);
} finally {
  chrome.kill();
}

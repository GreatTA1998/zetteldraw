#!/usr/bin/env node
// Boox paper writes through the same log routes the web uses, then the web
// draws through the resident engine. Throwaway account only.
// ZD_SMOKE_ORIGIN defaults to https://zetteldraw.com and may be a preview origin.
import { createHmac, randomUUID } from "node:crypto";
import { execFileSync, spawn } from "node:child_process";
import { mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { setTimeout as sleep } from "node:timers/promises";

const origin = (process.env.ZD_SMOKE_ORIGIN || "https://zetteldraw.com").replace(/\/$/, "");
const here = dirname(fileURLToPath(import.meta.url));
function envValue(name, fileName) {
  if (process.env[name]) return process.env[name];
  const file = process.env[fileName];
  if (!file) throw new Error(`${name} or ${fileName} is required`);
  const line = readFileSync(file, "utf8").split("\n").find((row) => row.startsWith(`${name}=`));
  if (!line) throw new Error(`${name} missing`);
  return line.slice(line.indexOf("=") + 1).trim().replace(new RegExp(`^${name}=`), "");
}
const secret = envValue("SESSION_SECRET", "ZD_SESSION_SECRET_FILE").replace(/^SESSION_SECRET=/, "");
const payload = Buffer.from(JSON.stringify({ sub: "staging-throwaway-gate0-20261213", email: null, exp: Math.floor(Date.now() / 1000) + 3600 })).toString("base64url");
const token = `zd1.${payload}.${Buffer.from(createHmac("sha256", secret).update(payload).digest()).toString("base64url")}`;
const cookie = `zd_token=${token}`;
const cache = join(tmpdir(), "zd-sync");
mkdirSync(cache, { recursive: true });
const paperDir = join(cache, "classes");
mkdirSync(paperDir, { recursive: true });
const paperClasses = join(here, "../../app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes");
const onyx = process.env.ZD_ONYX_BASE_JAR || "/tmp/onyx-base.jar";
execFileSync("javac", ["-cp", `${paperClasses}:${onyx}`, "-d", paperDir, join(here, "PaperCli.java"), join(here, "android/graphics/RectF.java"), join(here, "android/graphics/Color.java")]);
function paper(args) {
  return execFileSync("java", ["-cp", `${paperDir}:${paperClasses}:${onyx}`, "com.zetteldraw.penpoc.PaperCli", ...args], { encoding: "utf8" }).trim();
}

async function call(path, body) {
  if (body) {
    const res = await fetch(`${origin}/api/zd/${path}`, {
      method: "POST",
      headers: { cookie, "sec-fetch-site": "same-origin", "content-type": "application/json" },
      body: JSON.stringify(body),
    });
    if (!res.ok) throw new Error(`${path} ${res.status}: ${(await res.text()).slice(0, 160)}`);
    return res.json();
  }
  let res;
  let text = "";
  for (let i = 0; i < 4; i++) {
    res = await fetch(`${origin}/api/zd/${path}`, { headers: { cookie, "sec-fetch-site": "same-origin" } });
    if (res.ok || (res.status !== 500 && res.status !== 502 && res.status !== 503)) break;
    text = await res.text();
    await sleep(400 * (i + 1));
  }
  if (!res.ok) throw new Error(`${path} ${res.status}: ${(text || (await res.text())).slice(0, 160)}`);
  return res.json();
}

async function ink(notebookId) {
  const meta = await call(`notebooks/${notebookId}/pages`);
  let res;
  for (let i = 0; i < 4; i++) {
    res = await fetch(`${origin}/web/notebooks/${notebookId}/ink?v=${meta.rev}`, { headers: { cookie } });
    if (res.ok || (res.status !== 500 && res.status !== 502 && res.status !== 503)) break;
    await sleep(400 * (i + 1));
  }
  if (!res.ok) throw new Error(`ink ${notebookId} ${res.status}`);
  const file = join(cache, notebookId + ".zdl");
  writeFileSync(file, Buffer.from(await res.arrayBuffer()));
  return { meta, file };
}

async function commit(notebookId, bytes, hash, rev) {
  const res = await fetch(`${origin}/api/zd/notebooks/${notebookId}/log`, {
    method: "POST",
    headers: {
      cookie,
      "sec-fetch-site": "same-origin",
      "content-type": "application/octet-stream",
      "x-base-hash": hash,
      "x-base-rev": String(rev),
    },
    body: bytes,
  });
  if (!res.ok) throw new Error(`commit ${res.status}: ${(await res.text()).slice(0, 160)}`);
}

function strokes(file, pageId) {
  return Number(paper(["strokes", file, pageId]));
}

const writer = await call("writer");
if (writer.state !== "cloud_live") throw new Error(`sync needs a cloud lease, got ${writer.state}`);
// Fresh notebook on the throwaway account only. Do not open or edit other notebooks.
const title = `smoke-sync-${randomUUID().slice(0, 8)}`;
const empty = join(cache, "empty.zdl");
paper(["empty", empty, "1264", "1420"]);
paper(["blank", empty, empty]);
const created = await call("notebooks", {
  title,
  parent_id: null,
  slice_height: 1420,
  log_b64: readFileSync(empty).toString("base64"),
});
const book = { id: created.notebook_id, title: created.title || title };
const before = await ink(book.id);
const pageId = paper(["ids", before.file]).split("\n")[0];
if (!pageId) throw new Error("notebook has no page");
const booxId = `boox-${randomUUID()}`;
const drawn = join(cache, "boox.zdl");
paper(["draw", before.file, pageId, booxId, drawn]);
await commit(book.id, readFileSync(drawn), before.meta.ink_hash, before.meta.rev);
const pulled = await ink(book.id);
if (paper(["has", pulled.file, pageId, booxId]) !== "1") throw new Error("Boox stroke missing from the pulled log");
console.log("boox stroke reached the pull");

const port = String(9610 + Math.floor(Math.random() * 20));
const chrome = spawn("google-chrome", [
  "--headless=new", "--disable-gpu", "--no-sandbox", "--no-first-run",
  "--user-data-dir=/tmp/zd-sync-chrome-" + port, "--remote-debugging-port=" + port,
  "--window-size=1400,900", "about:blank",
], { stdio: "ignore" });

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
  const evaluate = async (expression) => {
    const got = await send("Runtime.evaluate", { expression, awaitPromise: true, returnByValue: true });
    // Reload destroys the execution context; the next poll sees the new page.
    if (!got.result || got.error) return undefined;
    if (got.result.exceptionDetails) throw new Error(got.result.exceptionDetails.exception?.description || got.result.exceptionDetails.text);
    return got.result.result?.value;
  };
  await send("Network.enable");
  await send("Network.setCookie", { name: "zd_token", value: token, url: origin, path: "/" });
  await send("Page.enable");
  await send("Page.navigate", { url: origin + "/" });
  const until = async (expression, label) => {
    for (let i = 0; i < 80; i++) {
      const value = await evaluate(expression);
      if (value) return value;
      await sleep(250);
    }
    const text = await evaluate("document.body ? document.body.innerText.slice(0, 240) : ''");
    throw new Error(label + ": " + text);
  };
  await until(`document.body && (document.body.innerText.includes("Scratchpad") || document.body.innerText.includes(${JSON.stringify(book.title)}))`, "library did not open");
  await evaluate(`(() => {
    const current = [...document.querySelectorAll("button")].find((el) => /Scratchpad|smoke-|Notebooks/.test(el.textContent || ""));
    if (!current) throw new Error("notebook menu missing");
    current.click();
    return true;
  })()`);
  await until(`document.body && document.body.innerText.includes(${JSON.stringify(book.title)})`, "library did not list the notebook");
  await evaluate(`(() => {
    const row = [...document.querySelectorAll("button")].find((el) => (el.textContent || "").trim() === ${JSON.stringify(book.title)});
    if (!row) throw new Error("notebook control missing");
    row.click();
    return true;
  })()`);
  const dark = `(() => {
    const canvas = [...document.querySelectorAll("canvas")].sort((a, b) => b.width - a.width)[0];
    if (!canvas || canvas.width < 200) return 0;
    const data = canvas.getContext("2d").getImageData(0, 0, canvas.width, canvas.height).data;
    let n = 0;
    for (let i = 0; i < data.length; i += 16) if (data[i + 3] > 10 && data[i] < 40 && data[i + 1] < 40 && data[i + 2] < 40) n++;
    return n;
  })()`;
  await until(`document.querySelector("canvas") && ${dark} > 0`, "notebook ink did not paint");
  await evaluate(`(() => {
    const card = [...document.querySelectorAll("button")].find((el) => el.querySelector("canvas"));
    if (!card) throw new Error("page card missing");
    card.click();
    return true;
  })()`);
  await until(`document.querySelector("[aria-label='Draw on this page']") && ${dark} > 0`, "Boox stroke is not visible on the web page");
  console.log("boox stroke visible on web");
  const canvasBox = await until(`(() => {
    const canvas = document.querySelector("[aria-label='Draw on this page']");
    if (!canvas) return null;
    const box = canvas.getBoundingClientRect();
    return box.width > 100 ? { x: box.left, y: box.top, w: box.width, h: box.height } : null;
  })()`, "drawing canvas missing");
  const x0 = canvasBox.x + canvasBox.w * 0.2;
  const y0 = canvasBox.y + canvasBox.h * 0.3;
  const x1 = canvasBox.x + canvasBox.w * 0.7;
  const y1 = canvasBox.y + canvasBox.h * 0.55;
  await send("Input.dispatchMouseEvent", { type: "mousePressed", x: x0, y: y0, button: "left", clickCount: 1 });
  await send("Input.dispatchMouseEvent", { type: "mouseMoved", x: (x0 + x1) / 2, y: (y0 + y1) / 2, button: "left" });
  await send("Input.dispatchMouseEvent", { type: "mouseMoved", x: x1, y: y1, button: "left" });
  await send("Input.dispatchMouseEvent", { type: "mouseReleased", x: x1, y: y1, button: "left", clickCount: 1 });
  const beforeWeb = strokes(pulled.file, pageId);
  let after = null;
  for (let i = 0; i < 40; i++) {
    await sleep(250);
    after = await ink(book.id);
    if (strokes(after.file, pageId) > beforeWeb) break;
  }
  if (!after || strokes(after.file, pageId) <= beforeWeb) throw new Error("web stroke missing from the Boox pull");
  console.log("web stroke reached the Boox pull");
  await send("Page.reload");
  await sleep(500);
  await until(`document.body && document.body.innerText.includes(${JSON.stringify(book.title)}) && !!document.querySelector("canvas")`, "reload did not reopen the notebook");
  await evaluate(`(() => {
    const card = [...document.querySelectorAll("button")].find((el) => el.querySelector("canvas"));
    if (!card) throw new Error("page card missing after reload");
    card.click();
    return true;
  })()`);
  await until(`!!document.querySelector("[aria-label='Draw on this page']")`, "reload did not reopen the page");
  const still = await evaluate(`(() => {
    const canvas = document.querySelector("[aria-label='Draw on this page']");
    if (!canvas || canvas.width < 200) return 0;
    const data = canvas.getContext("2d").getImageData(0, 0, canvas.width, canvas.height).data;
    let n = 0;
    for (let i = 0; i < data.length; i += 16) if (data[i] < 250 || data[i + 1] < 250 || data[i + 2] < 250) n++;
    return n;
  })()`);
  if (!still) throw new Error("stroke disappeared after reload");
  console.log("web stroke still there after reload");
} finally {
  chrome.kill();
}
console.log("sync ok " + origin);

#!/usr/bin/env node
// Same op sequence on the Boox paper and on the web path. Throwaway logs only.
import { createHash, createHmac, randomUUID } from "node:crypto";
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
const cache = join(tmpdir(), "zd-matrix");
mkdirSync(cache, { recursive: true });
const paperDir = join(cache, "classes");
mkdirSync(paperDir, { recursive: true });
const paperClasses = join(here, "../../app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes");
const onyx = process.env.ZD_ONYX_BASE_JAR || "/tmp/onyx-base.jar";
execFileSync("javac", ["-cp", `${paperClasses}:${onyx}`, "-d", paperDir, join(here, "PaperCli.java")]);
function paper(args) {
  return execFileSync("java", ["-cp", `${paperDir}:${paperClasses}:${onyx}`, "com.zetteldraw.penpoc.PaperCli", ...args], { encoding: "utf8" }).trim();
}
async function call(path, body) {
  let res;
  let text = "";
  for (let i = 0; i < 4; i++) {
    res = await fetch(`${origin}/api/zd/${path}`, {
      method: body ? "POST" : "GET",
      headers: { cookie, "sec-fetch-site": "same-origin", ...(body ? { "content-type": "application/json" } : {}) },
      body: body ? JSON.stringify(body) : undefined,
    });
    if (res.ok || (res.status !== 500 && res.status !== 502 && res.status !== 503)) break;
    text = await res.text();
    await sleep(400 * (i + 1));
  }
  if (!res.ok) throw new Error(`${path} ${res.status}: ${(text || await res.text()).slice(0, 160)}`);
  return res.json();
}
async function ensureScratch() {
  const pages = await fetch(`${origin}/api/zd/notebooks/scratchpad/pages`, { headers: { cookie } });
  if (pages.ok) return;
  const lines = readFileSync(process.env.ZD_DATABASE_URL_FILE, "utf8").split("\n");
  const line = lines.find((row) => row.startsWith("DATABASE_URL_POOLER=")) || lines.find((row) => row.startsWith("DATABASE_URL="));
  const database = (process.env.DATABASE_URL_POOLER || process.env.DATABASE_URL || line.slice(line.indexOf("=") + 1)).trim();
  const inkEnv = Object.fromEntries(readFileSync(process.env.ZD_INK_ENV_FILE, "utf8").split("\n").filter((row) => row.includes("=")).map((row) => {
    const cut = row.indexOf("=");
    return [row.slice(0, cut), row.slice(cut + 1).trim()];
  }));
  const file = join(cache, "scratch-empty.zdl");
  paper(["empty", file, "1264", "1420"]);
  const bytes = readFileSync(file);
  const hash = createHash("sha256").update(bytes).digest("hex");
  const put = await fetch(`${inkEnv.INK_WORKER_URL.replace(/\/$/, "")}/ink/${hash}`, {
    method: "PUT",
    headers: { authorization: `Bearer ${inkEnv.INK_TOKEN}`, "content-type": "application/octet-stream" },
    body: bytes,
  });
  if (put.status !== 201 && put.status !== 204) throw new Error(`scratchpad ink put ${put.status}`);
  const id = randomUUID();
  const now = Date.now();
  execFileSync("psql", [database, "-v", "ON_ERROR_STOP=1", "-c", `insert into notebook_logs (id, notebook_id, ink_hash, ink_bytes, slice_height, conflict_of, created_at, updated_at, deleted_at, rev) values ('${id}', null, '${hash}', ${bytes.byteLength}, 1420, null, ${now}, ${now}, null, nextval('sync_rev')); insert into row_owners (table_name, row_id, user_id) values ('notebook_logs', '${id}', 'staging-throwaway-gate0-20261213') on conflict do nothing;`], { stdio: "ignore" });
  const again = await fetch(`${origin}/api/zd/notebooks/scratchpad/pages`, { headers: { cookie } });
  if (!again.ok) throw new Error(`scratchpad pages ${again.status}`);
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
  return { meta, file, digest: paper(["digest", file]) };
}
function same(label, left, right) {
  if (left !== right) throw new Error(`${label}\n${left}\n${right}`);
}
function idsOf(digest) {
  return digest ? digest.split("\n").map((line) => line.split(" ")[0]) : [];
}
async function movePage(fromId, toId, pageId) {
  const from = await ink(fromId);
  const to = await ink(toId);
  if (!idsOf(from.digest).includes(pageId) || idsOf(to.digest).includes(pageId)) {
    throw new Error(`cannot move ${pageId} from ${fromId} to ${toId}`);
  }
  const fromOut = join(cache, "move-from.zdl");
  const toOut = join(cache, "move-to.zdl");
  paper(["move", from.file, to.file, pageId, fromOut, toOut]);
  const fromBytes = readFileSync(fromOut);
  const toBytes = readFileSync(toOut);
  const res = await fetch(`${origin}/api/zd/notebooks/${fromId}/move`, {
    method: "POST",
    headers: {
      cookie,
      "sec-fetch-site": "same-origin",
      "content-type": "application/octet-stream",
      "x-base-hash": from.meta.ink_hash,
      "x-base-rev": String(from.meta.rev),
      "x-dest-notebook": toId,
      "x-dest-hash": to.meta.ink_hash,
      "x-dest-rev": String(to.meta.rev),
      "x-dest-bytes": String(toBytes.byteLength),
    },
    body: Buffer.concat([toBytes, fromBytes]),
  });
  if (!res.ok) throw new Error(`move ${pageId} ${res.status}`);
}

const port = String(9490 + Math.floor(Math.random() * 20));
const chrome = spawn("google-chrome", [
  "--headless=new", "--disable-gpu", "--no-sandbox", "--no-first-run",
  "--user-data-dir=/tmp/zd-matrix-chrome", "--remote-debugging-port=" + port,
  "--window-size=1400,900", "about:blank",
], { stdio: "ignore" });

try {
  const writer = await call("writer");
  if (writer.state !== "cloud_live") throw new Error(`matrix needs a cloud lease, got ${writer.state}`);
  await ensureScratch();
  const books = (await call("notebooks")).notebooks.filter((row) => /^smoke-\d\d$/.test(row.title));
  const source = books.find((row) => row.title === "smoke-00");
  const dest = books.find((row) => row.title === "smoke-01");
  if (!source || !dest) throw new Error("seed smoke-00 and smoke-01 first");
  const home = ["9e304f68-cc6c-443d-a1a6-1bbfffbcb6ee", "3a9406c2-94b3-491c-91b4-37f19c7af019"];
  for (const fromId of ["scratchpad", dest.id]) {
    for (const pageId of idsOf((await ink(fromId)).digest)) {
      if (idsOf((await ink(source.id)).digest).length >= 2) break;
      if (home.includes(pageId)) await movePage(fromId, source.id, pageId);
    }
  }
  const blank = (digest) => digest.split("\n").some((line) => line && line.split(" ")[1] === "0");
  for (const book of [source, dest]) {
    const now = await ink(book.id);
    if (!blank(now.digest)) continue;
    const seeded = join(cache, book.id + "-seed.zdl");
    paper(["seed", now.file, seeded]);
    const bytes = readFileSync(seeded);
    const res = await fetch(`${origin}/api/zd/notebooks/${book.id}/log`, {
      method: "POST",
      headers: {
        cookie,
        "sec-fetch-site": "same-origin",
        "content-type": "application/octet-stream",
        "x-base-hash": now.meta.ink_hash,
        "x-base-rev": String(now.meta.rev),
      },
      body: bytes,
    });
    if (!res.ok) throw new Error(`seed ${book.title} ${res.status}`);
  }
  const start = { source: await ink(source.id), dest: await ink(dest.id) };
  writeFileSync(join(cache, "source-start.zdl"), readFileSync(start.source.file));
  writeFileSync(join(cache, "dest-start.zdl"), readFileSync(start.dest.file));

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
  await send("Network.setCookie", { name: "zd_token", value: token, url: origin, path: "/" });
  async function ready() {
    for (let i = 0; i < 80; i++) {
      const text = await evalJs(`document.body ? document.body.innerText : ""`);
      if (/Cloud is the source of truth/.test(text)) return;
      await sleep(250);
    }
    throw new Error("library did not reach the cloud lease");
  }
  async function openMenu() {
    for (let i = 0; i < 20; i++) {
      await evalJs(`[...document.querySelectorAll("button")].find((el) => el.className.includes("truncate"))?.click()`);
      await sleep(200);
      if (await evalJs(`!!document.getElementById("notebook-row-${source.id}")`)) return;
    }
    throw new Error("notebook menu did not open");
  }
  async function openNotebook(id) {
    await openMenu();
    await evalJs(`document.getElementById(${JSON.stringify("notebook-row-")} + ${JSON.stringify(id)})?.click()`);
    await sleep(200);
  }
  async function cards() {
    return evalJs(`document.querySelectorAll('button[aria-label^="Open page"]').length`);
  }
  async function cardsBecome(want, label) {
    for (let i = 0; i < 80; i++) {
      if ((await cards()) === want) return;
      await sleep(250);
    }
    throw new Error(`${label}: ${await cards()} pages, wanted ${want} :: ${String(await evalJs("document.body.innerText")).slice(0, 240)}`);
  }
  async function saved() {
    for (let i = 0; i < 120; i++) {
      const text = await evalJs(`document.querySelector("header p")?.textContent || ""`);
      if (text.startsWith("Saved")) return;
      await sleep(250);
    }
    throw new Error("edit did not finish syncing: " + (await evalJs(`document.body ? document.body.innerText.slice(0, 220) : ""`)));
  }
  async function clickText(text) {
    for (let i = 0; i < 120; i++) {
      const ok = await evalJs(`(() => { const el = [...document.querySelectorAll("button")].find((node) => node.textContent.trim() === ${JSON.stringify(text)}); el?.click(); return !!el; })()`);
      if (ok) return;
      await sleep(100);
    }
    throw new Error("missing button " + text);
  }

  await send("Page.navigate", { url: origin + "/" });
  await ready();
  await openNotebook(source.id);
  const sourceCards = idsOf(start.source.digest).length;
  await cardsBecome(sourceCards, "source open");

  const order = idsOf(start.source.digest);
  if (order.length < 2) throw new Error("reorder needs two pages on smoke-00");
  if (order.length > 1) {
    const box = await evalJs(`(() => {
      const cards = [...document.querySelectorAll("[draggable=true]")];
      const a = cards[1].getBoundingClientRect();
      const b = cards[0].getBoundingClientRect();
      return { x1: a.left + a.width / 2, y1: a.top + a.height / 2, x2: b.left + b.width / 2, y2: b.top + b.height / 2 };
    })()`);
    await send("Input.dispatchMouseEvent", { type: "mouseMoved", x: box.x1, y: box.y1 });
    await send("Input.dispatchMouseEvent", { type: "mousePressed", x: box.x1, y: box.y1, button: "left", buttons: 1, clickCount: 1 });
    await send("Input.dispatchMouseEvent", { type: "mouseMoved", x: box.x2, y: box.y2, button: "left", buttons: 1 });
    await send("Input.dispatchMouseEvent", { type: "mouseReleased", x: box.x2, y: box.y2, button: "left", buttons: 0, clickCount: 1 });
    await sleep(400);
    await saved();
    if ((await ink(source.id)).digest === start.source.digest) throw new Error("reorder did not change the paper");
    const oracle = join(cache, "reorder-oracle.zdl");
    paper(["reorder", join(cache, "source-start.zdl"), order[1], order[0], oracle]);
    same("reorder digest", paper(["digest", oracle]), (await ink(source.id)).digest);
    console.log("reorder matches the paper");
  }

  const beforeMove = { source: await ink(source.id), dest: await ink(dest.id) };
  const moved = idsOf(beforeMove.source.digest)[0];
  const strokes = beforeMove.source.digest.split("\n").find((line) => line.startsWith(moved));
  await openNotebook(dest.id);
  await cardsBecome(idsOf(beforeMove.dest.digest).length, "destination opened before the move");
  await openNotebook(source.id);
  await cardsBecome(idsOf(beforeMove.source.digest).length, "source after destination was opened");
  await evalJs(`document.querySelector('button[aria-label="Move page 1"]')?.click()`);
  for (let i = 0; i < 40; i++) {
    if (await evalJs(`!!document.getElementById("notebook-row-${dest.id}") && document.body.innerText.includes("Move page to notebook")`)) break;
    await sleep(250);
  }
  await evalJs(`document.getElementById("notebook-row-${dest.id}")?.click()`);
  await cardsBecome(idsOf(beforeMove.source.digest).length - 1, "source after move");
  await openNotebook(dest.id);
  await cardsBecome(idsOf(beforeMove.dest.digest).length + 1, "destination after move");
  const destPages = idsOf(beforeMove.dest.digest).length + 1;
  await evalJs(`document.querySelector('button[aria-label="Open page ${destPages} of ${destPages}"]')?.scrollIntoView({ block: "center" })`);
  let movedInk = { width: 0, nonwhite: 0 };
  for (let i = 0; i < 40; i++) {
    movedInk = await evalJs(`(() => {
      const card = document.querySelector('button[aria-label="Open page ${destPages} of ${destPages}"]');
      const canvas = card && card.querySelector("canvas");
      if (!canvas || canvas.width < 400) return { width: canvas ? canvas.width : 0, nonwhite: 0 };
      const data = canvas.getContext("2d").getImageData(0, 0, canvas.width, canvas.height).data;
      let n = 0;
      for (let p = 0; p < data.length; p += 16) if (data[p] < 250 || data[p + 1] < 250 || data[p + 2] < 250) n++;
      return { width: canvas.width, nonwhite: n, pixels: canvas.width * canvas.height };
    })()`);
    if (movedInk.width >= 400 && movedInk.nonwhite > 8 && movedInk.nonwhite < movedInk.pixels) break;
    await sleep(250);
  }
  if (movedInk.width < 400 || movedInk.nonwhite <= 8 || movedInk.nonwhite >= movedInk.pixels) {
    throw new Error(`moved page on the destination is blank (${JSON.stringify(movedInk)})`);
  }
  await evalJs(`document.querySelector('button[aria-label="Open page ${destPages} of ${destPages}"]')?.click()`);
  let viewer = "";
  for (let i = 0; i < 40; i++) {
    viewer = await evalJs(`document.querySelector("[role=dialog]")?.innerText || ""`);
    if (viewer.includes("Blank page") || (viewer.includes(`· ${destPages}`) && !viewer.includes("Loading ink"))) break;
    await sleep(250);
  }
  if (!viewer.includes(`· ${destPages}`) || viewer.includes("Blank page") || viewer.includes("Loading ink")) {
    throw new Error("moved page viewer is blank: " + viewer.slice(0, 180));
  }
  await send("Input.dispatchKeyEvent", { type: "keyDown", key: "Escape", windowsVirtualKeyCode: 27 });
  await send("Input.dispatchKeyEvent", { type: "keyUp", key: "Escape", windowsVirtualKeyCode: 27 });
  await sleep(300);
  await openNotebook(source.id);
  await openNotebook(dest.id);
  await cardsBecome(idsOf(beforeMove.dest.digest).length + 1, "destination after switch back");
  await evalJs(`document.querySelector('button[aria-label="Open page ${destPages} of ${destPages}"]')?.scrollIntoView({ block: "center" })`);
  movedInk = { width: 0, nonwhite: 0, pixels: 0 };
  for (let i = 0; i < 40; i++) {
    movedInk = await evalJs(`(() => {
      const card = document.querySelector('button[aria-label="Open page ${destPages} of ${destPages}"]');
      const canvas = card && card.querySelector("canvas");
      if (!canvas || canvas.width < 400) return { width: canvas ? canvas.width : 0, nonwhite: 0, pixels: 0 };
      const data = canvas.getContext("2d").getImageData(0, 0, canvas.width, canvas.height).data;
      let n = 0;
      for (let p = 0; p < data.length; p += 16) if (data[p] < 250 || data[p + 1] < 250 || data[p + 2] < 250) n++;
      return { width: canvas.width, nonwhite: n, pixels: canvas.width * canvas.height };
    })()`);
    if (movedInk.width >= 400 && movedInk.nonwhite > 8 && movedInk.nonwhite < movedInk.pixels) break;
    await sleep(250);
  }
  if (movedInk.width < 400 || movedInk.nonwhite <= 8 || movedInk.nonwhite >= movedInk.pixels) throw new Error("moved page blank after A-B-A-B");
  await openNotebook(source.id);
  await cardsBecome(idsOf(beforeMove.source.digest).length - 1, "source after switch");
  await saved();
  await send("Page.reload");
  await ready();
  await openNotebook(dest.id);
  await cardsBecome(idsOf(beforeMove.dest.digest).length + 1, "destination after reload");
  await openNotebook(source.id);
  await cardsBecome(idsOf(beforeMove.source.digest).length - 1, "source after reload");
  const afterMove = { source: await ink(source.id), dest: await ink(dest.id) };
  const srcOut = join(cache, "move-src.zdl");
  const dstOut = join(cache, "move-dst.zdl");
  writeFileSync(join(cache, "move-src-in.zdl"), readFileSync(beforeMove.source.file));
  writeFileSync(join(cache, "move-dst-in.zdl"), readFileSync(beforeMove.dest.file));
  paper(["move", join(cache, "move-src-in.zdl"), join(cache, "move-dst-in.zdl"), moved, srcOut, dstOut]);
  same("move source digest", paper(["digest", srcOut]), afterMove.source.digest);
  same("move dest digest", paper(["digest", dstOut]), afterMove.dest.digest);
  if (idsOf(afterMove.source.digest).includes(moved) || idsOf(afterMove.dest.digest).filter((id) => id === moved).length !== 1) throw new Error("moved page is not in exactly one notebook");
  if (idsOf(beforeMove.dest.digest).includes(moved)) throw new Error("destination already held the page before the move");
  if (afterMove.dest.digest.split("\n").find((line) => line.startsWith(moved))?.split(" ")[1] !== strokes.split(" ")[1]) throw new Error("move changed the stroke count");
  console.log("cross-notebook move matches the paper");

  const links = (await call(`notebooks/${dest.id}/pages`)).links || [];
  if (!links.length) console.log("link: web has no create-link operation; no existing link to follow");
  else {
    const live = new Set([...idsOf(afterMove.source.digest), ...idsOf(afterMove.dest.digest), ...idsOf((await ink("scratchpad")).digest)]);
    if (links.some((link) => !live.has(link.source_id) && !live.has(link.target_id))) throw new Error("link points at a missing page");
    console.log("existing links still name a live page");
  }

  const beforeDelete = idsOf(afterMove.source.digest).length;
  if (beforeDelete < 1) throw new Error("delete needs a page left on the source");
  await cardsBecome(beforeDelete, "source before delete");
  for (let i = 0; i < 80; i++) {
    if (await evalJs(`!!document.querySelector('button[aria-label="Delete page 1"]')`)) break;
    await sleep(250);
  }
  if (!(await evalJs(`!!document.querySelector('button[aria-label="Delete page 1"]')`))) throw new Error("delete button missing");
  await evalJs(`document.querySelector('button[aria-label="Delete page 1"]')?.click()`);
  let sawUndo = false;
  for (let i = 0; i < 80; i++) {
    sawUndo = await evalJs(`[...document.querySelectorAll("button")].some((node) => node.textContent.trim() === "Undo")`);
    if (sawUndo) break;
    await sleep(250);
  }
  if (!sawUndo) throw new Error("undo missing :: " + String(await evalJs("document.body.innerText")).slice(0, 280));
  await clickText("Undo");
  await cardsBecome(idsOf(afterMove.source.digest).length, "undo restored the page");
  await saved();
  same("undo digest", afterMove.source.digest, (await ink(source.id)).digest);
  console.log("delete and undo restore the paper digest");

  await openNotebook(source.id);
  await openMenu();
  await clickText("Rename");
  await evalJs(`(() => { const input = document.querySelector('input[aria-label="Notebook name"]'); const set = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value").set; set.call(input, "smoke-matrix"); input.dispatchEvent(new Event("input", { bubbles: true })); })()`);
  await clickText("Save");
  let renamed = "";
  for (let i = 0; i < 40; i++) {
    renamed = (await call("notebooks")).notebooks.find((row) => row.id === source.id)?.title || "";
    if (renamed === "smoke-matrix") break;
    await sleep(250);
  }
  if (renamed !== "smoke-matrix") throw new Error("rename did not stick: " + renamed);
  same("rename left the log", afterMove.source.digest, (await ink(source.id)).digest);
  await call(`notebooks/${source.id}/rename`, { title: "smoke-00" });
  console.log("rename matches the stored title and leaves the paper");

  const parentBefore = (await call("notebooks")).notebooks.find((row) => row.id === dest.id)?.parent_id ?? null;
  await openNotebook(dest.id);
  await openMenu();
  await clickText("Place under");
  await evalJs(`document.getElementById("notebook-row-${source.id}")?.click()`);
  let parent = null;
  for (let i = 0; i < 40; i++) {
    parent = (await call("notebooks")).notebooks.find((row) => row.id === dest.id)?.parent_id ?? null;
    if (parent === source.id) break;
    await sleep(250);
  }
  if (parent !== source.id) throw new Error("place did not nest the notebook");
  same("place left the log", afterMove.dest.digest, (await ink(dest.id)).digest);
  await call(`notebooks/${dest.id}/place`, { parent_id: parentBefore, before_id: null });
  console.log("notebook place matches the stored parent and leaves the paper");

  await openNotebook(dest.id);
  await openMenu();
  await clickText("Archive");
  let archived = false;
  for (let i = 0; i < 40; i++) {
    archived = Boolean((await call("notebooks")).notebooks.find((row) => row.id === dest.id)?.archived);
    if (archived) break;
    await sleep(250);
  }
  if (!archived) throw new Error("archive did not stick");
  same("archive left the log", afterMove.dest.digest, (await ink(dest.id)).digest);
  await call(`notebooks/${dest.id}/archive`, { archived: false });
  console.log("archive matches the stored flag and leaves the paper");

  await openMenu();
  await evalJs(`(() => { const input = document.querySelector('input[aria-label="New notebook"]'); const set = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "value").set; set.call(input, "smoke-matrix-new"); input.dispatchEvent(new Event("input", { bubbles: true })); input.form.requestSubmit(); })()`);
  let created;
  for (let i = 0; i < 40; i++) {
    created = (await call("notebooks")).notebooks.find((row) => row.title === "smoke-matrix-new");
    if (created) break;
    await sleep(250);
  }
  if (!created) throw new Error("create did not add the notebook");
  const made = await ink(created.id);
  const size = paper(["size", made.file]).split(" ");
  const empty = join(cache, "empty.zdl");
  paper(["empty", empty, size[0], size[1]]);
  same("create digest", paper(["digest", empty]), made.digest);
  console.log("create uses the paper empty log");

  const sourceBeforeDelete = await ink(source.id);
  const pageOnDoomed = idsOf(sourceBeforeDelete.digest)[0];
  if (!pageOnDoomed) throw new Error("notebook delete needs a page to return");
  const filled = join(cache, "doomed-in.zdl");
  const doomedFilled = join(cache, "doomed-filled.zdl");
  const sourceFilled = join(cache, "source-filled.zdl");
  paper(["move", sourceBeforeDelete.file, made.file, pageOnDoomed, sourceFilled, doomedFilled]);
  const sourceBytes = readFileSync(sourceFilled);
  const doomedBytes = readFileSync(doomedFilled);
  const filledMove = await fetch(`${origin}/api/zd/notebooks/${source.id}/move`, {
    method: "POST",
    headers: {
      cookie,
      "sec-fetch-site": "same-origin",
      "content-type": "application/octet-stream",
      "x-base-hash": sourceBeforeDelete.meta.ink_hash,
      "x-base-rev": String(sourceBeforeDelete.meta.rev),
      "x-dest-notebook": created.id,
      "x-dest-hash": made.meta.ink_hash,
      "x-dest-rev": String(made.meta.rev),
      "x-dest-bytes": String(doomedBytes.byteLength),
    },
    body: Buffer.concat([doomedBytes, sourceBytes]),
  });
  if (!filledMove.ok) throw new Error("could not place a page on the notebook about to be deleted");
  writeFileSync(filled, readFileSync(doomedFilled));

  const doomed = created.id;
  const scratchBefore = await ink("scratchpad");
  const doomedOracle = join(cache, "doomed.zdl");
  const scratchOracle = join(cache, "scratch-del.zdl");
  paper(["move", filled, scratchBefore.file, pageOnDoomed, doomedOracle, scratchOracle]);
  await openNotebook(doomed);
  await openMenu();
  await clickText("Delete");
  await clickText("Delete");
  for (let i = 0; i < 160; i++) {
    if (!(await call("notebooks")).notebooks.some((row) => row.id === doomed)) break;
    await sleep(250);
  }
  if ((await call("notebooks")).notebooks.some((row) => row.id === doomed)) throw new Error("notebook delete did not finish");
  same("notebook delete scratch digest", paper(["digest", scratchOracle]), (await ink("scratchpad")).digest);
  console.log("notebook delete returns the page with the same paper move");
  if (idsOf((await ink("scratchpad")).digest).includes(pageOnDoomed)) await movePage("scratchpad", source.id, pageOnDoomed);

  await call(`notebooks/${dest.id}/archive`, { archived: false }).catch(() => {});
  const sourceNow = await ink(source.id);
  const destNow = await ink(dest.id);
  if (idsOf(destNow.digest).includes(moved) && !idsOf(sourceNow.digest).includes(moved)) {
    const sourceOut = join(cache, "restore-src.zdl");
    const destOut = join(cache, "restore-dst.zdl");
    paper(["move", destNow.file, sourceNow.file, moved, destOut, sourceOut]);
    const sourceBytes = readFileSync(sourceOut);
    const destBytes = readFileSync(destOut);
    const body = Buffer.concat([sourceBytes, destBytes]);
    const res = await fetch(`${origin}/api/zd/notebooks/${dest.id}/move`, {
      method: "POST",
      headers: {
        cookie,
        "sec-fetch-site": "same-origin",
        "content-type": "application/octet-stream",
        "x-base-hash": destNow.meta.ink_hash,
        "x-base-rev": String(destNow.meta.rev),
        "x-dest-notebook": source.id,
        "x-dest-hash": sourceNow.meta.ink_hash,
        "x-dest-rev": String(sourceNow.meta.rev),
        "x-dest-bytes": String(sourceBytes.byteLength),
      },
      body,
    });
    if (!res.ok) throw new Error("matrix restore " + res.status);
  }
  console.log("matrix ok");
} finally {
  chrome.kill("SIGKILL");
}

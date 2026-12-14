#!/usr/bin/env node
// Fresh blank notebooks on a local log server. The Next app must proxy
// /api/zd to http://127.0.0.1:8787 (ZD_SERVER_URL). Move A's only page to B,
// back to A, reload, then switch rapidly. The grid count must match the engine.
// Writes move-switch.webm under ZD_PROOF_DIR.
import { createHash, randomUUID } from "node:crypto";
import { createServer } from "node:http";
import { mkdirSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const ui = (process.env.ZD_SMOKE_ORIGIN || "http://127.0.0.1:43917").replace(/\/$/, "");
const mockPort = Number(process.env.ZD_MOCK_PORT || 8787);
const proofDir = process.env.ZD_PROOF_DIR || "/opt/cursor/artifacts";

function sha256(bytes) {
  return createHash("sha256").update(bytes).digest("hex");
}

function logBytes(pageId) {
  const header = Buffer.alloc(16);
  header.write("ZDL");
  header[3] = 2;
  header.writeInt32BE(1264, 4);
  header.writeInt32BE(1420, 8);
  if (!pageId) return header;
  const id = Buffer.from(pageId);
  const payload = Buffer.alloc(2 + id.length + 4);
  payload.writeUInt16BE(id.length, 0);
  id.copy(payload, 2);
  payload.writeInt32BE(1420, 2 + id.length);
  const record = Buffer.alloc(5 + payload.length);
  record[0] = 5;
  record.writeInt32BE(payload.length, 1);
  payload.copy(record, 5);
  return Buffer.concat([header, record]);
}

const logs = new Map();
function putLog(id, title, kind, bytes) {
  const prev = logs.get(id);
  logs.set(id, {
    id,
    title,
    kind,
    bytes,
    rev: (prev?.rev ?? 0) + 1,
    hash: sha256(bytes),
  });
}

const pageId = randomUUID();
const stamp = Date.now().toString(36);
const aId = randomUUID();
const bId = randomUUID();
putLog("scratchpad", "Scratchpad", "scratchpad", logBytes(null));
putLog(aId, `Move A ${stamp}`, "notebook", logBytes(pageId));
putLog(bId, `Move B ${stamp}`, "notebook", logBytes(null));

function notebook(row) {
  return {
    id: row.id,
    kind: row.kind,
    title: row.title,
    position: row.id,
    parent_id: null,
    archived: false,
    page_count: row.id === aId ? 1 : 0,
    last_edited_at: 0,
    updated_at: 0,
    rev: row.rev,
    ink_hash: row.hash,
    ink_bytes: row.bytes.byteLength,
    ink_url: `/web/notebooks/${row.id}/ink`,
  };
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    req.on("data", (chunk) => chunks.push(chunk));
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

function send(res, status, body, type) {
  const buf = Buffer.isBuffer(body) ? body : Buffer.from(JSON.stringify(body));
  res.writeHead(status, {
    "content-type": type || (Buffer.isBuffer(body) ? "application/octet-stream" : "application/json"),
    "content-length": String(buf.length),
    "cache-control": "no-store",
  });
  res.end(buf);
}

const mock = createServer(async (req, res) => {
  const url = new URL(req.url || "/", "http://127.0.0.1");
  const path = url.pathname;
  try {
    if (path === "/web/session") return send(res, 200, { ok: true });
    if (path === "/web/writer") {
      return send(res, 200, {
        state: "cloud_live",
        device_id: null,
        device_label: "Boox",
        claimed_at: null,
        last_seen_at: null,
        handoff_until: null,
        handoff_open: false,
        transfer_prepared: false,
        transfer_prepared_at: null,
        lost_device_ack: false,
        lost_device_ack_at: null,
        can_hand_off: false,
        backup_ready: true,
        note: "",
      });
    }
    if (path === "/web/backup-status") {
      return send(res, 200, { ok: true, ready_for_device_restore: true, notebooks: logs.size, boards_with_ink: 0, logs_with_ink: logs.size, missing: [], note: "" });
    }
    if (path === "/web/notebooks" && req.method === "GET") {
      return send(res, 200, { notebooks: [...logs.values()].map(notebook) });
    }
    const ink = /^\/web\/notebooks\/([^/]+)\/ink$/.exec(path);
    if (ink && req.method === "GET") {
      const row = logs.get(ink[1]);
      if (!row) return send(res, 404, { error: "not_found" });
      return send(res, 200, row.bytes);
    }
    const pages = /^\/web\/notebooks\/([^/]+)\/pages$/.exec(path);
    if (pages && req.method === "GET") {
      const row = logs.get(pages[1]);
      if (!row) return send(res, 404, { error: "not_found" });
      return send(res, 200, { notebook_id: row.id, rev: row.rev, ink_hash: row.hash, ink_bytes: row.bytes.byteLength, links: [], pages: [] });
    }
    const move = /^\/web\/notebooks\/([^/]+)\/move$/.exec(path);
    if (move && req.method === "POST") {
      const source = logs.get(move[1]);
      const dest = logs.get(req.headers["x-dest-notebook"] || "");
      const body = await readBody(req);
      const destLen = Number(req.headers["x-dest-bytes"]);
      if (!source || !dest || !destLen || body.length <= destLen) return send(res, 400, { message: "Move did not rewrite the destination." });
      if (req.headers["x-base-hash"] !== source.hash || Number(req.headers["x-base-rev"]) !== source.rev) {
        return send(res, 409, { message: "Stale base_rev. Reload before pushing." });
      }
      if (req.headers["x-dest-hash"] !== dest.hash || Number(req.headers["x-dest-rev"]) !== dest.rev) {
        return send(res, 409, { message: "Stale base_rev. Reload before pushing." });
      }
      const destBytes = body.subarray(0, destLen);
      const sourceBytes = body.subarray(destLen);
      putLog(dest.id, dest.title, dest.kind, destBytes);
      putLog(source.id, source.title, source.kind, sourceBytes);
      return send(res, 200, { ok: true, source_rev: logs.get(source.id).rev, dest_rev: logs.get(dest.id).rev });
    }
    return send(res, 404, { error: "not_found", message: path });
  } catch (err) {
    return send(res, 500, { message: "Ink engine failed" });
  }
});

await new Promise((resolve) => mock.listen(mockPort, "127.0.0.1", resolve));

async function meta(id) {
  const res = await fetch(`http://127.0.0.1:${mockPort}/web/notebooks/${id}/pages`);
  if (!res.ok) throw new Error(`pages ${id} ${res.status}`);
  return res.json();
}

async function loadPlaywright() {
  const here = dirname(fileURLToPath(import.meta.url));
  const tries = [
    process.env.PLAYWRIGHT_MODULE,
    join(here, "../../web/node_modules/playwright/index.mjs"),
    "/tmp/zd-playwright/node_modules/playwright/index.mjs",
  ].filter(Boolean);
  for (const path of tries) {
    try {
      return await import(pathToFileURL(path).href);
    } catch {}
  }
  throw new Error("Playwright is required");
}

mkdirSync(proofDir, { recursive: true });
const { chromium } = await loadPlaywright();
const browser = await chromium.launch({ channel: "chrome", headless: true, args: ["--no-sandbox"] });
const context = await browser.newContext({
  viewport: { width: 1400, height: 900 },
  recordVideo: { dir: proofDir, size: { width: 1400, height: 900 } },
});
await context.addCookies([{ name: "zd_token", value: "smoke", url: ui }]);
const page = await context.newPage();
const video = page.video();

async function openNotebook(id) {
  await page.locator("button.min-w-0.flex-1.truncate").click();
  const row = page.locator(`#notebook-row-${id}`);
  await row.scrollIntoViewIfNeeded();
  await row.click();
}

async function settle(label, id, count) {
  await page.waitForFunction(({ id, count }) => {
    const cards = [...document.querySelectorAll('button[aria-label^="Open page"]')];
    const paper = Number(document.documentElement.dataset.paperPages ?? -1);
    const notebook = document.documentElement.dataset.paperNotebook || "";
    if (notebook !== id) return false;
    if (count === 0) return cards.length === 0 && paper === 0;
    return cards.length === count && paper === count && cards.every((card) => (card.getAttribute("aria-label") || "").endsWith(` of ${count}`));
  }, { id, count }, { timeout: 90000 });
  const toast = await page.locator("[data-sonner-toast]").allTextContents().catch(() => []);
  if (toast.some((text) => /worker\.js|onmessage|\bat\b/.test(text))) throw new Error(`${label} showed a raw stack`);
}

try {
  await page.route("**/web/**", async (route) => {
    const url = new URL(route.request().url());
    const res = await fetch(`http://127.0.0.1:${mockPort}${url.pathname}${url.search}`);
    await route.fulfill({
      status: res.status,
      contentType: res.headers.get("content-type") || "application/octet-stream",
      body: Buffer.from(await res.arrayBuffer()),
    });
  });
  await page.goto(ui + "/", { waitUntil: "domcontentloaded" });
  await page.getByText("Cloud is the source of truth").waitFor({ timeout: 30000 });
  await page.evaluate(() => {
    window.__paperMismatch = 0;
    setInterval(() => {
      const loading = !!document.querySelector('[aria-label="Loading pages"]');
      const cards = document.querySelectorAll('button[aria-label^="Open page"]').length;
      if (!loading && document.documentElement.dataset.paperPages != null && cards !== Number(document.documentElement.dataset.paperPages)) {
        window.__paperMismatch += 1;
      }
    }, 50);
  });
  const beforeA = await meta(aId);
  const beforeB = await meta(bId);
  await openNotebook(aId);
  await settle("A", aId, 1);
  await page.locator('button[aria-label="Move page 1"]').click();
  await page.locator(`#notebook-row-${bId}`).click();
  await settle("A after move", aId, 0);
  await page.locator("header p").filter({ hasText: /^Saved/ }).waitFor({ timeout: 30000 });
  const movedA = await meta(aId);
  const movedB = await meta(bId);
  if (movedA.ink_hash === beforeA.ink_hash || movedB.ink_hash === beforeB.ink_hash) throw new Error("move did not rewrite both logs");
  await openNotebook(bId);
  await settle("B after move", bId, 1);
  await page.locator('button[aria-label="Move page 1"]').click();
  await page.locator(`#notebook-row-${aId}`).click();
  await settle("B after move back", bId, 0);
  await page.locator("header p").filter({ hasText: /^Saved/ }).waitFor({ timeout: 30000 });
  await openNotebook(aId);
  await settle("A after move back", aId, 1);
  const beforeReload = await page.evaluate(() => window.__paperMismatch || 0);
  await page.reload({ waitUntil: "domcontentloaded" });
  await page.getByText("Cloud is the source of truth").waitFor({ timeout: 30000 });
  await page.evaluate(() => {
    window.__paperMismatch = 0;
    setInterval(() => {
      const loading = !!document.querySelector('[aria-label="Loading pages"]');
      const cards = document.querySelectorAll('button[aria-label^="Open page"]').length;
      if (!loading && document.documentElement.dataset.paperPages != null && cards !== Number(document.documentElement.dataset.paperPages)) {
        window.__paperMismatch += 1;
      }
    }, 50);
  });
  await openNotebook(aId);
  await settle("A after reload", aId, 1);
  await openNotebook(bId);
  await settle("B after reload", bId, 0);
  for (let round = 0; round < 4; round++) {
    await openNotebook(aId);
    await page.waitForTimeout(80);
    await openNotebook(bId);
    await page.waitForTimeout(80);
  }
  await openNotebook(aId);
  await settle("A after rapid switch", aId, 1);
  await openNotebook(bId);
  await settle("B after rapid switch", bId, 0);
  const mismatch = beforeReload + await page.evaluate(() => window.__paperMismatch || 0);
  if (mismatch) throw new Error(`grid disagreed with the engine ${mismatch} times`);
  console.log(`move-switch ok: ${pageId} A 1->0->1 B 0->1->0, reload and rapid switch matched`);
} finally {
  await page.close().catch(() => {});
  if (video) await video.saveAs(join(proofDir, "move-switch.webm")).catch(() => {});
  await context.close().catch(() => {});
  await browser.close().catch(() => {});
  await new Promise((resolve) => mock.close(resolve));
}

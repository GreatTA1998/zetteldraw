#!/usr/bin/env node
// Open A, switch to B through the library, move one page from B to A, reload, then switch rapidly.
import { createHmac } from "node:crypto";
import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const origin = (process.env.ZD_SMOKE_ORIGIN || "https://zetteldraw.com").replace(/\/$/, "");
const aId = process.env.ZD_SMOKE_A || "scratchpad";
let bId = process.env.ZD_SMOKE_B || "50f0fd05-81b9-4d7a-be84-c5bb79ff932b";
const secretFile = process.env.ZD_SESSION_SECRET_FILE || "/cursor/stores/self/internal/session.secret.env";

function cookie() {
  if (process.env.ZD_SMOKE_COOKIE) return process.env.ZD_SMOKE_COOKIE;
  const line = readFileSync(secretFile, "utf8").split("\n").find((row) => row.startsWith("SESSION_SECRET="));
  if (!line) throw new Error("SESSION_SECRET missing");
  const secret = line.slice("SESSION_SECRET=".length).trim();
  const payload = Buffer.from(JSON.stringify({ sub: "staging-throwaway-gate0-20261213", email: null, exp: Math.floor(Date.now() / 1000) + 3600 })).toString("base64url");
  return `zd_token=zd1.${payload}.${Buffer.from(createHmac("sha256", secret).update(payload).digest()).toString("base64url")}`;
}

const auth = cookie();
const paperDir = mkdtempSync(join(tmpdir(), "zd-move-switch-"));
const paperClasses = "/tmp/zd-paper-cli";
const appClasses = join(dirname(fileURLToPath(import.meta.url)), "../../app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes");
const onyx = process.env.ZD_ONYX_BASE_JAR || "/tmp/onyx-base.jar";
function paper(args) {
  return execFileSync("java", ["-cp", `${paperClasses}:${appClasses}:${onyx}`, "com.zetteldraw.penpoc.PaperCli", ...args], { encoding: "utf8" }).trim();
}
async function logIds(notebookId) {
  const meta = await fetch(`${origin}/api/zd/notebooks/${notebookId}/pages`, { headers: { cookie: auth } }).then((res) => res.json());
  const bytes = Buffer.from(await fetch(`${origin}/web/notebooks/${notebookId}/ink?v=${meta.rev}`, { headers: { cookie: auth } }).then((res) => res.arrayBuffer()));
  const file = join(paperDir, notebookId + ".zdl");
  writeFileSync(file, bytes);
  const ids = paper(["ids", file]);
  return ids ? ids.split("\n") : [];
}

const { chromium } = await import(pathToFileURL(process.env.PLAYWRIGHT_MODULE || "/tmp/runtime-bakeoff/webkit/node_modules/playwright/index.mjs").href);
const browser = await chromium.launch({ channel: "chrome", headless: true, args: ["--no-sandbox"] });
const context = await browser.newContext({ viewport: { width: 1400, height: 900 } });
await context.addCookies([{ name: auth.slice(0, auth.indexOf("=")), value: auth.slice(auth.indexOf("=") + 1), url: origin }]);
const page = await context.newPage();

async function openNotebook(id) {
  await page.locator("button.min-w-0.flex-1.truncate").click();
  await page.locator(`#notebook-row-${id}`).click();
}

async function settle(label, count) {
  await page.waitForFunction((want) => {
    const cards = [...document.querySelectorAll('button[aria-label^="Open page"]')];
    const paperPages = Number(document.documentElement.dataset.paperPages || -1);
    if (want === 0) return cards.length === 0 && paperPages === 0;
    return cards.length === want && paperPages === want && cards.every((card) => (card.getAttribute("aria-label") || "").endsWith(` of ${want}`));
  }, count, { timeout: 45000 });
  const toast = await page.locator("[data-sonner-toast]").allTextContents().catch(() => []);
  if (toast.some((text) => /worker\.js|onmessage|at /.test(text))) throw new Error(`${label} showed a raw stack: ${toast.join(" | ")}`);
}

async function stableCount(id) {
  let last = -1;
  for (let i = 0; i < 12; i++) {
    const count = (await logIds(id)).length;
    if (count === last) return count;
    last = count;
    await page.waitForTimeout(1500);
  }
  return last;
}

try {
  if ((await logIds(bId)).length < 1) {
    const notebooks = await fetch(`${origin}/api/zd/notebooks`, { headers: { cookie: auth } }).then((res) => res.json());
    for (const notebook of notebooks.notebooks || []) {
      if (!String(notebook.title || "").startsWith("smoke-")) continue;
      if ((await logIds(notebook.id)).length > 0) {
        bId = notebook.id;
        break;
      }
    }
  }
  const beforeBIds = await logIds(bId);
  if (beforeBIds.length < 1) throw new Error("B has no page to move");
  const pageId = beforeBIds[0];
  await page.goto(origin + "/", { waitUntil: "domcontentloaded" });
  await page.getByText("Cloud is the source of truth").waitFor({ timeout: 30000 });
  const beforeA = await stableCount(aId);
  const beforeB = await stableCount(bId);
  if (beforeB < 1) throw new Error("B has no page to move");
  await openNotebook(aId);
  await settle("A", beforeA);
  await page.waitForTimeout(6000);
  await openNotebook(bId);
  await settle("B after switch", beforeB);
  await page.locator('button[aria-label="Move page 1"]').click();
  await page.locator(`#notebook-row-${aId}`).click();
  await settle("B after move", beforeB - 1);
  await page.locator("header p").filter({ hasText: /^Saved/ }).waitFor({ timeout: 30000 });
  await openNotebook(aId);
  await settle("A after move", beforeA + 1);
  await page.reload({ waitUntil: "domcontentloaded" });
  await page.getByText("Cloud is the source of truth").waitFor({ timeout: 30000 });
  await openNotebook(aId);
  await settle("A after reload", beforeA + 1);
  await openNotebook(bId);
  await settle("B after reload", beforeB - 1);
  const afterA = await logIds(aId);
  const afterB = await logIds(bId);
  if (!afterA.includes(pageId) || afterB.includes(pageId)) throw new Error("moved page is not only in A after reload");

  for (let round = 0; round < 4; round++) {
    await openNotebook(aId);
    await page.waitForTimeout(80);
    await openNotebook(bId);
    await page.waitForTimeout(80);
  }
  await openNotebook(aId);
  await settle("A after rapid switch", beforeA + 1);
  await openNotebook(bId);
  await settle("B after rapid switch", beforeB - 1);

  const afterMoveA = await logIds(aId);
  if (afterMoveA.length !== beforeA + 1 || afterMoveA[afterMoveA.length - 1] !== pageId) {
    throw new Error("moved page is not the last page of A, restore skipped");
  }
  await openNotebook(aId);
  await settle("A before restore", afterMoveA.length);
  await page.locator(`button[aria-label="Move page ${afterMoveA.length}"]`).click();
  await page.locator(`#notebook-row-${bId}`).click();
  await settle("A after restore", afterMoveA.length - 1);
  await page.locator("header p").filter({ hasText: /^Saved/ }).waitFor({ timeout: 30000 });
  const restoredA = await logIds(aId);
  const restoredB = await logIds(bId);
  if (restoredA.includes(pageId) || !restoredB.includes(pageId)) throw new Error("restore did not return the page to B");
  console.log(`move-switch ok: ${pageId} B ${beforeB}->${beforeB - 1} A ${beforeA}->${beforeA + 1}, restored`);
} finally {
  await browser.close();
}

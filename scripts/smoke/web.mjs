#!/usr/bin/env node
// Deploy smoke through the real UI on the throwaway library. Signed out, the page
// offers Google sign-in. Signed in, this browser takes the writer lease, adds a
// page and draws on it, and reloads. A second browser with an empty OPFS must
// restore the same page count from the cloud. The page is moved into a second
// notebook, a fresh browser checks both, and then the page is deleted again.
// Reads SESSION_SECRET or ZD_SESSION_SECRET_FILE. The token is never printed.
// ZD_SMOKE_ORIGIN defaults to https://zetteldraw.com. ZD_PROOF_DIR keeps a video.
import { createHmac } from "node:crypto";
import { readFileSync, renameSync } from "node:fs";
import { join } from "node:path";
import { pathToFileURL } from "node:url";

const origin = (process.env.ZD_SMOKE_ORIGIN || "https://zetteldraw.com").replace(/\/$/, "");
const OWNER = process.env.ZD_SMOKE_USER || "staging-throwaway-gate0-20261213";
if (OWNER === "107887656487385459243") throw new Error("the smoke never signs in as Elton");
const NOTEBOOK = "smoke-web";
const MOVED = "smoke-web-moved";
const SLOW = { timeout: 180_000 };

function secret() {
  if (process.env.SESSION_SECRET) return process.env.SESSION_SECRET;
  const file = process.env.ZD_SESSION_SECRET_FILE;
  if (!file) throw new Error("SESSION_SECRET or ZD_SESSION_SECRET_FILE is required");
  const line = readFileSync(file, "utf8").split("\n").find((row) => row.startsWith("SESSION_SECRET="));
  if (!line) throw new Error("SESSION_SECRET missing");
  return line.slice(line.indexOf("=") + 1).trim();
}

const payload = Buffer.from(JSON.stringify({ sub: OWNER, email: null, exp: Math.floor(Date.now() / 1000) + 3600 })).toString("base64url");
const token = `zd1.${payload}.${createHmac("sha256", secret()).update(payload).digest("base64url")}`;

const { chromium } = await import(process.env.PLAYWRIGHT_MODULE ? pathToFileURL(process.env.PLAYWRIGHT_MODULE).href : "playwright");

// A visible pointer for the recording. It ignores events, so clicks still land.
const pointer = () => addEventListener("DOMContentLoaded", () => {
  const dot = Object.assign(document.createElement("div"), { style: "position:fixed;z-index:2147483647;width:14px;height:14px;margin:-7px;border-radius:50%;background:#e11d48;opacity:.8;pointer-events:none;left:-20px" });
  document.body.append(dot);
  addEventListener("pointermove", (e) => Object.assign(dot.style, { left: `${e.clientX}px`, top: `${e.clientY}px` }), true);
});

async function signedIn(browser, video) {
  const context = await browser.newContext({ viewport: { width: 1400, height: 900 }, ...(video ? { recordVideo: { dir: video, size: { width: 1400, height: 900 } } } : {}) });
  await context.addInitScript(pointer);
  const page = await context.newPage();
  return { context, page };
}

async function pageCount(page) {
  const label = await page.locator("[aria-label^='Open page']").first().getAttribute("aria-label", SLOW);
  return Number(/of (\d+)$/.exec(label)[1]);
}

// The throwaway account cannot own Boox's shared Scratchpad log, so that one refusal stays;
// the fresh-browser restore below proves the smoke notebooks reached the cloud.
async function synced(page) {
  await page.waitForTimeout(1500);
  await page.getByText(/^(Saved and synced|Saved in this browser\. Not synced: Scratchpad log \S+ was rejected: this account does not own the cloud log)$/).waitFor(SLOW).catch(async () => {
    throw new Error("not synced: " + (await page.locator("header p").first().innerText()));
  });
}

// Every account shares Boox's Scratchpad log id, and Elton's account owns it,
// so the throwaway account writes in its own notebooks.
async function openSmokeNotebook(page, name = NOTEBOOK) {
  await page.locator("button.bg-foreground").first().click();
  const row = page.getByRole("dialog").getByRole("button", { name, exact: true });
  if (await row.count()) {
    await row.click();
  } else {
    await page.getByRole("textbox", { name: "New notebook" }).fill(name);
    await page.getByRole("button", { name: "Create" }).click();
  }
  await page.getByRole("dialog").waitFor({ state: "hidden", ...SLOW });
  await page.locator("[aria-busy='true']").waitFor({ state: "detached", ...SLOW });
  await page.waitForTimeout(600);
}

async function pagesIn(page, name) {
  await openSmokeNotebook(page, name);
  return page.locator("[aria-label^='Open page']").count();
}

async function darkPixels(page) {
  return page.locator("[aria-label='Draw on this page']").evaluate((canvas) => {
    const data = canvas.getContext("2d").getImageData(0, 0, canvas.width, canvas.height).data;
    let dark = 0;
    for (let i = 0; i < data.length; i += 16) if (data[i + 3] > 10 && data[i] < 60 && data[i + 1] < 60 && data[i + 2] < 60) dark++;
    return dark;
  });
}

const browser = await chromium.launch({ channel: "chrome", args: ["--no-sandbox"] });
const writer = await signedIn(browser, process.env.ZD_PROOF_DIR);
const { page } = writer;
try {
  await page.goto(origin + "/", { waitUntil: "domcontentloaded" });
  const signIn = page.getByText(/Google Sign-In is not configured|Sign in with the same Google account/).first();
  await signIn.waitFor({ timeout: 30_000 });
  if (!(await signIn.innerText()).startsWith("Sign in")) throw new Error("Google Sign-In is not configured on " + origin);
  console.log("google sign-in visible");

  await writer.context.addCookies([{ name: "zd_token", value: token, url: origin }]);
  await page.goto(origin + "/", { waitUntil: "domcontentloaded" });
  await page.getByText(/Saved and synced|Read-only copy/).waitFor(SLOW);
  if (await page.getByText("Read-only copy").count()) {
    await page.getByRole("button", { name: "Hand off", exact: true }).click();
    await page.getByRole("button", { name: /^(Hand off|Switch editing) to this browser$/ }).click();
    await page.getByRole("button", { name: /^(Give writing back|Hand back)/ }).first().waitFor(SLOW);
    await page.keyboard.press("Escape");
  }
  await page.getByRole("button", { name: "Page", exact: true }).waitFor(SLOW);
  await openSmokeNotebook(page);
  const before = await pageCount(page);
  console.log(`writer: this browser, ${before} pages`);

  await page.getByRole("button", { name: "Page", exact: true }).click();
  const draw = page.locator("[aria-label='Draw on this page']");
  await draw.waitFor(SLOW);
  const box = await draw.boundingBox();
  await page.mouse.move(box.x + box.width * 0.2, box.y + box.height * 0.3);
  await page.mouse.down();
  await page.mouse.move(box.x + box.width * 0.6, box.y + box.height * 0.5, { steps: 24 });
  await page.mouse.up();
  if ((await darkPixels(page)) < 40) throw new Error("the stroke did not paint");
  await page.keyboard.press("Escape");
  await synced(page);
  if ((await pageCount(page)) !== before + 1) throw new Error("the new page is missing");
  console.log("page added, stroke drawn, synced");

  await page.reload({ waitUntil: "domcontentloaded" });
  await synced(page);
  if ((await pageCount(page)) !== before + 1) throw new Error("the new page is missing after reload");
  console.log("page still there after reload");

  const movedBefore = await pagesIn(page, MOVED);
  await openSmokeNotebook(page);
  await page.locator("[aria-label^='Open page']").last().hover();
  await page.getByRole("button", { name: `Move page ${before + 1}`, exact: true }).click();
  await page.getByRole("dialog").getByRole("button", { name: MOVED, exact: true }).click();
  await page.getByText(/Page moved to/).waitFor(SLOW);
  await synced(page);
  if ((await pageCount(page)) !== before) throw new Error("the moved page is still in " + NOTEBOOK);
  console.log(`page moved to ${MOVED} (${movedBefore} -> ${movedBefore + 1} pages), synced`);

  const reader = await signedIn(browser);
  try {
    await reader.context.addCookies([{ name: "zd_token", value: token, url: origin }]);
    await reader.page.goto(origin + "/", { waitUntil: "domcontentloaded" });
    await reader.page.getByText("Read-only copy").waitFor(SLOW);
    // A fresh browser downloads the whole library first; the throwaway's takes minutes.
    await reader.page.locator("button.bg-foreground").first().waitFor({ timeout: 600_000 });
    if ((await pagesIn(reader.page, NOTEBOOK)) !== before) throw new Error("a fresh browser restored a different " + NOTEBOOK);
    if ((await pagesIn(reader.page, MOVED)) !== movedBefore + 1) throw new Error("a fresh browser restored a different " + MOVED);
    console.log("fresh browser restored both notebooks from the cloud");
    await reader.page.getByRole("button", { name: "Edit in this browser" }).click();
    await reader.page.getByRole("button", { name: "Switch editing to this browser" }).waitFor(SLOW);
    await reader.page.keyboard.press("Escape");
    console.log("second browser stays read-only until it confirms takeover");
  } finally {
    await reader.context.close();
  }

  await openSmokeNotebook(page, MOVED);
  await page.getByRole("button", { name: `Delete page ${movedBefore + 1}` }).click();
  await page.getByRole("button", { name: "Undo" }).waitFor({ state: "detached", timeout: 60_000 });
  await synced(page);
  if ((await page.locator("[aria-label^='Open page']").count()) !== movedBefore) throw new Error("the smoke page was not deleted");
  console.log("smoke page deleted");
} finally {
  const video = page.video();
  await writer.context.close();
  await browser.close();
  if (video) renameSync(await video.path(), join(process.env.ZD_PROOF_DIR, "web-smoke.webm"));
}
console.log("smoke ok " + origin);

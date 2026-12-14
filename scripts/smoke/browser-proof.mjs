#!/usr/bin/env node
// Recorded desktop Chrome proof for https://zetteldraw.com.
// Signed out, the page must offer Google sign-in. The library, ink, draw, and
// reload checks use the throwaway session cookie. The cookie is never printed.
// ZD_SMOKE_ORIGIN defaults to https://zetteldraw.com.
// ZD_PROOF_DIR defaults to the project media folder when that folder exists.
import { createHmac } from "node:crypto";
import { mkdirSync, readFileSync, renameSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath, pathToFileURL } from "node:url";

const origin = (process.env.ZD_SMOKE_ORIGIN || "https://zetteldraw.com").replace(/\/$/, "");
const media = process.env.ZD_PROOF_DIR || "/cursor/stores/bc-65adcff1-10e6-4fc6-8b8e-db1d02ee138c/media";
const here = dirname(fileURLToPath(import.meta.url));

function envValue(name, fileName) {
  if (process.env[name]) return process.env[name];
  const file = process.env[fileName];
  if (!file) throw new Error(`${name} or ${fileName} is required`);
  const line = readFileSync(file, "utf8").split("\n").find((row) => row.startsWith(`${name}=`));
  if (!line) throw new Error(`${name} missing`);
  return line.slice(line.indexOf("=") + 1).trim().replace(new RegExp(`^${name}=`), "");
}

async function loadPlaywright() {
  const tries = [
    process.env.PLAYWRIGHT_MODULE,
    join(here, "../../web/node_modules/playwright/index.mjs"),
    "/tmp/runtime-bakeoff/webkit/node_modules/playwright/index.mjs",
  ].filter(Boolean);
  for (const path of tries) {
    try {
      return await import(pathToFileURL(path).href);
    } catch {}
  }
  throw new Error("Playwright is required. Set PLAYWRIGHT_MODULE to its index.mjs.");
}

function darkPixels(page, selector) {
  return page.evaluate((sel) => {
    const canvas = sel
      ? document.querySelector(sel)
      : [...document.querySelectorAll("canvas")].sort((a, b) => b.width - a.width)[0];
    if (!canvas || canvas.width < 200) return 0;
    const data = canvas.getContext("2d").getImageData(0, 0, canvas.width, canvas.height).data;
    let dark = 0;
    for (let i = 0; i < data.length; i += 16) {
      if (data[i + 3] > 10 && data[i] < 40 && data[i + 1] < 40 && data[i + 2] < 40) dark++;
    }
    return dark;
  }, selector);
}

async function waitForInk(page, selector, minimum) {
  let ink = 0;
  for (let i = 0; i < 40 && ink < minimum; i++) {
    ink = await darkPixels(page, selector);
    if (ink < minimum) await page.waitForTimeout(250);
  }
  return ink;
}

async function openNotebook(page, title) {
  const current = page.getByRole("button", { name: /Scratchpad|smoke-|Notebooks/ }).first();
  await current.click();
  await page.getByRole("button", { name: title, exact: true }).click();
  await page.locator("canvas").first().waitFor({ timeout: 30000 });
}

const secret = envValue("SESSION_SECRET", "ZD_SESSION_SECRET_FILE").replace(/^SESSION_SECRET=/, "");
const payload = Buffer.from(JSON.stringify({
  sub: "staging-throwaway-gate0-20261213",
  email: null,
  exp: Math.floor(Date.now() / 1000) + 3600,
})).toString("base64url");
const token = `zd1.${payload}.${Buffer.from(createHmac("sha256", secret).update(payload).digest()).toString("base64url")}`;

mkdirSync(media, { recursive: true });
const { chromium } = await loadPlaywright();
const browser = await chromium.launch({ channel: "chrome", headless: true, args: ["--no-sandbox"] });
const context = await browser.newContext({
  viewport: { width: 1400, height: 900 },
  recordVideo: { dir: media, size: { width: 1400, height: 900 } },
});
const page = await context.newPage();
const video = page.video();

try {
  await page.goto(origin + "/", { waitUntil: "domcontentloaded", timeout: 45000 });
  await page.getByText(/Google Sign-In is not configured|Sign in with the same Google account|Device token/).first().waitFor({ timeout: 30000 });
  const signedOut = await page.locator("body").innerText();
  if (signedOut.includes("Google Sign-In is not configured")) {
    throw new Error("Google Sign-In is not configured on " + origin);
  }
  if (!signedOut.includes("Sign in with the same Google account")) {
    throw new Error("Google sign-in copy missing");
  }
  await page.locator("iframe").first().waitFor({ timeout: 20000 });
  console.log("google sign-in visible");

  await context.addCookies([{ name: "zd_token", value: token, url: origin }]);
  await page.goto(origin + "/", { waitUntil: "domcontentloaded", timeout: 45000 });
  await page.getByRole("button", { name: "Scratchpad" }).waitFor({ timeout: 30000 });
  await openNotebook(page, "smoke-00");
  await page.getByText("smoke-00").first().waitFor({ timeout: 15000 });
  const gridInk = await waitForInk(page, "button[aria-label^='Open page'] canvas", 5);
  if (gridInk < 5) throw new Error("notebook opened without ink");
  await page.waitForTimeout(700);
  console.log("library and ink visible");

  await page.locator("canvas").first().click();
  const draw = page.locator("[aria-label='Draw on this page']");
  await draw.waitFor({ timeout: 20000 });
  await page.getByText("Draw on the page. The Boox stays read-only until Hand back.").waitFor({ timeout: 15000 });
  await page.waitForFunction(() => {
    const canvas = document.querySelector("[aria-label='Draw on this page']");
    return canvas && canvas.width > 200 && getComputedStyle(canvas).opacity === "1";
  }, null, { timeout: 20000 });
  const painted = await waitForInk(page, "[aria-label='Draw on this page']", 5);
  if (painted < 5) throw new Error("opened page has no ink");
  await page.waitForTimeout(800);
  const before = await darkPixels(page, "[aria-label='Draw on this page']");
  if (before < 5) throw new Error("opened page has no ink");
  console.log("ink before " + before);
  const box = await draw.boundingBox();
  if (!box) throw new Error("drawing canvas has no box");
  await page.mouse.move(box.x + box.width * 0.18, box.y + box.height * 0.22);
  await page.mouse.down();
  await page.mouse.move(box.x + box.width * 0.82, box.y + box.height * 0.72, { steps: 24 });
  await page.mouse.up();
  await page.getByText("Not synced").waitFor({ timeout: 15000 });
  await page.getByText("Saved").waitFor({ timeout: 30000 });
  await draw.waitFor({ timeout: 30000 });
  await page.waitForTimeout(800);
  const drawn = await darkPixels(page, "[aria-label='Draw on this page']");
  if (drawn < before + 80) throw new Error("drawn stroke did not add ink");
  const settled = drawn;
  console.log("ink drawn " + drawn + " settled " + settled);
  console.log("stroke drawn");

  await page.reload({ waitUntil: "domcontentloaded" });
  await page.getByRole("button", { name: "smoke-00" }).waitFor({ timeout: 30000 });
  const againGrid = await waitForInk(page, "button[aria-label^='Open page'] canvas", 5);
  if (againGrid < 5) throw new Error("thumbnails missing after reload");
  await page.waitForTimeout(700);
  await page.locator("canvas").first().click();
  await draw.waitFor({ timeout: 20000 });
  await page.waitForFunction(() => {
    const canvas = document.querySelector("[aria-label='Draw on this page']");
    return canvas && canvas.width > 200 && getComputedStyle(canvas).opacity === "1";
  }, null, { timeout: 20000 });
  const again = await waitForInk(page, "[aria-label='Draw on this page']", 5);
  if (again < before + 80) throw new Error("stroke missing after reload");
  await page.waitForTimeout(1200);
  console.log("ink after reload " + again);
  console.log("stroke still there after reload");
} finally {
  await context.close();
  await browser.close();
  const recorded = video ? await video.path() : "";
  if (recorded) {
    const dest = join(media, "web-signin-library-draw.webm");
    renameSync(recorded, dest);
    console.log("video " + dest);
  }
}
console.log("browser proof ok " + origin);

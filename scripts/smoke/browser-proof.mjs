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

function darkPixels(page) {
  return page.evaluate(() => {
    const canvas = [...document.querySelectorAll("canvas")].sort((a, b) => b.width - a.width)[0];
    if (!canvas || canvas.width < 200) return 0;
    const data = canvas.getContext("2d").getImageData(0, 0, canvas.width, canvas.height).data;
    let dark = 0;
    for (let i = 0; i < data.length; i += 16) {
      if (data[i + 3] > 10 && data[i] < 40 && data[i + 1] < 40 && data[i + 2] < 40) dark++;
    }
    return dark;
  });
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

  await context.addCookies([{ name: "zd_token", value: token, url: origin, path: "/" }]);
  await page.goto(origin + "/", { waitUntil: "domcontentloaded", timeout: 45000 });
  await page.getByRole("button", { name: "Scratchpad" }).waitFor({ timeout: 30000 });
  await openNotebook(page, "smoke-00");
  await page.getByText("smoke-00").first().waitFor({ timeout: 15000 });
  let ink = 0;
  for (let i = 0; i < 40 && ink < 5; i++) {
    ink = await darkPixels(page);
    if (ink < 5) await page.waitForTimeout(250);
  }
  if (ink < 5) throw new Error("notebook opened without ink");
  console.log("library and ink visible");

  await page.locator("canvas").first().click();
  const draw = page.locator("[aria-label='Draw on this page']");
  await draw.waitFor({ timeout: 20000 });
  const box = await draw.boundingBox();
  if (!box) throw new Error("drawing canvas has no box");
  await page.mouse.move(box.x + box.width * 0.25, box.y + box.height * 0.35);
  await page.mouse.down();
  await page.mouse.move(box.x + box.width * 0.7, box.y + box.height * 0.55, { steps: 12 });
  await page.mouse.up();
  await page.getByText("Saved").waitFor({ timeout: 30000 });
  const drawn = await darkPixels(page);
  if (drawn <= ink) throw new Error("drawn stroke did not add ink");
  console.log("stroke drawn");

  await page.reload({ waitUntil: "domcontentloaded" });
  await page.getByRole("button", { name: "smoke-00" }).waitFor({ timeout: 30000 });
  await page.locator("canvas").first().click();
  await draw.waitFor({ timeout: 20000 });
  let again = 0;
  for (let i = 0; i < 40 && again < 5; i++) {
    again = await darkPixels(page);
    if (again < 5) await page.waitForTimeout(250);
  }
  if (again < 5) throw new Error("stroke missing after reload");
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

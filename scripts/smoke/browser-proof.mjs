#!/usr/bin/env node
// Recorded desktop Chrome proof for https://zetteldraw.com.
// Signed out, the page must offer Google sign-in. The library, ink, draw, and
// reload checks use the throwaway session cookie. The cookie is never printed.
// ZD_SMOKE_ORIGIN defaults to https://zetteldraw.com.
// ZD_PROOF_DIR defaults to the project media folder when that folder exists.
import { createHmac } from "node:crypto";
import { execFileSync } from "node:child_process";
import { mkdirSync, readFileSync, renameSync } from "node:fs";
import { tmpdir } from "node:os";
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

function emptyLog() {
  const paperClasses = join(here, "../../app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes");
  const onyx = process.env.ZD_ONYX_BASE_JAR || "/tmp/onyx-base.jar";
  const dir = join(tmpdir(), "zd-proof");
  mkdirSync(dir, { recursive: true });
  execFileSync("javac", ["-cp", `${paperClasses}:${onyx}`, "-d", dir, join(here, "PaperCli.java"), join(here, "android/graphics/RectF.java"), join(here, "android/graphics/Color.java")]);
  const file = join(dir, "empty.zdl");
  const paper = (args) => execFileSync("java", ["-cp", `${dir}:${paperClasses}:${onyx}`, "com.zetteldraw.penpoc.PaperCli", ...args], { encoding: "utf8" }).trim();
  paper(["empty", file, "1264", "1420"]);
  paper(["blank", file, file]);
  const pageId = paper(["ids", file]).split("\n")[0];
  // A blank page shows an overlay that blocks drawing. One seed stroke makes
  // the page drawable. The proof stroke then goes in a remaining blank patch.
  paper(["draw", file, pageId, "smoke-proof-seed", file]);
  return readFileSync(file);
}

async function createProofNotebook() {
  const title = `smoke-proof-${Date.now().toString(36)}`;
  const res = await fetch(`${origin}/api/zd/notebooks`, {
    method: "POST",
    headers: { cookie: `zd_token=${token}`, "sec-fetch-site": "same-origin", "content-type": "application/json" },
    body: JSON.stringify({
      title,
      parent_id: null,
      slice_height: 1420,
      log_b64: emptyLog().toString("base64"),
    }),
  });
  if (!res.ok) throw new Error(`create notebook ${res.status}: ${(await res.text()).slice(0, 160)}`);
  const body = await res.json();
  return { id: body.notebook_id, title: body.title || title };
}

function patchDark(page, patch) {
  return page.evaluate((box) => {
    const canvas = document.querySelector("[aria-label='Draw on this page']");
    if (!canvas || canvas.width < 200) return 0;
    const data = canvas.getContext("2d").getImageData(box.x, box.y, box.w, box.h).data;
    let dark = 0;
    for (let i = 0; i < data.length; i += 16) {
      if (data[i + 3] > 10 && data[i] < 40 && data[i + 1] < 40 && data[i + 2] < 40) dark++;
    }
    return dark;
  }, patch);
}

async function blankPatch(page) {
  const patch = await page.evaluate(() => {
    const canvas = document.querySelector("[aria-label='Draw on this page']");
    if (!canvas || canvas.width < 200) return null;
    const data = canvas.getContext("2d").getImageData(0, 0, canvas.width, canvas.height).data;
    const darkAt = (x, y) => {
      const i = (y * canvas.width + x) * 4;
      return data[i + 3] > 10 && data[i] < 40 && data[i + 1] < 40 && data[i + 2] < 40;
    };
    const w = Math.max(80, Math.floor(canvas.width * 0.28));
    const h = Math.max(60, Math.floor(canvas.height * 0.22));
    let best = null;
    for (let y = Math.floor(canvas.height * 0.12); y + h < canvas.height * 0.92; y += Math.max(20, Math.floor(h / 2))) {
      for (let x = Math.floor(canvas.width * 0.06); x + w < canvas.width * 0.94; x += Math.max(20, Math.floor(w / 2))) {
        let dark = 0;
        for (let yy = y; yy < y + h; yy += 4) {
          for (let xx = x; xx < x + w; xx += 4) if (darkAt(xx, yy)) dark++;
        }
        if (!best || dark < best.dark) best = { x, y, w, h, dark };
      }
    }
    return best;
  });
  if (!patch) throw new Error("drawing canvas missing");
  if (patch.dark > 8) throw new Error("no blank patch left on the smoke page");
  return patch;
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
  // Fresh notebook on the throwaway account. Leave existing notebooks untouched.
  const book = await createProofNotebook();
  await page.goto(origin + "/", { waitUntil: "domcontentloaded", timeout: 45000 });
  await page.getByRole("button", { name: /Scratchpad|smoke-/ }).first().waitFor({ timeout: 30000 });
  await openNotebook(page, book.title);
  await page.getByText(book.title).first().waitFor({ timeout: 15000 });
  console.log("library open " + book.title);

  await page.locator("canvas").first().click();
  const draw = page.locator("[aria-label='Draw on this page']");
  await draw.waitFor({ timeout: 20000 });
  await page.getByText("Draw on the page. The Boox stays read-only until Hand back.").waitFor({ timeout: 15000 });
  await page.waitForFunction(() => {
    const canvas = document.querySelector("[aria-label='Draw on this page']");
    return canvas && canvas.width > 200 && getComputedStyle(canvas).opacity === "1";
  }, null, { timeout: 20000 });
  const box = await draw.boundingBox();
  if (!box) throw new Error("drawing canvas has no box");
  // Seed one short stroke so the page is not blank, then prove a later stroke
  // in the blankest remaining patch. The patch count ignores ink outside it.
  await page.mouse.move(box.x + box.width * 0.12, box.y + box.height * 0.18);
  await page.mouse.down();
  await page.mouse.move(box.x + box.width * 0.28, box.y + box.height * 0.28, { steps: 8 });
  await page.mouse.up();
  await page.getByText("Not synced").waitFor({ timeout: 15000 });
  await page.getByText("Saved").waitFor({ timeout: 30000 });
  const painted = await waitForInk(page, "[aria-label='Draw on this page']", 5);
  if (painted < 5) throw new Error("seed stroke did not paint");
  console.log("library and ink visible");

  const patch = await blankPatch(page);
  const before = await patchDark(page, patch);
  console.log("ink before " + before);
  const scale = await draw.evaluate((el) => ({ x: el.getBoundingClientRect().width / el.width, y: el.getBoundingClientRect().height / el.height }));
  await page.mouse.move(box.x + (patch.x + patch.w * 0.12) * scale.x, box.y + (patch.y + patch.h * 0.82) * scale.y);
  await page.mouse.down();
  await page.mouse.move(box.x + (patch.x + patch.w * 0.88) * scale.x, box.y + (patch.y + patch.h * 0.18) * scale.y, { steps: 24 });
  await page.mouse.up();
  await page.getByText("Not synced").waitFor({ timeout: 15000 });
  await page.getByText("Saved").waitFor({ timeout: 30000 });
  await draw.waitFor({ timeout: 30000 });
  await page.waitForTimeout(800);
  const drawn = await patchDark(page, patch);
  // A stroke across a blank patch is sampled every 4th pixel. 24 new dark
  // samples is below one crossing of that patch and above a one-pixel flicker.
  if (drawn < before + 24) throw new Error("drawn stroke did not add ink");
  console.log("ink drawn " + drawn + " settled " + drawn);
  console.log("stroke drawn");

  await page.reload({ waitUntil: "domcontentloaded" });
  await page.getByRole("button", { name: /Scratchpad|smoke-/ }).first().waitFor({ timeout: 30000 });
  await openNotebook(page, book.title);
  const againGrid = await waitForInk(page, "button[aria-label^='Open page'] canvas", 5);
  if (againGrid < 5) throw new Error("thumbnails missing after reload");
  await page.waitForTimeout(700);
  await page.locator("canvas").first().click();
  await draw.waitFor({ timeout: 20000 });
  await page.waitForFunction(() => {
    const canvas = document.querySelector("[aria-label='Draw on this page']");
    return canvas && canvas.width > 200 && getComputedStyle(canvas).opacity === "1";
  }, null, { timeout: 20000 });
  const again = await patchDark(page, patch);
  if (again < before + 24) throw new Error("stroke missing after reload");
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

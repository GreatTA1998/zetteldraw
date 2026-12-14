// Cold open, retained heap and pan frame time for one notebook in four apps. Method: bench/README.md.
// Usage: node bench/run.mjs  (env: RUNS, BENCH_TOKEN_FILE, PLAYWRIGHT_MODULE, BENCH_OUT, BENCH_VIDEO_DIR)
import { mkdtempSync, readFileSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";

const { chromium } = await import(process.env.PLAYWRIGHT_MODULE ?? "playwright");
const RUNS = Number(process.env.RUNS ?? 3);
const STEP = 20;
const VIEWPORT = { width: 1280, height: 800 };
const token = readFileSync(process.env.BENCH_TOKEN_FILE, "utf8").trim();
const apps = [
  { name: "main", url: "http://127.0.0.1:43938/", zetteldraw: true },
  { name: "branch", url: "http://127.0.0.1:43937/", zetteldraw: true },
  { name: "tldraw", url: "http://127.0.0.1:43939/?app=tldraw" },
  { name: "excalidraw", url: "http://127.0.0.1:43939/?app=excalidraw" },
].filter((app) => !process.env.APPS || process.env.APPS.split(",").includes(app.name));

/** Milliseconds from navigation start until the first two rows of pages are painted. */
async function ready(page, app) {
  if (!app.zetteldraw) {
    await page.waitForFunction(() => typeof window.bench === "object", null, { timeout: 300000 });
    return page.evaluate(() => window.bench.readyMs);
  }
  await page.waitForFunction(
    () => {
      const canvases = [...document.querySelectorAll("[aria-label^='Open page'] canvas")].slice(0, 16);
      return canvases.length === 16 && canvases.every((c) => {
        if (!c.width) return false;
        const d = c.getContext("2d").getImageData(0, 0, c.width, c.height).data;
        for (let i = 0; i < d.length; i += 28) if (d[i] < 128) return true;
        return false;
      });
    },
    null,
    { polling: "raf", timeout: 300000 },
  );
  return page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(() => r(performance.now())))));
}

/** JS heap plus array buffers of every page and worker target, after forced GC. */
async function heap(port, origin) {
  const targets = (await (await fetch(`http://127.0.0.1:${port}/json/list`)).json()).filter(
    (t) => (t.type === "page" && t.url.startsWith(origin)) || t.type === "worker",
  );
  const total = { page: 0, worker: 0 };
  for (const t of targets) {
    const ws = new WebSocket(t.webSocketDebuggerUrl);
    await new Promise((r) => ws.addEventListener("open", r, { once: true }));
    let id = 0;
    const send = (method) =>
      new Promise((r) => {
        const mine = ++id;
        const on = (e) => { const m = JSON.parse(e.data); if (m.id === mine) { ws.removeEventListener("message", on); r(m.result); } };
        ws.addEventListener("message", on);
        ws.send(JSON.stringify({ id: mine, method }));
      });
    await send("HeapProfiler.collectGarbage");
    await send("HeapProfiler.collectGarbage");
    const u = await send("Runtime.getHeapUsage");
    total[t.type] += u.usedSize + (u.backingStorageSize ?? 0);
    ws.close();
  }
  return total;
}

function stats(intervals) {
  const s = [...intervals].sort((a, b) => a - b);
  const at = (q) => s[Math.min(s.length - 1, Math.floor(q * s.length))];
  return { frames: s.length, p50: at(0.5), p95: at(0.95), max: s[s.length - 1], janky: s.filter((x) => x > 20).length / s.length };
}

/** Scrolls the notebook top to bottom and back, STEP px per frame. */
async function pan(page, app) {
  if (!app.zetteldraw) {
    return page.evaluate(async (step) => {
      const count = Math.ceil((window.bench.height - innerHeight) / step);
      return [...(await window.bench.pan(step, count)), ...(await window.bench.pan(-step, count))];
    }, STEP);
  }
  return page.evaluate(async (step) => {
    const el = document.querySelector("div.flex-1.overflow-y-auto");
    const count = Math.ceil((el.scrollHeight - el.clientHeight) / step);
    const run = async (dy) => {
      const times = [];
      for (let i = 0; i < count; i++) {
        el.scrollTop += dy;
        times.push(await new Promise(requestAnimationFrame));
      }
      return times.slice(1).map((t, i) => t - times[i]);
    };
    return [...(await run(step)), ...(await run(-step))];
  }, STEP);
}

const results = [];
for (const app of apps) {
  for (let run = 0; run < RUNS; run++) {
    const port = 49300 + results.length;
    const ctx = await chromium.launchPersistentContext(mkdtempSync(join(tmpdir(), "zd-bench-")), {
      channel: "chrome",
      headless: false,
      viewport: VIEWPORT,
      args: ["--no-sandbox", `--remote-debugging-port=${port}`],
      ...(process.env.BENCH_VIDEO_DIR && run === 0 ? { recordVideo: { dir: process.env.BENCH_VIDEO_DIR, size: VIEWPORT } } : {}),
    });
    if (app.zetteldraw) await ctx.addCookies([{ name: "zd_token", value: token, url: app.url }]);
    const page = ctx.pages()[0] ?? (await ctx.newPage());
    await page.goto(app.url);
    const cold = await ready(page, app);
    await page.waitForTimeout(3000);
    const bytes = await heap(port, new URL(app.url).origin);
    const frames = stats(await pan(page, app));
    await page.reload();
    const warm = await ready(page, app);
    const mb = (n) => +(n / 1e6).toFixed(1);
    const row = { app: app.name, run, coldMs: Math.round(cold), warmMs: Math.round(warm), heapMB: mb(bytes.page + bytes.worker), pageMB: mb(bytes.page), workerMB: mb(bytes.worker), ...frames };
    console.log(JSON.stringify(row));
    results.push(row);
    await ctx.close();
  }
}
if (process.env.BENCH_OUT) writeFileSync(process.env.BENCH_OUT, JSON.stringify(results, null, 2));

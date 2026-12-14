// Writes bench/canvas/public/strokes.json: bench-user's Scratchpad as the branch's Boox engine decodes it.
// Usage: node bench/export-strokes.mjs  (env: BENCH_ORIGIN, BENCH_TOKEN_FILE, PLAYWRIGHT_MODULE)
// Needs web/src/app/engine-smoke/page.tsx, a local page that puts @/engine on window.zd; not committed.
import { readFileSync, writeFileSync } from "node:fs";

const { chromium } = await import(process.env.PLAYWRIGHT_MODULE ?? "playwright");
const origin = process.env.BENCH_ORIGIN ?? "http://127.0.0.1:43937";
const browser = await chromium.launch({ channel: "chrome", args: ["--no-sandbox"] });
const ctx = await browser.newContext();
await ctx.addCookies([{ name: "zd_token", value: readFileSync(process.env.BENCH_TOKEN_FILE, "utf8").trim(), url: origin }]);
const page = await ctx.newPage();
await page.goto(origin + "/engine-smoke");
await page.waitForFunction(() => window.zd?.engineStatus() && !window.zd.engineStatus().restoring, null, { timeout: 180000 });
const json = await page.evaluate(async () => {
  const zd = window.zd;
  for (let i = 0; ; i++) {
    try {
      await zd.openNotebook(zd.SCRATCHPAD);
      break;
    } catch (err) {
      if (i > 120) throw err;
      await new Promise((r) => setTimeout(r, 1000));
    }
  }
  const ink = zd.heldPaper();
  const round = (v) => Math.round(v * 100) / 100;
  let p = 0;
  const pages = ink.pageIds.map((_, i) => {
    const strokes = [];
    for (let s = ink.strokeAt[i]; s < ink.strokeAt[i + 1]; p += ink.counts[s++]) {
      const xy = [];
      const w = [];
      for (let k = 0; k < ink.counts[s]; k++) {
        xy.push(round(ink.xy[(p + k) * 2]), round(ink.xy[(p + k) * 2 + 1] - ink.origins[i]));
        w.push(round(ink.widths[p + k]));
      }
      strokes.push({ xy, w });
    }
    return { height: ink.heights[i] || ink.sliceHeight, strokes };
  });
  return JSON.stringify({ pageWidth: ink.pageWidth, pages });
});
writeFileSync(new URL("./canvas/public/strokes.json", import.meta.url), json);
const doc = JSON.parse(json);
const strokes = doc.pages.flatMap((page) => page.strokes);
console.log(`${doc.pages.length} pages, ${strokes.length} strokes, ${strokes.reduce((n, s) => n + s.w.length, 0)} points`);
await browser.close();

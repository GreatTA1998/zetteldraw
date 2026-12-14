// Next keeps one in-flight render promise per page and reuses it across requests.
// On Cloudflare that promise cannot settle after its request ends, and later
// homepage requests return 500. Each request must do its own cache read.
import { readdirSync, readFileSync, statSync, writeFileSync } from "node:fs";
import { join } from "node:path";

const root = new URL("../.open-next", import.meta.url);
const needle = "if(n)return n;let{promise:a,resolve:i,reject:s}";
const replacement = "if(n)return t({resolve:e=>Promise.resolve(e),key:e});let{promise:a,resolve:i,reject:s}";
let hits = 0;

function walk(dir) {
  for (const name of readdirSync(dir)) {
    const path = join(dir, name);
    if (statSync(path).isDirectory()) walk(path);
    else if (name.endsWith(".js") || name.endsWith(".mjs")) {
      const src = readFileSync(path, "utf8");
      if (!src.includes(needle)) continue;
      const next = src.split(needle).join(replacement);
      hits += src.split(needle).length - 1;
      writeFileSync(path, next);
    }
  }
}

walk(root.pathname);
if (hits < 1) {
  console.error("response batcher reuse was not found in the Cloudflare build");
  process.exit(1);
}
console.log(`bypassed response batcher reuse in ${hits} places`);

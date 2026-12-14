import fs from "node:fs";
import path from "node:path";

// Turbopack roots at the repo, so Next writes standalone under standalone/web.
// OpenNext reads standalone/.next. Lift that nested tree before the adapter runs.
const root = path.resolve(".next/standalone");
const nested = path.join(root, "web");
if (!fs.existsSync(path.join(nested, ".next"))) process.exit(0);
for (const name of fs.readdirSync(nested)) {
  const from = path.join(nested, name);
  const to = path.join(root, name);
  fs.rmSync(to, { recursive: true, force: true });
  fs.renameSync(from, to);
}
fs.rmSync(nested, { recursive: true, force: true });

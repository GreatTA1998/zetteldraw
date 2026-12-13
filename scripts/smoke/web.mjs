#!/usr/bin/env node
// Authenticated write smoke against the throwaway library. Seeds the fixture,
// then create, rename, place, archive, page move, reorder, delete, and undo.
// Exits 1 on any failure. Reads SESSION_SECRET and DATABASE_URL from the
// environment, or from ZD_SESSION_SECRET_FILE and ZD_DATABASE_URL_FILE.
import { createHash, createHmac } from "node:crypto";
import { execFileSync } from "node:child_process";
import { readFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import { mkdtempSync, writeFileSync, readFileSync as readBytes } from "node:fs";
import { tmpdir } from "node:os";

const OWNER = "staging-throwaway-gate0-20261213";
const OTHER = "107887656487385459243";
const shape = JSON.parse(readFileSync(join(dirname(fileURLToPath(import.meta.url)), "notebook-shape.json"), "utf8"));

function envValue(name, fileName) {
  if (process.env[name]) return process.env[name];
  const file = process.env[fileName];
  if (!file) throw new Error(`${name} or ${fileName} is required`);
  const lines = readFileSync(file, "utf8").split("\n");
  const line = (name === "DATABASE_URL" && lines.find((row) => row.startsWith("DATABASE_URL_POOLER=")))
    || lines.find((row) => row.startsWith(`${name}=`));
  if (!line) throw new Error(`${name} missing from ${fileName}`);
  return line.slice(line.indexOf("=") + 1).trim();
}

const secret = envValue("SESSION_SECRET", "ZD_SESSION_SECRET_FILE").replace(/^SESSION_SECRET=/, "");
const database = process.env.DATABASE_URL_POOLER || process.env.DATABASE_URL || envValue("DATABASE_URL", "ZD_DATABASE_URL_FILE");
const origin = process.env.ZD_SMOKE_ORIGIN || "https://zetteldraw.com";
const inkEnv = Object.fromEntries(readFileSync(process.env.ZD_INK_ENV_FILE || "/cursor/stores/self/internal/cloudflare-ink.env", "utf8").split("\n").filter((line) => line.includes("=")).map((line) => {
  const cut = line.indexOf("=");
  return [line.slice(0, cut), line.slice(cut + 1).trim()];
}));
const payload = Buffer.from(JSON.stringify({ sub: OWNER, email: null, exp: Math.floor(Date.now() / 1000) + 3600 })).toString("base64url");
const token = `zd1.${payload}.${Buffer.from(createHmac("sha256", secret).update(payload).digest()).toString("base64url")}`;

function sql(query) {
  try {
    return execFileSync("psql", [database, "-v", "ON_ERROR_STOP=1", "-At", "-c", query], { encoding: "utf8", stdio: ["ignore", "pipe", "pipe"] }).trim();
  } catch (err) {
    throw new Error(`database query failed: ${String(err.stderr || err.message).replaceAll(database, "database").slice(0, 240)}`);
  }
}

async function inkBytes(notebookId, rev) {
  const res = await fetch(`${origin}/web/notebooks/${notebookId}/ink${rev == null ? "" : `?v=${rev}`}`, {
    headers: { cookie: `zd_token=${token}` },
  });
  if (!res.ok) throw new Error(`ink ${notebookId} ${res.status}`);
  const bytes = new Uint8Array(await res.arrayBuffer());
  const pages = await meta(notebookId);
  if (bytes.byteLength !== pages.ink_bytes) throw new Error(`ink ${notebookId} short ${bytes.byteLength} of ${pages.ink_bytes}`);
  const hash = createHash("sha256").update(bytes).digest("hex");
  if (hash !== pages.ink_hash) throw new Error(`ink ${notebookId} hash mismatch`);
  return bytes;
}

async function hit(path, cookie) {
  const res = await fetch(origin + path, { headers: cookie ? { cookie } : {}, redirect: "manual" });
  const body = await res.arrayBuffer();
  if (res.status === 500 || body.byteLength === 0 && res.status === 200 && path === "/") {
    throw new Error(`${path} ${cookie ? "signed-in" : "cookie-less"} ${res.status} bytes ${body.byteLength}`);
  }
  return res.status;
}

const paperDir = mkdtempSync(join(tmpdir(), "zd-paper-"));
const paperClasses = join(dirname(fileURLToPath(import.meta.url)), "../../app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes");
const onyxBase = process.env.ZD_ONYX_BASE_JAR || "/tmp/onyx-base.jar";

execFileSync("javac", ["-cp", `${paperClasses}:${onyxBase}`, "-d", paperDir, join(dirname(fileURLToPath(import.meta.url)), "PaperCli.java")]);

function paper(args) {
  return execFileSync("java", ["-cp", `${paperDir}:${paperClasses}:${onyxBase}`, "com.zetteldraw.penpoc.PaperCli", ...args], { encoding: "utf8" }).trim();
}

function pageIds(bytes) {
  const file = join(paperDir, "in.zdl");
  writeFileSync(file, bytes);
  const text = paper(["ids", file]);
  return text ? text.split("\n") : [];
}

function strokeCount(bytes, pageId) {
  const file = join(paperDir, "in.zdl");
  writeFileSync(file, bytes);
  return Number(paper(["strokes", file, pageId]));
}

async function putStrokeLog(notebookId) {
  const current = await inkBytes(notebookId);
  const input = join(paperDir, "seed-in.zdl");
  const output = join(paperDir, "seed-out.zdl");
  writeFileSync(input, current);
  paper(["seed", input, output]);
  const bytes = new Uint8Array(readBytes(output));
  const hash = createHash("sha256").update(bytes).digest("hex");
  const put = await fetch(`${inkEnv.INK_WORKER_URL.replace(/\/$/, "")}/ink/${hash}`, {
    method: "PUT",
    headers: { authorization: `Bearer ${inkEnv.INK_TOKEN}`, "content-type": "application/octet-stream" },
    body: bytes,
  });
  if (put.status !== 201 && put.status !== 204) throw new Error(`ink put ${put.status}`);
  const updated = sql(`update notebook_logs l set ink_hash='${hash}', ink_bytes=${bytes.byteLength}, rev=nextval('sync_rev'), updated_at=${Date.now()} from row_owners o where o.table_name='notebooks' and o.row_id=l.notebook_id and o.user_id='${OWNER}' and l.notebook_id='${notebookId}' and l.deleted_at is null returning l.id`);
  if (!updated) throw new Error("stroke log did not update the throwaway notebook");
  return hash;
}

function restoreLog(notebookId, hash, bytes, rev) {
  sql(`update notebook_logs l set ink_hash='${hash}', ink_bytes=${bytes}, rev=nextval('sync_rev'), updated_at=${Date.now()} from row_owners o where o.table_name='notebooks' and o.row_id=l.notebook_id and o.user_id='${OWNER}' and l.notebook_id='${notebookId}' and l.deleted_at is null`);
}

async function meta(notebookId) {
  return call(`notebooks/${notebookId}/pages`);
}

async function commit(notebookId, bytes, base, undoPage) {
  const res = await fetch(`${origin}/api/zd/notebooks/${notebookId}/log`, {
    method: "POST",
    headers: {
      cookie: `zd_token=${token}`,
      "sec-fetch-site": "same-origin",
      "content-type": "application/octet-stream",
      "x-base-hash": base.ink_hash,
      "x-base-rev": String(base.rev),
      ...(undoPage ? { "x-undo-page": undoPage } : {}),
    },
    body: bytes,
  });
  if (!res.ok) throw new Error(`log ${notebookId} ${res.status}: ${(await res.text()).slice(0, 180)}`);
}

async function rewrite(notebookId, args, undoPage) {
  const base = await meta(notebookId);
  const input = join(paperDir, "rewrite-in.zdl");
  const output = join(paperDir, "rewrite-out.zdl");
  writeFileSync(input, await inkBytes(notebookId, base.rev));
  paper([args[0], input, ...args.slice(1), output]);
  await commit(notebookId, new Uint8Array(readBytes(output)), base, undoPage);
}

async function movePage(sourceId, destId, pageId) {
  const source = await meta(sourceId);
  const dest = await meta(destId);
  const sourceFile = join(paperDir, "move-src.zdl");
  const destFile = join(paperDir, "move-dest.zdl");
  writeFileSync(sourceFile, await inkBytes(sourceId, source.rev));
  writeFileSync(destFile, await inkBytes(destId, dest.rev));
  const sourceOut = join(paperDir, "move-src-out.zdl");
  const destOut = join(paperDir, "move-dest-out.zdl");
  paper(["move", sourceFile, destFile, pageId, sourceOut, destOut]);
  const destBytes = new Uint8Array(readBytes(destOut));
  const sourceBytes = new Uint8Array(readBytes(sourceOut));
  const body = new Uint8Array(destBytes.byteLength + sourceBytes.byteLength);
  body.set(destBytes, 0);
  body.set(sourceBytes, destBytes.byteLength);
  const res = await fetch(`${origin}/api/zd/notebooks/${sourceId}/move`, {
    method: "POST",
    headers: {
      cookie: `zd_token=${token}`,
      "sec-fetch-site": "same-origin",
      "content-type": "application/octet-stream",
      "x-base-hash": source.ink_hash,
      "x-base-rev": String(source.rev),
      "x-dest-notebook": destId,
      "x-dest-hash": dest.ink_hash,
      "x-dest-rev": String(dest.rev),
      "x-dest-bytes": String(destBytes.byteLength),
    },
    body,
  });
  if (!res.ok) throw new Error(`move ${res.status}: ${(await res.text()).slice(0, 180)}`);
}

async function createBody(title) {
  const scratch = await inkBytes("scratchpad").catch(() => null);
  let width = 1264;
  let height = 1420;
  if (scratch) {
    const file = join(paperDir, "scratch.zdl");
    writeFileSync(file, scratch);
    [width, height] = paper(["size", file]).split(" ").map(Number);
  }
  const out = join(paperDir, "empty.zdl");
  paper(["empty", out, String(width), String(height)]);
  return { title, parent_id: null, slice_height: height, log_b64: Buffer.from(readBytes(out)).toString("base64") };
}

async function call(path, body) {
  const res = await fetch(`${origin}/api/zd/${path}`, {
    method: body ? "POST" : "GET",
    headers: {
      cookie: `zd_token=${token}`,
      "sec-fetch-site": "same-origin",
      ...(body ? { "content-type": "application/json" } : {}),
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  const text = await res.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch { json = { error: text.slice(0, 180) }; }
  if (!res.ok) {
    const err = new Error(`${path} ${res.status}: ${json?.message || json?.error || text.slice(0, 180)}`);
    err.status = res.status;
    err.body = json;
    throw err;
  }
  return json;
}

function books(list) {
  return list.notebooks.filter((row) => row.kind === "notebook");
}

async function list() {
  return books(await call("notebooks"));
}

function title(i) {
  return `smoke-${String(i).padStart(2, "0")}`;
}

async function seed() {
  let rows = await list();
  const kept = rows.find((row) => row.title === "staging-throwaway") || rows.find((row) => row.title === title(0));
  if (!kept) throw new Error("throwaway library has no page notebook");
  if (kept.title !== title(0)) await call(`notebooks/${kept.id}/rename`, { title: title(0) });
  rows = await list();
  for (const row of rows) {
    if (row.id === kept.id || /^smoke-\d\d$/.test(row.title)) continue;
    const log = await meta(row.id);
    for (const pageId of pageIds(await inkBytes(row.id, log.rev))) await movePage(row.id, "scratchpad", pageId);
    await call(`notebooks/${row.id}/delete`, { ink_hash: (await meta(row.id)).ink_hash });
  }
  rows = await list();
  const have = new Set(rows.map((row) => row.title));
  for (let i = 0; i < shape.rows.length; i++) {
    if (!have.has(title(i))) await call("notebooks", await createBody(title(i)));
  }
  rows = await list();
  const byTitle = new Map(rows.map((row) => [row.title, row]));
  const ids = shape.rows.map((_, i) => byTitle.get(title(i))?.id);
  if (ids.some((id) => !id)) throw new Error("fixture notebook missing after create");
  const values = ids.map((id, i) => {
    const parent = shape.rows[i].parent == null ? "null" : `'${ids[shape.rows[i].parent]}'`;
    const position = shape.rows[i].position.replaceAll("'", "");
    return `('${id}', '${position}', ${parent}, ${shape.rows[i].archived})`;
  }).join(", ");
  const updated = sql(`update notebooks n set position = v.position, parent_id = v.parent_id::uuid, archived = v.archived from row_owners o, (values ${values}) as v(id, position, parent_id, archived) where o.table_name='notebooks' and o.row_id=n.id and o.user_id='${OWNER}' and n.id::text = v.id returning n.id`)
    .split("\n")
    .map((line) => line.trim())
    .filter((line) => /^[0-9a-f-]{36}$/.test(line));
  if (updated.length !== ids.length) throw new Error("shape seed did not update only the throwaway rows");
}

function assertShape(rows) {
  if (rows.length !== shape.notebooks) throw new Error(`notebooks ${rows.length}, expected ${shape.notebooks}`);
  if (rows.filter((row) => row.archived).length !== shape.archived) throw new Error("archived count");
  const byId = new Map(rows.map((row) => [row.id, row]));
  const index = new Map(shape.rows.map((row, i) => [title(i), i]));
  let nested = 0;
  for (let i = 0; i < shape.rows.length; i++) {
    const row = rows.find((item) => item.title === title(i));
    if (!row) throw new Error(`missing ${title(i)}`);
    if (row.position !== shape.rows[i].position) throw new Error(`${title(i)} position ${row.position}`);
    if (Boolean(row.archived) !== shape.rows[i].archived) throw new Error(`${title(i)} archived`);
    const parent = row.parent_id ? byId.get(row.parent_id) : null;
    const parentIndex = parent ? index.get(parent.title) : null;
    if ((parentIndex ?? null) !== shape.rows[i].parent) throw new Error(`${title(i)} parent`);
    if (parentIndex != null) nested++;
  }
  if (nested !== shape.nested) throw new Error(`nested ${nested}`);
  for (const key of ["zzzz-stress-a", "zzzz-stress-b"]) {
    if (!rows.some((row) => row.position === key)) throw new Error(`missing ${key}`);
  }
}

async function checkLive() {
  const listed = await fetch(`${origin}/api/zd/notebooks`, { headers: { cookie: `zd_token=${token}` } });
  if (listed.status === 500) throw new Error(`cold library list 500 ${(await listed.text()).slice(0, 180)}`);
  if (!listed.ok) throw new Error(`cold library list ${listed.status}`);
  const library = await listed.json();
  const logs = await Promise.all(library.notebooks.map(async (notebook) => {
    if (!notebook.ink_hash || !notebook.ink_url) return 0;
    const res = await fetch(origin + notebook.ink_url);
    const body = await res.arrayBuffer();
    if (res.status === 500) throw new Error(`cold ink ${notebook.id} 500`);
    if (!res.ok || body.byteLength !== notebook.ink_bytes) throw new Error(`cold ink ${notebook.id} ${res.status} ${body.byteLength} of ${notebook.ink_bytes}`);
    return body.byteLength;
  }));
  const bare = await fetch(`${origin}/web/ink/${library.notebooks.find((notebook) => notebook.ink_hash)?.ink_hash}`);
  if (bare.status !== 401) throw new Error(`unsigned ink ${bare.status}`);
  console.log(`cold library ok: ${library.notebooks.length} notebooks, ${logs.reduce((sum, n) => sum + n, 0)} bytes`);
  for (let i = 0; i < 24; i++) {
    const anon = await hit("/", "");
    if (anon !== 200) throw new Error(`cookie-less homepage ${anon}`);
    const signed = await hit("/", `zd_token=${token}`);
    if (signed !== 200) throw new Error(`signed-in homepage ${signed}`);
    const listAnon = await hit("/api/zd/notebooks", "");
    if (listAnon === 500) throw new Error("cookie-less library list 500");
    const list = await hit("/api/zd/notebooks", `zd_token=${token}`);
    if (list !== 200) throw new Error(`signed-in library list ${list}`);
  }
  const otherPayload = Buffer.from(JSON.stringify({ sub: OTHER, email: null, exp: Math.floor(Date.now() / 1000) + 600 })).toString("base64url");
  const other = `zd1.${otherPayload}.${Buffer.from(createHmac("sha256", secret).update(otherPayload).digest()).toString("base64url")}`;
  const pages = await fetch(`${origin}/api/zd/notebooks/scratchpad/pages`, { headers: { cookie: `zd_token=${other}` } });
  if (!pages.ok) throw new Error(`scratchpad pages ${pages.status}`);
  const log = await pages.json();
  const ink = await fetch(`${origin}/web/notebooks/scratchpad/ink?v=${log.rev}`, { headers: { cookie: `zd_token=${other}` } });
  const bytes = new Uint8Array(await ink.arrayBuffer());
  const hash = createHash("sha256").update(bytes).digest("hex");
  if (!ink.ok || bytes.byteLength !== log.ink_bytes || hash !== log.ink_hash) {
    throw new Error(`scratchpad ink ${ink.status} ${bytes.byteLength} of ${log.ink_bytes}`);
  }
  console.log(`live ok: homepage and library 24 times, scratchpad ${bytes.byteLength} bytes`);
}

async function main() {
  const session = await fetch(`${origin.replace(/\/$/, "")}/api/session`, { headers: { cookie: `zd_token=${token}` } });
  if (!session.ok) throw new Error(`session ${session.status}`);
  if (process.env.ZD_SMOKE_SEED_ONLY) {
    await seed();
    console.log("seed ok");
    return;
  }
  const otherBefore = sql(`select count(*) from notebooks n join row_owners o on o.table_name='notebooks' and o.row_id=n.id where o.user_id='${OTHER}' and n.deleted_at is null`);
  await seed();
  let rows = await list();
  assertShape(rows);
  const host = rows.find((row) => row.title === title(0));
  const dest = rows.find((row) => row.title === title(1));
  const pages = pageIds(await inkBytes(host.id)).map((id) => ({ id }));
  if (pages.length < 1) throw new Error("page notebook is empty");
  const page = pages[0];
  const failures = [];
  const step = async (name, fn) => {
    try { await fn(); } catch (err) { failures.push(`${name}: ${err.message || err}`); }
  };
  await step("live homepage", checkLive);
  await step("rename", async () => {
    await call(`notebooks/${dest.id}/rename`, { title: "smoke-renamed" });
    await call(`notebooks/${dest.id}/rename`, { title: title(1) });
  });
  await step("place", async () => {
    await call(`notebooks/${dest.id}/place`, { parent_id: host.id, before_id: null });
    const parent = shape.rows[1].parent == null ? null : rows.find((row) => row.title === title(shape.rows[1].parent)).id;
    await call(`notebooks/${dest.id}/place`, { parent_id: parent, before_id: null });
  });
  await step("archive", async () => {
    await call(`notebooks/${dest.id}/archive`, { archived: !shape.rows[1].archived });
    await call(`notebooks/${dest.id}/archive`, { archived: shape.rows[1].archived });
  });
  await step("move", async () => {
    await movePage(host.id, dest.id, page.id);
    if (!pageIds(await inkBytes(dest.id)).includes(page.id)) throw new Error("move did not land");
    await movePage(dest.id, host.id, page.id);
  });
  await step("move across notebooks", async () => {
    execFileSync("node", [join(dirname(fileURLToPath(import.meta.url)), "move.mjs")], {
      stdio: "inherit",
      env: { ...process.env, ZD_SMOKE_ORIGIN: origin, ZD_SMOKE_COOKIE: `zd_token=${token}`, ZD_SMOKE_NOTEBOOK: host.id, ZD_SMOKE_OTHER: dest.id },
    });
    await movePage(dest.id, host.id, page.id);
    if (!pageIds(await inkBytes(host.id)).includes(page.id)) throw new Error("moved page was not restored");
  });
  await step("reorder", async () => {
    const order = pageIds(await inkBytes(host.id));
    if (order.length > 1) await rewrite(host.id, ["reorder", order[0], ""]);
  });
  await step("reject stale hash, rev, and length", async () => {
    const base = await meta(host.id);
    const bytes = await inkBytes(host.id, base.rev);
    const post = (headers, body) => fetch(`${origin}/api/zd/notebooks/${host.id}/log`, {
      method: "POST",
      headers: { cookie: `zd_token=${token}`, "sec-fetch-site": "same-origin", "content-type": "application/octet-stream", ...headers },
      body,
    });
    const staleHash = await post({ "x-base-hash": "0".repeat(64), "x-base-rev": String(base.rev) }, bytes);
    if (staleHash.ok) throw new Error("stale hash was accepted");
    const staleRev = await post({ "x-base-hash": base.ink_hash, "x-base-rev": String(base.rev - 1) }, bytes);
    if (staleRev.ok) throw new Error("stale rev was accepted");
    const empty = await post({ "x-base-hash": base.ink_hash, "x-base-rev": String(base.rev) }, new Uint8Array());
    if (empty.ok) throw new Error("empty log was accepted");
    const after = await meta(host.id);
    if (after.ink_hash !== base.ink_hash || after.rev !== base.rev) throw new Error("rejected write changed the log");
  });
  await step("delete and undo", async () => {
    await rewrite(host.id, ["delete", page.id], page.id);
    await call(`pages/${page.id}/undo`, {});
  });
  await step("create", async () => {
    const created = await call("notebooks", await createBody("smoke-created"));
    const listed = await list();
    if (!listed.some((row) => row.id === created.notebook_id)) throw new Error("created notebook missing from the list");
    await call(`notebooks/${created.notebook_id}/delete`, { ink_hash: (await meta(created.notebook_id)).ink_hash });
  });
  await step("create move ink", async () => {
    const log = sql(`select l.ink_hash||' '||l.ink_bytes||' '||l.rev||' '||l.slice_height from notebook_logs l join row_owners o on o.table_name='notebooks' and o.row_id=l.notebook_id where o.user_id='${OWNER}' and l.notebook_id='${host.id}' and l.deleted_at is null`);
    const [hash, bytes, rev, sliceHeight] = log.split(" ");
    if (!hash) throw new Error("throwaway notebook log missing");
    try {
      await putStrokeLog(host.id);
      if (strokeCount(await inkBytes(host.id), page.id) < 1) throw new Error("seeded page has no strokes");
      const created = await call("notebooks", await createBody("smoke-ink-dest"));
      const empty = await inkBytes(created.notebook_id);
      if (strokeCount(empty, page.id) !== 0) throw new Error("new notebook already has the page");
      await movePage(host.id, created.notebook_id, page.id);
      const destLog = await call(`notebooks/${created.notebook_id}/pages`);
      if (!pageIds(await inkBytes(created.notebook_id, destLog.rev)).includes(page.id)) throw new Error("moved page missing from the new notebook");
      if (strokeCount(await inkBytes(created.notebook_id, destLog.rev), page.id) < 1) throw new Error("moved page ink has no strokes");
      await movePage(created.notebook_id, host.id, page.id);
      await call(`notebooks/${created.notebook_id}/delete`, { ink_hash: (await meta(created.notebook_id)).ink_hash });
    } finally {
      restoreLog(host.id, hash, bytes, rev);
    }
  });
  await step("page grid", async () => {
    const base = await meta(host.id);
    try {
      const input = join(paperDir, "pages-in.zdl");
      const output = join(paperDir, "pages-out.zdl");
      writeFileSync(input, await inkBytes(host.id, base.rev));
      paper(["pages", input, "4", output]);
      const ids = pageIds(readBytes(output));
      if (ids.length < 4) throw new Error(`seeded ${ids.length} pages`);
      if (strokeCount(readBytes(output), ids[ids.length - 1]) < 1) throw new Error("last page has no strokes");
      await commit(host.id, new Uint8Array(readBytes(output)), base);
      const switched = await call("notebooks", await createBody("smoke-switch"));
      await movePage(host.id, switched.notebook_id, ids[0]);
      try {
        execFileSync("node", [join(dirname(fileURLToPath(import.meta.url)), "switch.mjs")], {
          stdio: "inherit",
          env: {
            ...process.env,
            ZD_SMOKE_ORIGIN: origin,
            ZD_SMOKE_COOKIE: `zd_token=${token}`,
            ZD_SMOKE_NOTEBOOK: host.id,
            ZD_SMOKE_OTHER: switched.notebook_id,
          },
        });
      } finally {
        await movePage(switched.notebook_id, host.id, ids[0]).catch(() => {});
        await call(`notebooks/${switched.notebook_id}/delete`, { ink_hash: (await meta(switched.notebook_id)).ink_hash }).catch(() => {});
      }
      execFileSync("node", [join(dirname(fileURLToPath(import.meta.url)), "pages.mjs")], {
        stdio: "inherit",
        env: {
          ...process.env,
          ZD_SMOKE_ORIGIN: origin,
          ZD_SMOKE_COOKIE: `zd_token=${token}`,
          ZD_SMOKE_NOTEBOOK: host.id,
          ZD_SMOKE_PAGES: String(ids.length),
        },
      });
    } finally {
      restoreLog(host.id, base.ink_hash, base.ink_bytes, base.rev);
    }
  });
  await movePage(dest.id, host.id, page.id).catch(() => {});
  await call(`pages/${page.id}/undo`, {}).catch(() => {});
  await call(`notebooks/${dest.id}/rename`, { title: title(1) }).catch(() => {});
  await seed();
  assertShape(await list());
  const restored = pageIds(await inkBytes(host.id));
  if (!restored.includes(page.id)) failures.push("moved page was not restored");
  const otherAfter = sql(`select count(*) from notebooks n join row_owners o on o.table_name='notebooks' and o.row_id=n.id where o.user_id='${OTHER}' and n.deleted_at is null`);
  if (otherAfter !== otherBefore) failures.push("other library notebook count changed");
  if (failures.length) throw new Error(failures.join(" | "));
  console.log(`smoke ok: ${shape.notebooks} notebooks, create/rename/place/archive/move/reorder/delete/undo`);
}

main().catch((err) => {
  console.error(err.message || err);
  process.exit(1);
});

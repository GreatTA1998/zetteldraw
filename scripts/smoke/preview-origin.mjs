#!/usr/bin/env node
// Local origin for the matrix: UI from the Worker preview, ink from the sync Worker.
// zetteldraw.com routes /web to the sync Worker. The preview Worker does not.
import { createServer } from "node:http";

const listen = Number(process.env.ZD_PREVIEW_PORT || 43951);
const ui = process.env.ZD_PREVIEW_UI || "http://127.0.0.1:43941";
const ink = process.env.ZD_PREVIEW_INK || "https://zetteldraw-sync.eltonlin1998.workers.dev";

createServer(async (req, res) => {
  const target = (req.url || "/").startsWith("/web/") ? ink : ui;
  const headers = { ...req.headers, host: new URL(target).host };
  delete headers["accept-encoding"];
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  let upstream;
  try {
    upstream = await fetch(target + req.url, {
      method: req.method,
      headers,
      body: req.method === "GET" || req.method === "HEAD" ? undefined : Buffer.concat(chunks),
      redirect: "manual",
    });
  } catch {
    res.writeHead(502);
    res.end("preview upstream unavailable");
    return;
  }
  const headersOut = Object.fromEntries(upstream.headers);
  delete headersOut["content-encoding"];
  delete headersOut["content-length"];
  delete headersOut["transfer-encoding"];
  res.writeHead(upstream.status, headersOut);
  res.end(Buffer.from(await upstream.arrayBuffer()));
}).listen(listen, "127.0.0.1", () => console.log(`preview origin http://127.0.0.1:${listen}`));

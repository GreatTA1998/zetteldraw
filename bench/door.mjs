// Local stand-in for the door Worker: /web/*, /sync/*, /healthz go to the sync Worker, the rest to Next.js.
// Usage: node bench/door.mjs <port> <sync port> <next port>
import http from "node:http";

const [port, syncPort, webPort] = process.argv.slice(2).map(Number);
http
  .createServer((req, res) => {
    const sync = /^\/(web|sync|healthz)(\/|$|\?)/.test(req.url);
    const up = http.request({ host: "127.0.0.1", port: sync ? syncPort : webPort, path: req.url, method: req.method, headers: req.headers }, (r) => {
      res.writeHead(r.statusCode, r.headers);
      r.pipe(res);
    });
    up.on("error", () => {
      res.writeHead(502);
      res.end();
    });
    req.pipe(up);
  })
  .listen(port, "127.0.0.1");

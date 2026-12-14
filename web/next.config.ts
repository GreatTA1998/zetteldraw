import path from "node:path";
import type { NextConfig } from "next";

const nextConfig: NextConfig = {
  // The Docker image runs the self-contained server; `next start` (Render, local) needs the default output.
  output: process.env.NEXT_OUTPUT === "standalone" ? "standalone" : undefined,
  turbopack: {
    root: path.resolve(process.cwd(), ".."),
  },
  devIndicators: false,
  // Dev only: lets the dev server be opened as 127.0.0.1 or from a LAN address, not just localhost.
  allowedDevOrigins: ["127.0.0.1", ...(process.env.ZD_DEV_ORIGINS?.split(",").filter(Boolean) ?? [])],
  // In production the door Worker answers these before Next.js; next dev proxies them to ZD_SERVER_URL,
  // buffering each body up to this size (whole ink logs are uploaded in one request).
  experimental: { proxyClientMaxBodySize: "256mb" },
  rewrites: async () =>
    process.env.NODE_ENV === "development" && process.env.ZD_SERVER_URL
      ? ["/healthz", "/sync/:path*", "/web/:path*"].map((source) => ({ source, destination: `${process.env.ZD_SERVER_URL}${source}` }))
      : [],
};

export default nextConfig;

import { initOpenNextCloudflareForDev } from "@opennextjs/cloudflare";
initOpenNextCloudflareForDev();

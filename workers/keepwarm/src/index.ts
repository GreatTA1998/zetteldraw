/**
 * Keep zetteldraw-web (Render free) awake so https://zetteldraw.com/apk
 * does not show "Application loading" while GoDaddy→Cloudflare NS is pending.
 * Cron every 10 minutes (< Render's ~15 min sleep).
 * Does not change tip bytes — only HEADs apex.
 */
const TARGETS = ["https://zetteldraw.com/", "https://zetteldraw.com/apk"] as const;

type PingRow = {
  url: string;
  status?: number;
  ms: number;
  release?: string | null;
  render?: string | null;
  error?: string;
};

async function ping(): Promise<{ ok: boolean; at: string; out: PingRow[] }> {
  const out: PingRow[] = [];
  for (const url of TARGETS) {
    const t0 = Date.now();
    try {
      const res = await fetch(url, {
        method: "HEAD",
        redirect: "follow",
        headers: { "user-agent": "zetteldraw-keepwarm/1" },
      });
      out.push({
        url,
        status: res.status,
        ms: Date.now() - t0,
        release: res.headers.get("x-zetteldraw-release"),
        render: res.headers.get("x-render-origin-server"),
      });
    } catch (e) {
      out.push({
        url,
        error: e instanceof Error ? e.message : String(e),
        ms: Date.now() - t0,
      });
    }
  }
  return {
    ok: out.every((r) => typeof r.status === "number" && r.status < 500),
    at: new Date().toISOString(),
    out,
  };
}

export default {
  async scheduled(_event: ScheduledEvent, _env: unknown, ctx: ExecutionContext): Promise<void> {
    ctx.waitUntil(ping());
  },
  async fetch(): Promise<Response> {
    return Response.json(await ping());
  },
};

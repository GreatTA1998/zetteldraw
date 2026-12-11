const REPO = process.env.ZD_APK_REPO ?? "GreatTA1998/zetteldraw";
const ASSET = "zetteldraw.apk";
/** Gradle debug builds are often uploaded under this basename by mistake. */
const ASSET_ALIASES = ["app-debug.apk"];
/**
 * Public tip mirror — durable tip blob on Cloudflare R2 (Worker front door).
 * workers.dev until tip.zetteldraw.com NS cutover; override via env anytime.
 *
 * Do not cache tag/size across requests: publish uploads the APK before
 * release.json, and a 5‑minute process cache stamped v245 while already
 * streaming the new body (split-brain on /apk).
 */
/**
 * Tip Worker base — keep in lockstep with server/src/storage-config.ts DEFAULT_TIP_BASE.
 * Override with ZD_APK_MIRROR_URL / ZD_APK_MIRROR_META_URL or TIP_BASE_URL.
 */
const TIP_BASE = (
  process.env.TIP_BASE_URL ??
  process.env.ZD_APK_MIRROR_BASE ??
  "https://zetteldraw-tip.eltonlin1998.workers.dev"
).replace(/\/$/, "");
const DEFAULT_MIRROR_APK = `${TIP_BASE}/zetteldraw.apk`;
const DEFAULT_MIRROR_META = `${TIP_BASE}/release.json`;

const MIRROR_APK = process.env.ZD_APK_MIRROR_URL ?? DEFAULT_MIRROR_APK;
const MIRROR_META = process.env.ZD_APK_MIRROR_META_URL ?? DEFAULT_MIRROR_META;

type Release = { tag: string; url: string; size: number | null };
type GhAsset = { name: string; size: number; browser_download_url: string };
type GhRelease = { tag_name: string; assets: GhAsset[] };
type MirrorMeta = { tag?: string; sha256?: string; filename?: string; size?: number };

function githubHeaders(): HeadersInit {
  const headers: Record<string, string> = {
    accept: "application/vnd.github+json",
    "user-agent": "zetteldraw-web",
  };
  if (process.env.GITHUB_TOKEN) headers.authorization = `Bearer ${process.env.GITHUB_TOKEN}`;
  return headers;
}

function toRelease(tag: string, asset: GhAsset): Release {
  return { tag, url: asset.browser_download_url, size: asset.size };
}

function pickAsset(body: GhRelease): Release | null {
  const preferred = body.assets.find((a) => a.name === ASSET);
  if (preferred) return toRelease(body.tag_name, preferred);

  for (const name of ASSET_ALIASES) {
    const alias = body.assets.find((a) => a.name === name);
    if (alias) return toRelease(body.tag_name, alias);
  }

  // Single APK under any name (e.g. zetteldraw-v47.apk) is still the release build.
  const apkAssets = body.assets.filter((a) => a.name.toLowerCase().endsWith(".apk"));
  if (apkAssets.length === 1) return toRelease(body.tag_name, apkAssets[0]);

  return null;
}

async function fromMirror(): Promise<Release> {
  const metaRes = await fetch(MIRROR_META, {
    headers: { "user-agent": "zetteldraw-web" },
    cache: "no-store",
  });
  if (!metaRes.ok) throw new Error(`tip mirror meta ${metaRes.status}`);
  const meta = (await metaRes.json()) as MirrorMeta;
  const tag = typeof meta.tag === "string" && meta.tag.trim() ? meta.tag.trim() : "";
  if (!tag) throw new Error("tip mirror meta missing tag");

  const head = await fetch(MIRROR_APK, {
    method: "HEAD",
    headers: { "user-agent": "zetteldraw-web" },
    cache: "no-store",
  });
  if (!head.ok) throw new Error(`tip mirror apk ${head.status}`);
  const lengthHeader = head.headers.get("content-length");
  const size =
    typeof meta.size === "number" && meta.size > 0
      ? meta.size
      : lengthHeader
        ? Number(lengthHeader)
        : null;

  return { tag, url: MIRROR_APK, size: Number.isFinite(size) ? size : null };
}

async function fromApi(): Promise<Release> {
  const res = await fetch(`https://api.github.com/repos/${REPO}/releases/latest`, {
    headers: githubHeaders(),
    cache: "no-store",
  });
  if (!res.ok) throw new Error(`GitHub API ${res.status}`);
  const body = (await res.json()) as GhRelease;
  const latest = pickAsset(body);
  if (latest) return latest;
  // Latest tag with no usable APK used to 502 the tip. Prefer an older release that still has one.
  return fromRecentReleases(body.tag_name);
}

async function fromRecentReleases(skipTag: string): Promise<Release> {
  const res = await fetch(`https://api.github.com/repos/${REPO}/releases?per_page=10`, {
    headers: githubHeaders(),
    cache: "no-store",
  });
  if (!res.ok) throw new Error(`GitHub releases list ${res.status}`);
  const list = (await res.json()) as GhRelease[];
  for (const body of list) {
    if (body.tag_name === skipTag) continue;
    const hit = pickAsset(body);
    if (hit) return hit;
  }
  throw new Error(`no release in the last ${list.length} has an APK asset (latest ${skipTag} missing it)`);
}

// Unlike the API, the github.com redirect isn't subject to the 60/hour unauthenticated limit
// that Render's shared egress IPs can exhaust.
async function redirectFor(assetName: string): Promise<Release | null> {
  const res = await fetch(`https://github.com/${REPO}/releases/latest/download/${assetName}`, {
    redirect: "manual",
    cache: "no-store",
  });
  const location = res.headers.get("location") ?? "";
  const tag = location.match(/\/releases\/download\/([^/]+)\//)?.[1];
  if (!tag) return null;
  return { tag: decodeURIComponent(tag), url: new URL(location, res.url).toString(), size: null };
}

async function fromRedirect(): Promise<Release> {
  for (const name of [ASSET, ...ASSET_ALIASES]) {
    const hit = await redirectFor(name);
    if (hit) return hit;
  }
  throw new Error("no release redirect for APK assets");
}

async function fromGithub(): Promise<Release> {
  try {
    return await fromApi();
  } catch {
    return await fromRedirect();
  }
}

async function latestRelease(): Promise<Release> {
  try {
    return await fromMirror();
  } catch {
    return await fromGithub();
  }
}

function apkHeaders(release: Release, length: string | null): Headers {
  const name = `zetteldraw-${release.tag.replace(/[^\w.-]/g, "_")}.apk`;
  const headers = new Headers({
    "content-type": "application/vnd.android.package-archive",
    "content-disposition": `attachment; filename="${name}"`,
    "cache-control": "no-store",
    "x-zetteldraw-release": release.tag,
  });
  if (length) headers.set("content-length", length);
  return headers;
}

function unavailable(error: unknown): Response {
  const message = error instanceof Error ? error.message : String(error);
  return new Response(`The Zetteldraw APK is unavailable right now (${message}). Try again in a minute.\n`, {
    status: 502,
    headers: { "content-type": "text/plain; charset=utf-8", "cache-control": "no-store" },
  });
}

/** Prefer the tip Worker's release header when proxying so tag cannot lag the body. */
function releaseForUpstream(release: Release, upstream: Headers): Release {
  const tag = upstream.get("x-zetteldraw-release")?.trim();
  return tag && tag !== release.tag ? { ...release, tag } : release;
}

export async function apkGet(): Promise<Response> {
  try {
    const release = await latestRelease();
    const upstream = await fetch(release.url, { headers: { "user-agent": "zetteldraw-web" }, cache: "no-store" });
    if (!upstream.ok || !upstream.body) throw new Error(`asset download ${upstream.status}`);
    const tagged = releaseForUpstream(release, upstream.headers);
    const length = upstream.headers.get("content-length") ?? (tagged.size ? String(tagged.size) : null);
    return new Response(upstream.body, { status: 200, headers: apkHeaders(tagged, length) });
  } catch (error) {
    return unavailable(error);
  }
}

export async function apkHead(): Promise<Response> {
  try {
    const release = await latestRelease();
    const probe = await fetch(release.url, {
      method: "HEAD",
      headers: { "user-agent": "zetteldraw-web" },
      cache: "no-store",
    });
    if (!probe.ok) throw new Error(`asset head ${probe.status}`);
    const tagged = releaseForUpstream(release, probe.headers);
    const length = probe.headers.get("content-length") ?? (tagged.size ? String(tagged.size) : null);
    return new Response(null, { status: 200, headers: apkHeaders(tagged, length) });
  } catch (error) {
    return unavailable(error);
  }
}

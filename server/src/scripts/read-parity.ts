/**
 * Read-only parity: same bearer against two bases.
 * Compares GET /web/notebooks, /web/notebooks/scratchpad/pages?links=0,
 * /sync/log-heads, and /sync/pull?since=0&limit=50.
 */
const left = required("PARITY_LEFT");
const right = required("PARITY_RIGHT");
const token = required("PARITY_TOKEN");
const paths = [
  "/web/notebooks",
  "/web/notebooks/scratchpad/pages?links=0",
  "/sync/log-heads",
  "/sync/pull?since=0&limit=50",
];

let bad = 0;
for (const path of paths) {
  const [a, b] = await Promise.all([get(left, path), get(right, path)]);
  const same = a.status === b.status && stable(a.body) === stable(b.body);
  console.log(`${same ? "match" : "DIFF"} ${path} ${a.status}/${b.status}`);
  if (!same) bad++;
}
if (bad) process.exit(1);

function required(name: string): string {
  const value = process.env[name]?.trim();
  if (!value) throw new Error(`${name} is required`);
  return value.replace(/\/$/, "");
}

async function get(base: string, path: string): Promise<{ status: number; body: string }> {
  const res = await fetch(base + path, { headers: { authorization: `Bearer ${token}` } });
  return { status: res.status, body: await res.text() };
}

function stable(text: string): string {
  try {
    return JSON.stringify(sort(JSON.parse(text)));
  } catch {
    return text;
  }
}

function sort(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(sort);
  if (value && typeof value === "object") {
    return Object.fromEntries(
      Object.entries(value as Record<string, unknown>)
        .sort(([a], [b]) => a.localeCompare(b))
        .map(([k, v]) => [k, sort(v)]),
    );
  }
  return value;
}

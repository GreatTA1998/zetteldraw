import { createRemoteJWKSet, jwtVerify } from "jose";

export type GoogleUser = { id: string; email: string | null };
export type Principal = { kind: "google"; user: GoogleUser } | { kind: "device"; token: string };

const ACCESS_PREFIX = "zd1.";
/** The only account the optional smoke key can act as. */
export const SMOKE_SUB = "staging-throwaway-gate0-20261213";
const googleJwks = createRemoteJWKSet(new URL("https://www.googleapis.com/oauth2/v3/certs"));

function b64url(buf: ArrayBuffer | Uint8Array | string): string {
  const bytes =
    typeof buf === "string" ? new TextEncoder().encode(buf) : buf instanceof ArrayBuffer ? new Uint8Array(buf) : buf;
  let s = "";
  for (const b of bytes) s += String.fromCharCode(b);
  return btoa(s).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

function fromB64url(s: string): Uint8Array {
  const pad = "=".repeat((4 - (s.length % 4)) % 4);
  const b64 = (s + pad).replace(/-/g, "+").replace(/_/g, "/");
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

async function hmacSha256(secret: string, payload: string): Promise<string> {
  const key = await crypto.subtle.importKey(
    "raw",
    new TextEncoder().encode(secret),
    { name: "HMAC", hash: "SHA-256" },
    false,
    ["sign"],
  );
  return b64url(await crypto.subtle.sign("HMAC", key, new TextEncoder().encode(payload)));
}

function timingSafeEqual(a: string, b: string): boolean {
  const x = new TextEncoder().encode(a);
  const y = new TextEncoder().encode(b);
  if (x.byteLength !== y.byteLength) return false;
  return crypto.subtle.timingSafeEqual(x, y);
}

export async function issueAccessToken(
  user: GoogleUser,
  secret: string,
  ttlSec = 60 * 60 * 24 * 30,
): Promise<{ access_token: string; expires_in: number }> {
  const exp = Math.floor(Date.now() / 1000) + ttlSec;
  const payload = b64url(JSON.stringify({ sub: user.id, email: user.email, exp }));
  const sig = await hmacSha256(secret, payload);
  return { access_token: `${ACCESS_PREFIX}${payload}.${sig}`, expires_in: ttlSec };
}

export async function verifyAccessToken(token: string, secret: string): Promise<GoogleUser | null> {
  if (!token.startsWith(ACCESS_PREFIX)) return null;
  const body = token.slice(ACCESS_PREFIX.length);
  const dot = body.lastIndexOf(".");
  if (dot < 0) return null;
  const payload = body.slice(0, dot);
  const sig = body.slice(dot + 1);
  const expected = await hmacSha256(secret, payload);
  if (!timingSafeEqual(sig, expected)) return null;
  try {
    const data = JSON.parse(new TextDecoder().decode(fromB64url(payload))) as {
      sub?: unknown;
      email?: unknown;
      exp?: unknown;
    };
    if (typeof data.sub !== "string" || typeof data.exp !== "number") return null;
    if (data.exp * 1000 < Date.now()) return null;
    return { id: data.sub, email: typeof data.email === "string" ? data.email : null };
  } catch {
    return null;
  }
}

export async function verifyGoogleIdToken(
  idToken: string,
  audiences: string[],
): Promise<GoogleUser | null> {
  if (audiences.length === 0) return null;
  try {
    const { payload } = await jwtVerify(idToken, googleJwks, {
      issuer: ["https://accounts.google.com", "accounts.google.com"],
      audience: audiences,
    });
    if (typeof payload.sub !== "string" || !payload.sub) return null;
    return { id: payload.sub, email: typeof payload.email === "string" ? payload.email : null };
  } catch {
    return null;
  }
}

export async function resolveBearer(
  authorization: string | undefined,
  opts: {
    sessionSecret: string;
    smokeSecret?: string;
    deviceTokens: string[];
    googleClientIds: string[];
    libraryClaimed: boolean;
    rejectDeviceTokensAfterClaim: boolean;
  },
): Promise<Principal | null> {
  const token = (authorization ?? "").startsWith("Bearer ")
    ? (authorization as string).slice(7).trim()
    : "";
  if (!token) return null;
  let sessionUser = await verifyAccessToken(token, opts.sessionSecret);
  if (!sessionUser && opts.smokeSecret) {
    const smoke = await verifyAccessToken(token, opts.smokeSecret);
    if (smoke?.id === SMOKE_SUB) sessionUser = smoke;
  }
  if (sessionUser) return { kind: "google", user: sessionUser };
  if (token.includes(".")) {
    const googleUser = await verifyGoogleIdToken(token, opts.googleClientIds);
    if (googleUser) return { kind: "google", user: googleUser };
  }
  if (opts.deviceTokens.some((t) => t && timingSafeEqual(token, t))) {
    if (opts.rejectDeviceTokensAfterClaim && opts.libraryClaimed) return null;
    return { kind: "device", token };
  }
  return null;
}

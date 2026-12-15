import assert from "node:assert/strict";
// Workers expose timingSafeEqual on crypto.subtle; Node does not.
(crypto.subtle as unknown as { timingSafeEqual: (a: Uint8Array, b: Uint8Array) => boolean }).timingSafeEqual ??= (a, b) =>
  a.byteLength === b.byteLength && a.every((v, i) => v === b[i]);
const { issueAccessToken, resolveBearer, SMOKE_SUB } = await import("./auth.ts");

const base = { sessionSecret: "main-secret", deviceTokens: [], googleClientIds: [], libraryClaimed: false, rejectDeviceTokensAfterClaim: true };
const bearer = async (id: string, secret: string) => `Bearer ${(await issueAccessToken({ id, email: null }, secret)).access_token}`;
const who = async (auth: string, smokeSecret?: string) => {
  const p = await resolveBearer(auth, { ...base, smokeSecret });
  return p?.kind === "google" ? p.user.id : null;
};

assert.equal(await who(await bearer("real-user", "main-secret"), "smoke-secret"), "real-user", "main key unchanged");
assert.equal(await who(await bearer(SMOKE_SUB, "smoke-secret"), "smoke-secret"), SMOKE_SUB, "smoke key acts as the throwaway");
assert.equal(await who(await bearer("real-user", "smoke-secret"), "smoke-secret"), null, "smoke key cannot act as anyone else");
assert.equal(await who(await bearer("107887656487385459243", "smoke-secret"), "smoke-secret"), null, "smoke key cannot act as Elton");
assert.equal(await who(await bearer(SMOKE_SUB, "smoke-secret")), null, "no smoke secret set: feature is off");
assert.equal(await who(await bearer(SMOKE_SUB, "wrong"), "smoke-secret"), null, "wrong key");
console.log("auth smoke key ok");

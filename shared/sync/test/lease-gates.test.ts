import { describe, expect, it } from "vitest";
import {
  assertCanPush,
  cancelHandOff,
  claimWriter,
  CLOUD_LEASE_TTL_MS,
  getWriterStatus,
  handOff,
  NotLiveWriter,
  prepareSeal,
  releaseCloudDevice,
} from "../src/index.js";
import { FakePostgres, makeZdlBlob, MemoryR2Store } from "./harness.js";

const USER = "user-gates";
const DEV = "device-live";
const OTHER = "device-other";
const LOG = "11111111-1111-4111-8111-111111111111";
const PAGE = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";

describe("lease gates that the Fastify twin used to pin", () => {
  it("blocks Hand off until Prepare transfer, even when backup is ready", async () => {
    const db = new FakePostgres();
    await claimWriter(db, USER, DEV, "Boox", { now: 100 });
    const status = await getWriterStatus(db, USER, true, 100);
    expect(status.can_hand_off).toBe(false);
    await expect(handOff(db, USER, true, { now: 110 })).rejects.toThrow(/Prepare transfer/i);
  });

  it("blocks Hand off until backup is ready even after Prepare transfer", async () => {
    const db = new FakePostgres();
    const r2 = new MemoryR2Store();
    const blob = await makeZdlBlob([PAGE], 1);
    await r2.put(blob.hash, blob.bytes);
    await claimWriter(db, USER, DEV, "Boox", { now: 100 });
    await prepareSeal(db, r2, { kind: "user", userId: USER }, DEV, "Boox", [{ id: LOG, ink_hash: blob.hash }], 120);
    await expect(handOff(db, USER, false, { now: 130 })).rejects.toThrow(/backup not ready/i);
  });

  it("assertCanPush rejects a second device while the first holds the lease", async () => {
    const db = new FakePostgres();
    await claimWriter(db, USER, DEV, "Live", { now: 100 });
    await expect(assertCanPush(db, { kind: "user", userId: USER }, OTHER, 110)).rejects.toBeInstanceOf(NotLiveWriter);
  });

  it("binds the cloud lease to one browser engine and lets another browser take it over", async () => {
    const db = new FakePostgres();
    const scope = { kind: "user", userId: USER } as const;
    const BROWSER = "web-browser-one";
    const SECOND = "web-browser-two";
    const r2 = new MemoryR2Store();
    const blob = await makeZdlBlob([PAGE], 1);
    await r2.put(blob.hash, blob.bytes);
    await claimWriter(db, USER, DEV, "Boox", { now: 100 });
    await prepareSeal(db, r2, scope, DEV, "Boox", [{ id: LOG, ink_hash: blob.hash }], 110);
    const live = await handOff(db, USER, true, { deviceId: BROWSER, now: 120 });
    expect(live.lease_state).toBe("cloud_live");
    expect(live.cloud_device_id).toBe(BROWSER);
    expect((await claimWriter(db, USER, BROWSER, "", { now: 130 })).status).toBe("already");
    await expect(claimWriter(db, USER, DEV, "Boox", { now: 130 })).rejects.toBeInstanceOf(NotLiveWriter);
    await expect(assertCanPush(db, scope, SECOND, 130)).rejects.toBeInstanceOf(NotLiveWriter);
    await assertCanPush(db, scope, BROWSER, 140);
    expect((await getWriterStatus(db, USER, true, 140)).can_cancel_cloud).toBe(false);
    await expect(cancelHandOff(db, USER, true, 150)).rejects.toThrow(/Hand back/);

    const moved = await handOff(db, USER, true, { deviceId: SECOND, now: 160 });
    expect(moved.lease_state).toBe("cloud_live");
    expect(moved.cloud_device_id).toBe(SECOND);
    await expect(assertCanPush(db, scope, BROWSER, 170)).rejects.toBeInstanceOf(NotLiveWriter);
    await assertCanPush(db, scope, SECOND, 170);
  });

  it("fences a cloud browser after the heartbeat expires, and release clears only that browser", async () => {
    const db = new FakePostgres();
    const scope = { kind: "user", userId: USER } as const;
    const A = "web-browser-one";
    const B = "web-browser-two";
    const r2 = new MemoryR2Store();
    const blob = await makeZdlBlob([PAGE], 1);
    await r2.put(blob.hash, blob.bytes);
    await claimWriter(db, USER, DEV, "Boox", { now: 100 });
    await prepareSeal(db, r2, scope, DEV, "Boox", [{ id: LOG, ink_hash: blob.hash }], 110);
    const t0 = 1_000_000;
    const taken = await handOff(db, USER, true, { deviceId: A, now: t0 });
    expect(taken.cloud_seat_held).toBe(true);
    await expect(claimWriter(db, USER, A, "", { now: t0 + CLOUD_LEASE_TTL_MS })).rejects.toBeInstanceOf(NotLiveWriter);
    await expect(assertCanPush(db, scope, A, t0 + CLOUD_LEASE_TTL_MS)).rejects.toBeInstanceOf(NotLiveWriter);
    const stale = await getWriterStatus(db, USER, true, t0 + CLOUD_LEASE_TTL_MS);
    expect(stale.cloud_device_id).toBe(A);
    expect(stale.cloud_seat_held).toBe(false);
    expect(stale.lease_state).toBe("cloud_live");

    const moved = await handOff(db, USER, true, { deviceId: B, now: t0 + CLOUD_LEASE_TTL_MS + 5 });
    expect(moved.cloud_device_id).toBe(B);
    expect(moved.cloud_seat_held).toBe(true);
    await expect(assertCanPush(db, scope, A, t0 + CLOUD_LEASE_TTL_MS + 6)).rejects.toBeInstanceOf(NotLiveWriter);
    await assertCanPush(db, scope, B, t0 + CLOUD_LEASE_TTL_MS + 6);

    const untouched = await releaseCloudDevice(db, USER, A, t0 + CLOUD_LEASE_TTL_MS + 7);
    expect(untouched.cloud_device_id).toBe(B);
    expect(untouched.lease_state).toBe("cloud_live");
    const vacant = await releaseCloudDevice(db, USER, B, t0 + CLOUD_LEASE_TTL_MS + 8);
    expect(vacant.cloud_device_id ?? null).toBeNull();
    expect(vacant.lease_state).toBe("cloud_live");
    expect(vacant.cloud_seat_held).toBe(false);
    await expect(assertCanPush(db, scope, B, t0 + CLOUD_LEASE_TTL_MS + 9)).rejects.toBeInstanceOf(NotLiveWriter);
    const again = await handOff(db, USER, true, { deviceId: A, now: t0 + CLOUD_LEASE_TTL_MS + 10 });
    expect(again.cloud_device_id).toBe(A);
    expect(again.cloud_seat_held).toBe(true);
  });

  it("does not release a Boox device_live lease", async () => {
    const db = new FakePostgres();
    await claimWriter(db, USER, DEV, "Boox", { now: 100 });
    const after = await releaseCloudDevice(db, USER, DEV, 110);
    expect(after.lease_state).toBe("device_live");
    await assertCanPush(db, { kind: "user", userId: USER }, DEV, 120);
  });
});

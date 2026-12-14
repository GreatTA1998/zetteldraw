import { describe, expect, it } from "vitest";
import {
  assertCanPush,
  claimWriter,
  getWriterStatus,
  handOff,
  NotLiveWriter,
  prepareSeal,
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
});

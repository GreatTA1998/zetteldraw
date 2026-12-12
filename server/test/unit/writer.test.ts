import { describe, expect, it, vi } from "vitest";
import type pg from "pg";
import {
  ackLostDevice,
  assertCanPush,
  cancelHandOff,
  claimWriter,
  getWriterStatus,
  HANDOFF_MS,
  handBack,
  handOff,
  NotLiveWriter,
} from "../../src/writer.js";

function poolWithState(initial: Record<string, unknown> | null, maxRev = 5) {
  let row = initial ? { ...initial } : null;
  const queries: string[] = [];
  const pool = {
    query: async (sql: string, params: unknown[] = []) => {
      queries.push(sql);
      if (sql.includes("SELECT * FROM live_writers")) {
        return { rows: row ? [{ ...row }] : [] };
      }
      if (sql.includes("SELECT GREATEST")) {
        return { rows: [{ rev: maxRev }] };
      }
      if (sql.startsWith("INSERT INTO live_writers")) {
        row = {
          user_id: params[0],
          device_id: params[1],
          device_label: params[2],
          claimed_at: params[3],
          last_seen_at: params[3],
          handoff_until: null,
          transfer_prepared_at: null,
          lost_device_ack_at: null,
          writer_kind: "device",
          cloud_edit_count: 0,
          lease_state: "device_live",
          prepare_reason: null,
          prepared_rev: null,
          handoff_rev: null,
          return_state: null,
        };
        return { rows: [] };
      }
      if (sql.includes("prepare_reason = 'lost_device'") && row) {
        row.lease_state = "device_prepared";
        row.prepare_reason = "lost_device";
        row.prepared_rev = params[1];
        row.lost_device_ack_at = params[2];
        row.transfer_prepared_at = null;
        return { rows: [] };
      }
      if (sql.includes("lease_state = 'cloud_live'") && sql.includes("writer_kind = 'cloud'") && row) {
        row.lease_state = "cloud_live";
        row.writer_kind = "cloud";
        row.cloud_edit_count = 0;
        row.handoff_until = null;
        row.handoff_rev = null;
        row.return_state = null;
        row.prepare_reason = null;
        row.prepared_rev = null;
        row.last_seen_at = params[1];
        return { rows: [] };
      }
      if (sql.includes("lease_state = 'handoff_open'") && sql.includes("return_state = 'cloud_live'") && row) {
        row.lease_state = "handoff_open";
        row.return_state = "cloud_live";
        row.handoff_rev = params[1];
        row.handoff_until = params[2];
        return { rows: [] };
      }
      if (sql.includes("lease_state = 'cloud_live'") && sql.includes("return_state = NULL") && row) {
        row.lease_state = "cloud_live";
        row.return_state = null;
        row.handoff_rev = null;
        row.handoff_until = null;
        return { rows: [] };
      }
      if (sql.includes("SET device_id = $2")) {
        row = {
          user_id: params[0],
          device_id: params[1],
          device_label: params[2],
          claimed_at: params[3],
          last_seen_at: params[3],
          handoff_until: null,
          transfer_prepared_at: null,
          lost_device_ack_at: null,
          writer_kind: "device",
          cloud_edit_count: 0,
          lease_state: "device_live",
          prepare_reason: null,
          prepared_rev: null,
          handoff_rev: null,
          return_state: null,
        };
        return { rows: [] };
      }
      if (sql.includes("lease_state = 'device_live'") && row) {
        row.lease_state = "device_live";
        row.writer_kind = "device";
        row.handoff_until = null;
        row.handoff_rev = null;
        row.return_state = null;
        row.prepare_reason = null;
        row.prepared_rev = null;
        row.transfer_prepared_at = null;
        row.lost_device_ack_at = null;
        return { rows: [] };
      }
      if (sql.includes("SET last_seen_at") && row) {
        row.last_seen_at = params[1];
        return { rows: [] };
      }
      return { rows: [] };
    },
    connect: async () => ({
      query: async (sql: string, params?: unknown[]) => {
        if (sql === "BEGIN" || sql === "COMMIT" || sql === "ROLLBACK" || sql.includes("advisory")) {
          return { rows: [] };
        }
        return pool.query(sql, params);
      },
      release: () => {},
    }),
  } as unknown as pg.Pool;
  return {
    pool,
    get row() {
      return row;
    },
    queries,
  };
}

const liveRow = (overrides: Record<string, unknown> = {}) => ({
  user_id: "u1",
  device_id: "device-aaaa",
  device_label: "Boox",
  claimed_at: 1,
  last_seen_at: 1,
  handoff_until: null,
  transfer_prepared_at: null,
  lost_device_ack_at: null,
  writer_kind: "device",
  cloud_edit_count: 0,
  lease_state: "device_live",
  prepare_reason: null,
  prepared_rev: null,
  handoff_rev: null,
  return_state: null,
  ...overrides,
});

describe("live writer lease (explicit 5-state machine)", () => {
  it("reports none when no row", async () => {
    const { pool } = poolWithState(null);
    const status = await getWriterStatus(pool, "u1", true);
    expect(status.state).toBe("none");
    expect(status.lease_state).toBe("none");
    expect(status.can_hand_off).toBe(false);
  });

  it("blocks Hand off until Prepare transfer (even when backup ready)", async () => {
    const { pool } = poolWithState(liveRow());
    const status = await getWriterStatus(pool, "u1", true);
    expect(status.can_hand_off).toBe(false);
    await expect(handOff(pool, "u1", true)).rejects.toThrow(/Prepare transfer/i);
  });

  it("blocks Hand off until backup is ready even after Prepare transfer", async () => {
    const { pool } = poolWithState(
      liveRow({ lease_state: "device_prepared", prepare_reason: "prepared", transfer_prepared_at: 100 }),
    );
    await expect(handOff(pool, "u1", false)).rejects.toThrow(/backup not ready/i);
  });

  it("cloud writer refuses every device push and claim until Hand back", async () => {
    const now = 1_700_000_000_000;
    const state = poolWithState(
      liveRow({
        device_id: "device-old1",
        writer_kind: "cloud",
        lease_state: "cloud_live",
        cloud_edit_count: 0,
      }),
    );
    const status = await getWriterStatus(state.pool, "u1", true);
    expect(status.state).toBe("cloud_live");
    expect(status.device_id).toBe("cloud");
    await expect(assertCanPush(state.pool, { kind: "user", userId: "u1" }, "device-old1", now)).rejects.toBeInstanceOf(
      NotLiveWriter,
    );
    await expect(claimWriter(state.pool, "u1", "device-old1", "Old", { now })).rejects.toBeInstanceOf(NotLiveWriter);
    await expect(claimWriter(state.pool, "u1", "device-new2", "New", { now })).rejects.toBeInstanceOf(NotLiveWriter);
  });

  it("device_prepared -> cloud_live -> handoff_open -> pull_required -> claimed with syncedRev", async () => {
    const now = 1_700_000_000_000;
    const state = poolWithState(
      liveRow({
        device_id: "device-old1",
        device_label: "Old Boox",
        lease_state: "device_prepared",
        prepare_reason: "prepared",
        transfer_prepared_at: now,
      }),
      12,
    );

    const opened = await handOff(state.pool, "u1", true, { now: now + 1 });
    expect(opened.state).toBe("cloud_live");
    expect(opened.lease_state).toBe("cloud_live");

    const back = await handBack(state.pool, "u1", true, now + 2);
    expect(back.state).toBe("handoff_open");
    expect(back.device_id).toBe("cloud");
    expect(back.handoff_rev).toBe(12);
    expect(back.handoff_until).toBe(now + 2 + HANDOFF_MS);

    // Pull-before-claim (I-7): stale syncedRev does NOT commit claim.
    const needPull = await claimWriter(state.pool, "u1", "device-new2", "Play Boox", { syncedRev: 3, now: now + 3 });
    expect(needPull.status).toBe("pull_required");
    expect(needPull.claimed).toBe(false);
    expect(needPull.handoff_rev).toBe(12);
    expect(state.row?.lease_state).toBe("handoff_open");

    // Once pulled to >= 12, claim commits atomically.
    const claimed = await claimWriter(state.pool, "u1", "device-new2", "Play Boox", { syncedRev: 12, now: now + 4 });
    expect(claimed.status).toBe("claimed");
    expect(state.row?.device_id).toBe("device-new2");
    expect(state.row?.lease_state).toBe("device_live");
  });

  it("lost-device ack unlocks Hand off without Prepare transfer", async () => {
    const now = 1_700_000_000_000;
    const state = poolWithState(liveRow({ device_id: "device-gone", claimed_at: now, last_seen_at: now }));
    const acked = await ackLostDevice(state.pool, "u1", true, now);
    expect(acked.lost_device_ack).toBe(true);
    expect(acked.lease_state).toBe("device_prepared");
    expect(acked.can_hand_off).toBe(true);
    const opened = await handOff(state.pool, "u1", true, { now: now + 1 });
    expect(opened.state).toBe("cloud_live");
  });

  it("cancel clears Hand off and prepare / lost-device flags", async () => {
    const now = 1_700_000_000_000;
    const state = poolWithState(
      liveRow({
        device_id: "device-old1",
        lease_state: "handoff_open",
        return_state: "device_live",
        handoff_rev: 5,
      }),
    );
    const status = await cancelHandOff(state.pool, "u1", true);
    expect(status.state).toBe("live");
    expect(status.lease_state).toBe("device_live");
    expect(status.device_id).toBe("device-old1");
    expect(status.transfer_prepared).toBe(false);
    expect(status.can_hand_off).toBe(false);
  });

  it("assertCanPush rejects a second device while live", async () => {
    const { pool } = poolWithState(liveRow({ device_id: "device-live", device_label: "Live" }));
    await expect(assertCanPush(pool, { kind: "user", userId: "u1" }, "device-other")).rejects.toBeInstanceOf(
      NotLiveWriter,
    );
  });

  it("assertCanPush allows unowned (legacy device token) sync", async () => {
    const { pool } = poolWithState(null);
    await assertCanPush(pool, { kind: "unowned" }, "anything");
  });

  it("first Google push claims the writer", async () => {
    const state = poolWithState(null);
    const spy = vi.spyOn(state.pool, "connect");
    await assertCanPush(state.pool, { kind: "user", userId: "u1" }, "device-first");
    expect(spy).toHaveBeenCalled();
    expect(state.row?.device_id).toBe("device-first");
  });
});

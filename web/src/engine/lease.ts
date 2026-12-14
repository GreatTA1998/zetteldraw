/** Live-writer lease (shared/sync/src/lease.ts). The cloud lease is bound to one browser's engine. */
export interface WriterStatus {
  state: "live" | "cloud_live" | "handoff_open" | "none";
  lease_state?: "device_live" | "device_prepared" | "cloud_live" | "handoff_open" | "none";
  prepare_reason?: "prepared" | "lost_device" | null;
  writer_kind?: "device" | "cloud" | null;
  /** The browser engine that holds the cloud lease. */
  cloud_device_id?: string | null;
  /** Server clock: a browser id is bound and its heartbeat is inside the cloud TTL. */
  cloud_seat_held?: boolean;
  can_hand_back?: boolean;
  can_cancel_cloud?: boolean;
  cloud_edit_count?: number;
  device_id: string | null;
  device_label: string;
  last_seen_at: number | null;
  handoff_until: number | null;
  handoff_open: boolean;
  transfer_prepared: boolean;
  lost_device_ack: boolean;
  can_hand_off: boolean;
  backup_ready: boolean;
  note: string;
}

const LAST = "zd.writer";

/** Like Boox's lease snapshot: while the server can't be reached, the last answer stands. */
async function writer(path: string, body?: object): Promise<WriterStatus> {
  let res: Response;
  try {
    res = await fetch(path, {
      method: body ? "POST" : "GET",
      body: body && JSON.stringify(body),
      headers: body && { "content-type": "application/json" },
      cache: "no-store",
      signal: AbortSignal.timeout(90_000),
    });
  } catch {
    const last = body ? null : localStorage.getItem(LAST);
    if (last) return JSON.parse(last) as WriterStatus;
    throw new Error("Can't reach zetteldraw. Check your connection.");
  }
  const reply = (await res.json().catch(() => null)) as (WriterStatus & { message?: string; error?: string }) | null;
  if (!res.ok || !reply) throw new Error(reply?.message || reply?.error || `Request failed (${res.status}).`);
  localStorage.setItem(LAST, JSON.stringify(reply));
  return reply;
}

export const writerStatus = () => writer("/web/writer");
export const cancelHandOff = () => writer("/web/writer/cancel", {});
export const confirmLostDevice = () => writer("/web/writer/lost-device", {});
export const handBack = () => writer("/web/writer/hand-back", {});
/** Hand off to this browser, or move a cloud lease bound to another browser here. */
export const bindHere = (deviceId: string) => writer("/web/writer/hand-off", { device_id: deviceId });

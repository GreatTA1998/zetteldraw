/**
 * Faithful transactional in-memory Postgres + R2 harness for @zetteldraw/sync invariant & fuzz tests.
 * Supports advisory-lock FIFO serialization, full transaction rollback on throw, real ZDL blobs,
 * and exact R2 operation counters.
 */

import { PAGE_WIDTH_PX, type PaperStroke, type ZdlPaper } from "@zetteldraw/zdl";
import { encodeCompact } from "../../zdl/test/ink-writer.ts";
import {
  sha256Hex,
  type BlobStore,
  type BoardRow,
  type LinkRow,
  type LiveWriterRow,
  type LogRow,
  type NotebookRow,
  type SqlClient,
  type SqlRunner,
} from "../src/index.js";

export interface LogVersionRow {
  id: string;
  log_id: string;
  user_id: string;
  ink_hash: string;
  ink_bytes: number;
  replaced_by_hash: string | null;
  source: string;
  rev: number;
  created_at: number;
}

export interface StructureOpRow {
  id: string;
  user_id: string;
  kind: string;
  page_id: string;
  payload: unknown;
  created_at: number;
}

interface DbState {
  seq: number;
  live_writers: Map<string, LiveWriterRow>;
  notebooks: Map<string, NotebookRow>;
  boards: Map<string, BoardRow>;
  notebook_logs: Map<string, LogRow>;
  page_links: Map<string, LinkRow>;
  row_owners: Map<string, string>; // `${table}:${row_id}` -> user_id
  notebook_log_versions: LogVersionRow[];
  structure_ops: StructureOpRow[];
  log_pages: Map<string, string[]>;
  page_placements: Map<string, PlacementRow>;
}

export interface PlacementRow {
  user_id: string;
  page_id: string;
  epoch?: number;
  home_log: string;
  home_hash: string;
  log_id: string;
  log_hash: string;
  position: string;
  deleted_at: number | null;
  rev: number;
}

function cloneState(s: DbState): DbState {
  return {
    seq: s.seq,
    live_writers: new Map([...s.live_writers.entries()].map(([k, v]) => [k, { ...v }])),
    notebooks: new Map([...s.notebooks.entries()].map(([k, v]) => [k, { ...v }])),
    boards: new Map([...s.boards.entries()].map(([k, v]) => [k, { ...v }])),
    notebook_logs: new Map([...s.notebook_logs.entries()].map(([k, v]) => [k, { ...v }])),
    page_links: new Map([...s.page_links.entries()].map(([k, v]) => [k, { ...v }])),
    row_owners: new Map(s.row_owners),
    notebook_log_versions: s.notebook_log_versions.map((r) => ({ ...r })),
    structure_ops: s.structure_ops.map((r) => ({ ...r })),
    log_pages: new Map([...s.log_pages.entries()].map(([k, v]) => [k, v.slice()])),
    page_placements: new Map([...s.page_placements.entries()].map(([k, v]) => [k, { ...v }])),
  };
}

export class MemoryR2Store implements BlobStore {
  readonly blobs = new Map<string, Uint8Array>();
  counts = { has: 0, get: 0, put: 0, size: 0, list: 0 };

  resetCounts() {
    this.counts = { has: 0, get: 0, put: 0, size: 0, list: 0 };
  }

  async has(hash: string): Promise<boolean> {
    this.counts.has++;
    return this.blobs.has(hash);
  }

  async size(hash: string): Promise<number | null> {
    this.counts.size++;
    const b = this.blobs.get(hash);
    return b ? b.byteLength : null;
  }

  async get(hash: string): Promise<Uint8Array> {
    this.counts.get++;
    const b = this.blobs.get(hash);
    if (!b) throw new Error(`missing ink/${hash}`);
    return b.slice();
  }

  async put(hash: string, bytes: Uint8Array): Promise<"created" | "exists"> {
    this.counts.put++;
    if (this.blobs.has(hash)) return "exists";
    this.blobs.set(hash, bytes.slice());
    return "created";
  }

  async listHashes(): Promise<Set<string>> {
    this.counts.list++;
    return new Set(this.blobs.keys());
  }
}

/** Build a valid compact ZDL v2 binary blob for the given page UUIDs and deterministic stroke seed. */
export async function makeZdlBlob(pageIds: string[], strokeSeed: number, extraStrokes = 1): Promise<{
  bytes: Uint8Array;
  hash: string;
}> {
  const sliceHeight = 1420;
  const slices = pageIds.map((id) => ({ id, height: sliceHeight }));
  const strokes: PaperStroke[] = [];
  for (let idx = 0; idx < pageIds.length; idx++) {
    const yBase = idx * sliceHeight + 40;
    for (let s = 0; s < extraStrokes; s++) {
      const x0 = 20 + ((strokeSeed + idx * 7 + s * 13) % 100);
      const y0 = yBase + s * 12;
      const x1 = x0 + 60;
      const y1 = y0 + 8;
      strokes.push({
        id: `s-${strokeSeed}-${idx}-${s}`,
        points: [
          { x: x0, y: y0, pressure: 0.5, size: 1, tiltX: 0, tiltY: 0, t: 1000 + s * 10 },
          { x: x1, y: y1, pressure: 0.7, size: 1, tiltX: 0, tiltY: 0, t: 1005 + s * 10 },
        ],
        widths: [5.91, 5.91],
        color: 0xff000000,
        bounds: { left: x0 - 4, top: y0 - 4, right: x1 + 4, bottom: y1 + 4 },
        maxWidth: 5.91,
      });
    }
  }
  const paper: ZdlPaper = { pageWidth: PAGE_WIDTH_PX, sliceHeight, slices, strokes };
  const bytes = encodeCompact(paper);
  const hash = await sha256Hex(bytes);
  return { bytes, hash };
}

export class FakePostgres implements SqlRunner {
  state: DbState = {
    seq: 0,
    live_writers: new Map(),
    notebooks: new Map(),
    boards: new Map(),
    notebook_logs: new Map(),
    page_links: new Map(),
    row_owners: new Map(),
    notebook_log_versions: [],
    structure_ops: [],
    log_pages: new Map(),
    page_placements: new Map(),
  };

  private readonly lockQueues = new Map<string, Promise<void>>();
  private readonly heldKeys = new Set<string>();
  lockAcquisitions = 0;

  private acquireLock(key: string): Promise<() => void> {
    const prev = this.lockQueues.get(key) ?? Promise.resolve();
    let release!: () => void;
    const next = new Promise<void>((resolve) => {
      release = resolve;
    });
    this.lockQueues.set(key, prev.then(() => next));
    return prev.then(() => {
      this.lockAcquisitions++;
      return release;
    });
  }

  private isOwned(st: DbState, table: string, id: string, userId: string | null): boolean {
    const owner = st.row_owners.get(`${table}:${id}`) ?? null;
    return userId === null ? owner === null : owner === userId;
  }

  private exec(
    st: DbState,
    rawSql: string,
    params: readonly unknown[] = [],
    heldLocks?: Array<() => void>,
  ): Promise<{ rows: unknown[] }> | { rows: unknown[] } {
    const sql = rawSql.replace(/\s+/g, " ").trim();

    if (sql.startsWith("SET LOCAL ")) return { rows: [] };

    if (sql.startsWith("SELECT pg_try_advisory_xact_lock")) {
      const key = params.length > 0 ? `user:${String(params[0])}` : "unowned";
      if (this.heldKeys.has(key)) return { rows: [{ locked: false }] };
      this.heldKeys.add(key);
      heldLocks?.push(() => this.heldKeys.delete(key));
      this.lockAcquisitions++;
      return { rows: [{ locked: true }] };
    }

    if (sql.startsWith("SELECT pg_advisory_xact_lock")) {
      const key = params.length > 0 ? `user:${String(params[0])}` : "unowned";
      return this.acquireLock(key).then((rel) => {
        heldLocks?.push(rel);
        return { rows: [] };
      });
    }

    if (sql === "SELECT * FROM live_writers WHERE user_id = $1") {
      const row = st.live_writers.get(String(params[0]));
      return { rows: row ? [{ ...row }] : [] };
    }
    if (sql === "SELECT claimed_at FROM live_writers WHERE user_id = $1") {
      const row = st.live_writers.get(String(params[0]));
      return { rows: row ? [{ claimed_at: row.claimed_at }] : [] };
    }
    if (sql.startsWith("SELECT count(*)::int AS n FROM page_placements")) {
      const uid = String(params[0]);
      const epoch = Number(params[1]);
      const n = [...st.page_placements.values()].filter((row) => row.user_id === uid && Number(row.epoch) === epoch).length;
      return { rows: [{ n }] };
    }

    if (sql.startsWith("INSERT INTO live_writers")) {
      const [user_id, device_id, device_label, now] = params as [string, string, string, number];
      st.live_writers.set(user_id, {
        user_id,
        device_id,
        device_label,
        claimed_at: now,
        last_seen_at: now,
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
        cloud_undo_log: null,
        cloud_undo_prev: null,
        cloud_undo_after: null,
        cloud_undo_page: null,
        cloud_undo_dest_log: null,
        cloud_undo_dest_prev: null,
        cloud_undo_dest_after: null,
        cloud_undo_nb_parent: null,
        cloud_undo_nb_position: null,
        cloud_undo_nb_after_parent: null,
        cloud_undo_nb_after_position: null,
      });
      return { rows: [] };
    }

    if (sql.startsWith("UPDATE live_writers SET ")) {
      const userId = String(params[0]);
      const row = st.live_writers.get(userId);
      if (!row) return { rows: [] };

      if (sql.includes("SET device_id = $2")) {
        const [, device_id, device_label, epochAt, seen, consumed] = params as [
          string,
          string,
          string,
          number,
          number,
          number | null,
        ];
        st.live_writers.set(userId, {
          ...row,
          device_id,
          device_label,
          claimed_at: Math.max(Number(epochAt), Number(row.claimed_at) + 1),
          last_seen_at: Number(seen ?? epochAt),
          converged_rev: consumed == null ? null : Number(consumed),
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
          cloud_undo_log: null,
          cloud_undo_prev: null,
          cloud_undo_after: null,
          cloud_undo_page: null,
          cloud_undo_dest_log: null,
          cloud_undo_dest_prev: null,
          cloud_undo_dest_after: null,
          cloud_undo_nb_parent: null,
          cloud_undo_nb_position: null,
          cloud_undo_nb_after_parent: null,
          cloud_undo_nb_after_position: null,
        });
      } else if (sql.includes("prepare_reason = 'prepared'")) {
        const [, rev, now, label] = params as [string, number, number, string];
        row.lease_state = "device_prepared";
        row.prepare_reason = "prepared";
        row.prepared_rev = rev;
        row.transfer_prepared_at = now;
        row.lost_device_ack_at = null;
        row.last_seen_at = now;
        if (label) row.device_label = label;
      } else if (sql.includes("prepare_reason = 'lost_device'")) {
        const [, rev, now] = params as [string, number, number];
        row.lease_state = "device_prepared";
        row.prepare_reason = "lost_device";
        row.prepared_rev = rev;
        row.lost_device_ack_at = now;
        row.transfer_prepared_at = null;
      } else if (sql.includes("return_state = 'device_live'")) {
        const [, rev, until, now] = params as [string, number, number, number];
        row.lease_state = "handoff_open";
        row.return_state = "device_live";
        row.handoff_rev = rev;
        row.handoff_until = until;
        row.prepare_reason = null;
        row.prepared_rev = null;
        row.last_seen_at = now;
      } else if (sql.includes("return_state = 'cloud_live'")) {
        const [, rev, until] = params as [string, number, number];
        row.lease_state = "handoff_open";
        row.return_state = "cloud_live";
        row.handoff_rev = rev;
        row.handoff_until = until;
      } else if (sql.includes("lease_state = 'cloud_live'") && sql.includes("writer_kind = 'cloud'")) {
        row.lease_state = "cloud_live";
        row.writer_kind = "cloud";
        row.cloud_edit_count = 0;
        row.handoff_until = null;
        row.handoff_rev = null;
        row.return_state = null;
        row.prepare_reason = null;
        row.prepared_rev = null;
        row.cloud_undo_log = null;
        row.cloud_undo_prev = null;
        row.cloud_undo_after = null;
        row.cloud_undo_page = null;
        row.cloud_undo_dest_log = null;
        row.cloud_undo_dest_prev = null;
        row.cloud_undo_dest_after = null;
        row.cloud_undo_nb_parent = null;
        row.cloud_undo_nb_position = null;
        row.cloud_undo_nb_after_parent = null;
        row.cloud_undo_nb_after_position = null;
        row.last_seen_at = Number(params[1]);
        if (sql.includes("cloud_session = nextval")) {
          st.seq += 1;
          row.cloud_session = st.seq;
        }
      } else if (sql.includes("cloud_session = nextval('sync_rev')")) {
        if (row.cloud_session == null) {
          st.seq += 1;
          row.cloud_session = st.seq;
        }
      } else if (sql.includes("lease_state = 'cloud_live'") && sql.includes("return_state = NULL")) {
        row.lease_state = "cloud_live";
        row.return_state = null;
        row.handoff_rev = null;
        row.handoff_until = null;
      } else if (sql.includes("lease_state = 'device_live'")) {
        if (!sql.includes("AND lease_state = 'device_prepared'") || row.lease_state === "device_prepared") {
          row.lease_state = "device_live";
          row.writer_kind = "device";
          row.handoff_until = null;
          row.handoff_rev = null;
          row.return_state = null;
          row.prepare_reason = null;
          row.prepared_rev = null;
          row.transfer_prepared_at = null;
          row.lost_device_ack_at = null;
        }
      } else if (sql.includes("cloud_undo_dest_log = $6")) {
        row.cloud_undo_log = String(params[1]);
        row.cloud_undo_prev = String(params[2]);
        row.cloud_undo_after = String(params[3]);
        row.cloud_undo_page = String(params[4]);
        row.cloud_undo_dest_log = String(params[5]);
        row.cloud_undo_dest_prev = String(params[6]);
        row.cloud_undo_dest_after = String(params[7]);
        row.cloud_undo_nb_parent = null;
        row.cloud_undo_nb_position = null;
        row.cloud_undo_nb_after_parent = null;
        row.cloud_undo_nb_after_position = null;
        row.cloud_edit_count = Number(row.cloud_edit_count ?? 0) + 1;
      } else if (sql.includes("cloud_undo_nb_parent = $3")) {
        row.cloud_undo_page = String(params[1]);
        row.cloud_undo_nb_parent = params[2] == null ? null : String(params[2]);
        row.cloud_undo_nb_position = String(params[3]);
        row.cloud_undo_nb_after_parent = params[4] == null ? null : String(params[4]);
        row.cloud_undo_nb_after_position = String(params[5]);
        row.cloud_undo_log = null;
        row.cloud_undo_prev = null;
        row.cloud_undo_after = null;
        row.cloud_undo_dest_log = null;
        row.cloud_undo_dest_prev = null;
        row.cloud_undo_dest_after = null;
        row.cloud_edit_count = Number(row.cloud_edit_count ?? 0) + 1;
      } else if (sql.includes("cloud_undo_log = $2")) {
        row.cloud_undo_log = String(params[1]);
        row.cloud_undo_prev = String(params[2]);
        row.cloud_undo_after = String(params[3]);
        row.cloud_undo_page = String(params[4]);
        row.cloud_undo_dest_log = null;
        row.cloud_undo_dest_prev = null;
        row.cloud_undo_dest_after = null;
        row.cloud_undo_nb_parent = null;
        row.cloud_undo_nb_position = null;
        row.cloud_undo_nb_after_parent = null;
        row.cloud_undo_nb_after_position = null;
        row.cloud_edit_count = Number(row.cloud_edit_count ?? 0) + 1;
      } else if (sql.includes("cloud_edit_count = cloud_edit_count + 1") && !sql.includes("cloud_undo")) {
        row.cloud_edit_count = Number(row.cloud_edit_count ?? 0) + 1;
      } else if (sql.includes("cloud_undo_page = $2")) {
        row.cloud_undo_page = String(params[1]);
        if (sql.includes("cloud_edit_count = cloud_edit_count + 1")) {
          row.cloud_edit_count = Number(row.cloud_edit_count ?? 0) + 1;
        }
      } else if (sql.includes("cloud_undo_page = NULL") && !sql.includes("cloud_undo_log = NULL")) {
        row.cloud_undo_page = null;
        if (sql.includes("cloud_edit_count = cloud_edit_count + 1")) {
          row.cloud_edit_count = Number(row.cloud_edit_count ?? 0) + 1;
        }
      } else if (sql.includes("cloud_undo_log = NULL")) {
        row.cloud_undo_log = null;
        row.cloud_undo_prev = null;
        row.cloud_undo_after = null;
        row.cloud_undo_page = null;
        row.cloud_undo_dest_log = null;
        row.cloud_undo_dest_prev = null;
        row.cloud_undo_dest_after = null;
        row.cloud_undo_nb_parent = null;
        row.cloud_undo_nb_position = null;
        row.cloud_undo_nb_after_parent = null;
        row.cloud_undo_nb_after_position = null;
        if (sql.includes("cloud_edit_count = cloud_edit_count + 1")) {
          row.cloud_edit_count = Number(row.cloud_edit_count ?? 0) + 1;
        }
      } else if (sql.includes("SET last_seen_at = $2")) {
        row.last_seen_at = Number(params[1]);
        if (params[2]) row.device_label = String(params[2]);
      }
      return { rows: [] };
    }

    if (sql.startsWith("SELECT GREATEST(")) {
      const uid = params.length > 0 ? String(params[0]) : null;
      let max = 0;
      for (const n of st.notebooks.values()) if (this.isOwned(st, "notebooks", n.id, uid)) max = Math.max(max, n.rev);
      for (const l of st.notebook_logs.values()) if (this.isOwned(st, "notebook_logs", l.id, uid)) max = Math.max(max, l.rev);
      for (const k of st.page_links.values()) if (this.isOwned(st, "page_links", k.id, uid)) max = Math.max(max, k.rev);
      return { rows: [{ rev: max }] };
    }

    if (sql === "SELECT user_id FROM row_owners WHERE table_name = $1 AND row_id = $2") {
      const owner = st.row_owners.get(`${params[0]}:${params[1]}`);
      return { rows: owner ? [{ user_id: owner }] : [] };
    }

    if (sql.startsWith("INSERT INTO row_owners")) {
      const key = `${params[0]}:${params[1]}`;
      if (!st.row_owners.has(key)) st.row_owners.set(key, String(params[2]));
      return { rows: [] };
    }
    if (sql.startsWith("UPDATE row_owners SET user_id = $1")) {
      st.row_owners.set(`${params[1]}:${params[2]}`, String(params[0]));
      return { rows: [] };
    }

    if (sql.startsWith("INSERT INTO notebook_log_versions")) {
      st.notebook_log_versions.push({
        id: String(params[0]),
        log_id: String(params[1]),
        user_id: String(params[2]),
        ink_hash: String(params[3]),
        ink_bytes: Number(params[4]),
        replaced_by_hash: params[5] == null ? null : String(params[5]),
        source: String(params[6]),
        rev: Number(params[7]),
        created_at: Number(params[8]),
      });
      return { rows: [] };
    }

    if (sql.startsWith("INSERT INTO structure_ops")) {
      st.structure_ops.push({
        id: String(params[0]),
        user_id: String(params[1]),
        kind: String(params[2]),
        page_id: String(params[3]),
        payload: JSON.parse(String(params[4])),
        created_at: Number(params[5]),
      });
      return { rows: [] };
    }

    const selectForUpdate = /^SELECT \* FROM (notebooks|notebook_logs|page_links) WHERE id = \$1 FOR UPDATE$/.exec(sql);
    if (selectForUpdate) {
      const map = st[selectForUpdate[1] as "notebooks" | "notebook_logs" | "page_links"] as Map<string, unknown>;
      const row = map.get(String(params[0]));
      return { rows: row ? [{ ...(row as object) }] : [] };
    }

    const upsertMatch = /^INSERT INTO (notebooks|notebook_logs|page_links) \(([^)]+)\) VALUES/.exec(sql);
    if (upsertMatch) {
      const table = upsertMatch[1] as "notebooks" | "notebook_logs" | "page_links";
      const cols = upsertMatch[2].split(",").map((c) => c.trim()).filter((c) => c !== "rev");
      const rev = ++st.seq;
      const obj: Record<string, unknown> = { rev };
      cols.forEach((c, i) => {
        obj[c] = params[i];
      });
      (st[table] as Map<string, unknown>).set(String(obj.id), obj);
      return { rows: [{ rev }] };
    }

    const restampMatch = /^UPDATE (notebooks|notebook_logs|page_links) SET rev = nextval\('sync_rev'\) WHERE id = \$1 RETURNING rev$/.exec(sql);
    if (restampMatch) {
      const table = restampMatch[1] as "notebooks" | "notebook_logs" | "page_links";
      const row = (st[table] as Map<string, { rev: number }>).get(String(params[0]));
      const rev = ++st.seq;
      if (row) row.rev = rev;
      return { rows: [{ rev }] };
    }

    if (sql.startsWith("UPDATE notebook_logs SET ink_hash = $2")) {
      const row = st.notebook_logs.get(String(params[0]));
      if (row) {
        row.ink_hash = String(params[1]);
        row.ink_bytes = Number(params[2]);
        row.updated_at = Number(params[3]);
        row.rev = ++st.seq;
      }
      return { rows: [] };
    }

    if (sql === "SELECT ink_hash, ink_bytes, rev FROM notebook_logs WHERE id = $1") {
      const row = st.notebook_logs.get(String(params[0]));
      return { rows: row ? [{ ink_hash: row.ink_hash, ink_bytes: row.ink_bytes, rev: row.rev }] : [] };
    }

    if (sql === "SELECT parent_id, position FROM notebooks WHERE id = $1") {
      const row = st.notebooks.get(String(params[0]));
      return { rows: row ? [{ parent_id: row.parent_id ?? null, position: row.position }] : [] };
    }

    if (sql.startsWith("UPDATE notebooks SET parent_id = NULL, updated_at = $2")) {
      const row = st.notebooks.get(String(params[0]));
      if (row) {
        row.parent_id = null;
        row.updated_at = Number(params[1]);
        row.rev = ++st.seq;
      }
      return { rows: [] };
    }

    if (sql.startsWith("UPDATE notebooks SET parent_id = $2, position = $3")) {
      const row = st.notebooks.get(String(params[0]));
      if (row) {
        row.parent_id = params[1] == null ? null : String(params[1]);
        row.position = String(params[2]);
        row.updated_at = Number(params[3]);
        row.rev = ++st.seq;
      }
      return { rows: [] };
    }

    if (sql.startsWith("SELECT n.id, n.parent_id, n.position FROM notebooks n")) {
      const uid = String(params[0]);
      const rows = [...st.notebooks.values()]
        .filter((n) => n.deleted_at === null && this.isOwned(st, "notebooks", n.id, uid))
        .sort((a, b) => (a.position < b.position ? -1 : a.position > b.position ? 1 : a.id.localeCompare(b.id)))
        .map((n) => ({ id: n.id, parent_id: n.parent_id ?? null, position: n.position }));
      return { rows };
    }

    if (sql.startsWith("SELECT count(*)::int AS n FROM notebooks n")) {
      const uid = params.length > 0 ? String(params[0]) : null;
      let n = 0;
      for (const nb of st.notebooks.values()) {
        if (nb.deleted_at === null && this.isOwned(st, "notebooks", nb.id, uid)) n++;
      }
      return { rows: [{ n }] };
    }

    if (sql.startsWith("SELECT b.id, b.ink_hash FROM boards b")) {
      const uid = params.length > 0 ? String(params[0]) : null;
      const covered = new Set<string | null>();
      for (const l of st.notebook_logs.values()) {
        if (l.deleted_at === null && l.conflict_of === null && l.ink_hash !== null && this.isOwned(st, "notebook_logs", l.id, uid)) {
          covered.add(l.notebook_id);
        }
      }
      const rows = [...st.boards.values()]
        .filter(
          (b) =>
            b.deleted_at === null &&
            b.conflict_of === null &&
            b.ink_hash !== null &&
            this.isOwned(st, "boards", b.id, uid) &&
            !covered.has(b.notebook_id),
        )
        .map((b) => ({ id: b.id, ink_hash: b.ink_hash! }));
      return { rows };
    }

    if (sql.includes("FROM notebook_logs l WHERE l.id = ANY")) {
      const ids = new Set((params[0] as string[]).map(String));
      return {
        rows: [...st.notebook_logs.values()]
          .filter((l) => ids.has(l.id))
          .map((l) => ({ ...l, ink_bytes: Number(l.ink_bytes ?? 0), slice_height: Number(l.slice_height ?? 0) })),
      };
    }

    if (sql.startsWith("SELECT l.id, l.ink_hash FROM notebook_logs l") ||
        sql.startsWith("SELECT l.id, l.notebook_id, l.ink_hash, l.ink_bytes, l.rev FROM notebook_logs l") ||
        sql.startsWith("SELECT l.id, l.ink_hash, l.ink_bytes, l.notebook_id, l.slice_height") ||
        sql.startsWith("SELECT l.id, l.notebook_id, l.ink_hash, l.ink_bytes, l.slice_height")) {
      const uid = params.length > 0 ? String(params[0]) : null;
      const filterNullNb = sql.includes("l.notebook_id IS NULL") && !sql.includes("EXISTS");
      const filterNbId = sql.includes("l.notebook_id = $2") ? String(params[1]) : undefined;
      const bySheet = sql.includes("879af025-de31-3e36-8c0b-fc7ac9269da8") || sql.includes("l.id = $");
      const rows = [...st.notebook_logs.values()]
        .filter(
          (l) =>
            l.deleted_at === null &&
            l.conflict_of === null &&
            l.ink_hash !== null &&
            this.isOwned(st, "notebook_logs", l.id, uid) &&
            (!filterNullNb || l.notebook_id === null) &&
            (filterNbId === undefined || l.notebook_id === filterNbId) &&
            (!bySheet || (l.notebook_id == null ? l.id === "879af025-de31-3e36-8c0b-fc7ac9269da8" : l.id === l.notebook_id)),
        )
        .sort((a, b) => (b.updated_at - a.updated_at) || (b.rev - a.rev) || a.id.localeCompare(b.id))
        .map((l) => ({ ...l }));
      return { rows };
    }

    if (sql.startsWith("SELECT kind, id, rev, ink_bytes FROM (")) {
      const since = Number(params[0]);
      const uid = params.length === 3 ? String(params[1]) : null;
      const limit = Number(params[params.length - 1]);
      const all: Array<{ kind: "notebook" | "log" | "link"; id: string; rev: number; ink_bytes: number }> = [];
      for (const n of st.notebooks.values()) {
        if (n.rev > since && this.isOwned(st, "notebooks", n.id, uid)) {
          all.push({ kind: "notebook", id: n.id, rev: n.rev, ink_bytes: 0 });
        }
      }
      for (const l of st.notebook_logs.values()) {
        if (l.rev > since && l.conflict_of === null && this.isOwned(st, "notebook_logs", l.id, uid)) {
          all.push({ kind: "log", id: l.id, rev: l.rev, ink_bytes: l.ink_bytes });
        }
      }
      for (const k of st.page_links.values()) {
        if (k.rev > since && this.isOwned(st, "page_links", k.id, uid)) {
          all.push({ kind: "link", id: k.id, rev: k.rev, ink_bytes: 0 });
        }
      }
      all.sort((a, b) => a.rev - b.rev);
      return { rows: all.slice(0, limit) };
    }

    const pullRows = /^SELECT \* FROM (notebooks|notebook_logs|page_links) WHERE id = ANY\(\$1::uuid\[\]\) AND rev <= \$2 ORDER BY rev$/.exec(sql);
    if (pullRows) {
      const table = pullRows[1] as "notebooks" | "notebook_logs" | "page_links";
      const ids = new Set(params[0] as string[]);
      const maxRev = Number(params[1]);
      const map = st[table] as Map<string, { id: string; rev: number }>;
      const rows = [...map.values()]
        .filter((r) => ids.has(r.id) && r.rev <= maxRev)
        .sort((a, b) => a.rev - b.rev)
        .map((r) => ({ ...r }));
      return { rows };
    }

    if (sql.startsWith("SELECT ink_hash, page_ids FROM log_pages WHERE ink_hash = ANY")) {
      const hashes = (params[0] as string[]).map(String);
      return { rows: hashes.filter((hash) => st.log_pages.has(hash)).map((hash) => ({ ink_hash: hash, page_ids: st.log_pages.get(hash)!.slice() })) };
    }
    if (sql.startsWith("SELECT page_ids FROM log_pages WHERE ink_hash = $1")) {
      const ids = st.log_pages.get(String(params[0]));
      return { rows: ids ? [{ page_ids: ids.slice() }] : [] };
    }

    if (sql.startsWith("INSERT INTO log_pages")) {
      const hash = String(params[0]);
      if (!st.log_pages.has(hash)) st.log_pages.set(hash, (params[1] as string[]).map(String));
      return { rows: [] };
    }

    if (sql.startsWith("SELECT page_id, home_log, home_hash, log_id, log_hash, position, deleted_at, rev FROM page_placements")) {
      const uid = String(params[0]);
      const epoch = params.length > 1 ? Number(params[1]) : null;
      return {
        rows: [...st.page_placements.values()]
          .filter((row) => row.user_id === uid && (epoch == null || Number(row.epoch) === epoch))
          .map((row) => ({ ...row })),
      };
    }

    if (sql.startsWith("INSERT INTO page_placements")) {
      const key = `${params[0]}:${params[1]}`;
      st.seq += 1;
      st.page_placements.set(key, {
        user_id: String(params[0]),
        page_id: String(params[1]),
        epoch: Number(params[2]),
        home_log: String(params[3]),
        home_hash: String(params[4]),
        log_id: String(params[5]),
        log_hash: String(params[6]),
        position: String(params[7]),
        deleted_at: params[8] == null ? null : Number(params[8]),
        rev: st.seq,
      });
      return { rows: [] };
    }

    if (sql.startsWith("UPDATE page_placements SET deleted_at = NULL")) {
      const key = `${params[0]}:${params[1]}`;
      const row = st.page_placements.get(key);
      if (row) {
        st.seq += 1;
        row.deleted_at = null;
        row.rev = st.seq;
      }
      return { rows: [] };
    }

    if (sql.startsWith("DELETE FROM page_placements WHERE user_id = $1")) {
      const uid = String(params[0]);
      for (const [key, row] of st.page_placements) {
        if (row.user_id === uid) st.page_placements.delete(key);
      }
      return { rows: [] };
    }

    if (sql.startsWith("SELECT n.id FROM notebooks n WHERE n.id =")) {
      const id = String(params[params.length - 1]);
      const row = st.notebooks.get(id);
      const uid = params.length > 1 ? String(params[0]) : null;
      return { rows: row && row.deleted_at === null && this.isOwned(st, "notebooks", id, uid) ? [{ id }] : [] };
    }

    if (sql.startsWith("SELECT n.* FROM notebooks n")) {
      const uid = params.length > 0 ? String(params[0]) : null;
      const rows = [...st.notebooks.values()]
        .filter((n) => n.deleted_at === null && this.isOwned(st, "notebooks", n.id, uid))
        .sort((a, b) => (a.position < b.position ? -1 : a.position > b.position ? 1 : a.id.localeCompare(b.id)))
        .map((n) => ({ ...n }));
      return { rows };
    }

    if (sql.startsWith("SELECT n.id, n.title FROM notebooks n")) {
      const ids = new Set((params[params.length - 1] as string[]) ?? []);
      const uid = params.length > 1 ? String(params[0]) : null;
      const rows = [...st.notebooks.values()]
        .filter((n) => ids.has(n.id) && n.deleted_at === null && this.isOwned(st, "notebooks", n.id, uid))
        .map((n) => ({ id: n.id, title: n.title }));
      return { rows };
    }

    if (sql.startsWith("SELECT k.id, k.source_id, k.target_id FROM page_links k")) {
      return { rows: [] };
    }

    if (sql.startsWith("SELECT DISTINCT ON (l.notebook_id) l.*") || sql.startsWith("SELECT l.* FROM notebook_logs l")) {
      const uid = params.length > 0 ? String(params[0]) : null;
      const filterNullNb = sql.includes("l.notebook_id IS NULL") && !sql.includes("EXISTS");
      const filterNbId = sql.includes("l.notebook_id = $2") ? String(params[1]) : undefined;
      const bySheet = sql.includes("879af025-de31-3e36-8c0b-fc7ac9269da8") || sql.includes("l.id = $");
      const rows = [...st.notebook_logs.values()]
        .filter(
          (l) =>
            l.deleted_at === null &&
            l.conflict_of === null &&
            this.isOwned(st, "notebook_logs", l.id, uid) &&
            (!filterNullNb || l.notebook_id === null) &&
            (filterNbId === undefined || l.notebook_id === filterNbId) &&
            (!bySheet || (l.notebook_id == null ? l.id === "879af025-de31-3e36-8c0b-fc7ac9269da8" : l.id === l.notebook_id)),
        )
        .sort((a, b) => (b.updated_at - a.updated_at) || (b.rev - a.rev) || a.id.localeCompare(b.id))
        .map((l) => ({ ...l }));
      if (sql.startsWith("SELECT l.* FROM notebook_logs l")) return { rows: rows.slice(0, sql.includes("LIMIT 1") ? 1 : rows.length) };
      const seen = new Set<string>();
      const distinct = [];
      for (const row of rows.sort((a, b) => String(a.notebook_id).localeCompare(String(b.notebook_id)) || b.updated_at - a.updated_at || b.rev - a.rev)) {
        const key = row.notebook_id ?? "";
        if (seen.has(key)) continue;
        seen.add(key);
        distinct.push(row);
      }
      return { rows: distinct };
    }

    throw new Error(`FakePostgres: unhandled SQL: ${sql}`);
  }

  async query<T = Record<string, unknown>>(sql: string, params: readonly unknown[] = []): Promise<{ rows: T[] }> {
    const res = await this.exec(this.state, sql, params);
    return res as { rows: T[] };
  }

  async transaction<T>(fn: (tx: SqlClient) => Promise<T>): Promise<T> {
    const heldLocks: Array<() => void> = [];
    let working: DbState | null = null;
    const ensureWorking = () => {
      if (!working) working = cloneState(this.state);
      return working;
    };
    const tx: SqlClient = {
      query: async <R = Record<string, unknown>>(sql: string, params: readonly unknown[] = []) => {
        // Acquire advisory lock BEFORE cloning state so waiting transactions observe committed state!
        if (sql.trim().startsWith("SET LOCAL ")) return { rows: [] as R[] };
        if (sql.trim().startsWith("SELECT pg_try_advisory_xact_lock")) {
          const res = await this.exec(this.state, sql, params, heldLocks);
          return res as { rows: R[] };
        }
        if (sql.trim().startsWith("SELECT pg_advisory_xact_lock")) {
          await this.exec(this.state, sql, params, heldLocks);
          return { rows: [] as R[] };
        }
        const res = await this.exec(ensureWorking(), sql, params, heldLocks);
        return res as { rows: R[] };
      },
    };
    try {
      const out = await fn(tx);
      if (working) this.state = working;
      return out;
    } finally {
      for (const rel of heldLocks) rel();
    }
  }
}

/**
 * Shared cloud-live structure mutations (delete, undo, reorder, cross-notebook move, notebook place).
 * Each op is one read and one commit statement. Blob work runs between them, outside any lock. The
 * commit takes the per-user lock (I-1) and writes only if the lease row is unchanged since the read;
 * otherwise the op reads again. Replaced log hashes go to notebook_log_versions (I-5), and undo uses
 * storage.size() to avoid buffering large blobs in Worker isolate RAM.
 */

import { movePageLogs, pageDeleteTear, readSliceIndex, reorderPageLog } from "../../zdl/dist/zdl.js";
import { cloudWriterPatch, type LiveWriterRow } from "./lease.js";
import { positionBetween } from "./order.js";
import { isAbove, shownParent } from "./tree.js";
import {
  BadRequest,
  Busy,
  NotFound,
  NotLiveWriter,
  ownedByUserSql,
  sha256Hex,
  UUID,
  type BlobStore,
  type SqlRunner,
  type SyncScope,
} from "./types.js";

/** One Ready log. The free sync instance OOMs if a write downloads the whole library. */
export const STRUCTURE_LOG_BUDGET = 48 * 1024 * 1024;

interface LogHead {
  id: string;
  notebook_id: string | null;
  ink_hash: string;
  ink_bytes: number;
}

interface ReadyLog extends LogHead {
  ids: string[];
  log: Uint8Array;
}

interface PlacedNotebook {
  id: string;
  parent_id: string | null;
  position: string;
}

interface Snapshot extends LiveWriterRow {
  version: string;
  logs: LogHead[];
  notebooks: PlacedNotebook[] | null;
}

interface Commit {
  logs?: Array<{ id: string; read_hash: string; next_hash: string; next_bytes: number; source: string }>;
  notebooks?: PlacedNotebook[];
  writer: Partial<LiveWriterRow>;
  op?: { kind: string; page_id: string; payload: unknown };
}

const UNDO_CLEAR: Partial<LiveWriterRow> = {
  cloud_undo_log: null, cloud_undo_prev: null, cloud_undo_after: null, cloud_undo_page: null,
  cloud_undo_dest_log: null, cloud_undo_dest_prev: null, cloud_undo_dest_after: null,
  cloud_undo_nb_parent: null, cloud_undo_nb_position: null,
  cloud_undo_nb_after_parent: null, cloud_undo_nb_after_position: null,
};

const WRITER_COLUMNS = ["cloud_edit_count", "lease_state", "return_state", "handoff_rev", "handoff_until"]
  .concat(Object.keys(UNDO_CLEAR))
  .join(", ");

/**
 * The lease row and its version, the Ready logs of the named notebooks (null names all) and the undo log, and optionally every notebook.
 * JSON params are cast from text because postgres.js JSON-encodes a jsonb param itself.
 */
const READ_SQL = `SELECT w.xmin::text AS version, w.*,
  (SELECT COALESCE(json_agg(l ORDER BY l.updated_at DESC, l.rev DESC), '[]') FROM (
    SELECT l.id, l.notebook_id, l.ink_hash, l.ink_bytes, l.updated_at, l.rev FROM notebook_logs l
    WHERE l.deleted_at IS NULL AND l.conflict_of IS NULL AND l.ink_hash IS NOT NULL AND ${ownedByUserSql("notebook_logs", "l", 1)}
      AND ($2::text IS NULL OR $2::text::jsonb @> jsonb_build_array(l.notebook_id) OR l.id = w.cloud_undo_log)) l) AS logs,
  CASE WHEN $3 THEN (SELECT COALESCE(json_agg(n ORDER BY n.position, n.id), '[]') FROM (
    SELECT n.id, n.parent_id, n.position FROM notebooks n
    WHERE n.deleted_at IS NULL AND ${ownedByUserSql("notebooks", "n", 1)}) n) END AS notebooks
FROM live_writers w WHERE w.user_id = $1`;

/**
 * Every writer of a user's rows updates their live_writers row under the same lock, so an unchanged
 * xmin means nothing the read saw has changed. FOR UPDATE checks the newest row versions.
 */
const COMMIT_SQL = `WITH plan AS (SELECT $4::text::jsonb AS p),
lock AS MATERIALIZED (SELECT pg_try_advisory_xact_lock(7144, hashtext($1)) AS ok),
writer AS MATERIALIZED (
  SELECT w.user_id FROM live_writers w
  WHERE w.user_id = $1 AND w.xmin::text = $2 AND (SELECT ok FROM lock) FOR UPDATE),
heads AS MATERIALIZED (
  SELECT l.id, l.ink_hash, l.ink_bytes, l.rev, x.next_hash, x.next_bytes, x.source FROM notebook_logs l
  JOIN jsonb_to_recordset((SELECT p->'logs' FROM plan))
    AS x(id uuid, read_hash text, next_hash text, next_bytes bigint, source text) ON x.id = l.id AND x.read_hash = l.ink_hash
  WHERE (SELECT ok FROM lock) FOR UPDATE OF l),
gate AS MATERIALIZED (
  SELECT 1 FROM writer WHERE (SELECT count(*) FROM heads) = (SELECT jsonb_array_length(p->'logs') FROM plan)),
logs AS (
  UPDATE notebook_logs l SET ink_hash = h.next_hash, ink_bytes = h.next_bytes, updated_at = $3, rev = nextval('sync_rev')
  FROM heads h WHERE l.id = h.id AND EXISTS (SELECT 1 FROM gate)),
versions AS (
  INSERT INTO notebook_log_versions (id, log_id, user_id, ink_hash, ink_bytes, replaced_by_hash, source, rev, created_at)
  SELECT gen_random_uuid(), h.id, $1, h.ink_hash, h.ink_bytes, h.next_hash, h.source, h.rev, $3
  FROM heads h WHERE EXISTS (SELECT 1 FROM gate)),
notebooks AS (
  UPDATE notebooks n SET parent_id = x.parent_id, position = x.position, updated_at = $3, rev = nextval('sync_rev')
  FROM jsonb_to_recordset((SELECT p->'notebooks' FROM plan)) AS x(id uuid, parent_id uuid, position text)
  WHERE n.id = x.id AND EXISTS (SELECT 1 FROM gate)),
lease AS (
  UPDATE live_writers w SET (${WRITER_COLUMNS}) =
    (SELECT ${WRITER_COLUMNS} FROM jsonb_populate_record(w, (SELECT p->'writer' FROM plan)))
  WHERE w.user_id = $1 AND EXISTS (SELECT 1 FROM gate)),
audit AS (
  INSERT INTO structure_ops (id, user_id, kind, page_id, payload, created_at)
  SELECT gen_random_uuid(), $1, o.kind, o.page_id, o.payload, $3
  FROM plan, jsonb_to_recordset(p->'ops') AS o(kind text, page_id uuid, payload jsonb)
  WHERE EXISTS (SELECT 1 FROM gate))
SELECT (SELECT ok FROM lock) AS locked, EXISTS (SELECT 1 FROM gate) AS committed`;

/** Read, plan, commit. When the commit finds a newer lease row, plan again from a fresh read. */
async function cloudWrite<T>(
  db: SqlRunner,
  userId: string,
  now: number,
  read: { notebooks: (string | null)[] | null; tree?: boolean },
  plan: (snap: Snapshot) => Promise<{ result: T; commit?: Commit }>,
): Promise<T> {
  const deadline = Date.now() + 12_000;
  for (;;) {
    const notebooks = read.notebooks && JSON.stringify(read.notebooks);
    const snap = (await db.query<Snapshot>(READ_SQL, [userId, notebooks, read.tree ?? false])).rows[0];
    const lease = cloudWriterPatch(snap, now);
    const { result, commit } = await plan(snap);
    if (!commit) return result;
    const { op, ...rest } = commit;
    const body = { logs: [], notebooks: [], ...rest, writer: { ...lease, ...rest.writer }, ops: op ? [op] : [] };
    const done = (
      await db.query<{ locked: boolean; committed: boolean }>(COMMIT_SQL, [userId, snap.version, now, JSON.stringify(body)])
    ).rows[0];
    if (done.committed) return result;
    if (Date.now() >= deadline) throw new Busy();
    if (!done.locked) await new Promise((resolve) => setTimeout(resolve, 200));
  }
}

function parseUuid(raw: string, label: string): string {
  if (!UUID.test(raw)) throw new NotFound(`${label} not found`);
  return raw.toLowerCase();
}

function notebookKey(raw: string | null): string | null {
  if (raw === null || raw === "scratchpad") return null;
  return parseUuid(raw, "notebook");
}

function logHead(snap: Snapshot, notebookId: string | null): LogHead {
  const head = snap.logs.find((l) => l.notebook_id === notebookId);
  if (!head) throw new NotFound("notebook log not found");
  return head;
}

async function openLog(storage: BlobStore, head: LogHead): Promise<ReadyLog> {
  if (head.ink_bytes > STRUCTURE_LOG_BUDGET) {
    throw new BadRequest("Notebook log is too large to rewrite on this server.");
  }
  const log = await storage.get(head.ink_hash);
  return { ...head, ids: readSliceIndex(log).map((s) => s.id), log };
}

/** The log holding pageId: the named notebook's newest Ready log, or a scan of every Ready log. */
async function findLog(snap: Snapshot, storage: BlobStore, pageId: string, notebookId?: string | null): Promise<ReadyLog> {
  for (const head of notebookId === undefined ? snap.logs : [logHead(snap, notebookId)]) {
    const ready = await openLog(storage, head);
    if (ready.ids.includes(pageId)) return ready;
  }
  throw new NotFound("page not found");
}

function rewrite(head: LogHead, hash: string, bytes: number, source: string) {
  return { id: head.id, read_hash: head.ink_hash, next_hash: hash, next_bytes: bytes, source };
}

function edited(snap: Snapshot): Partial<LiveWriterRow> {
  return { cloud_edit_count: Number(snap.cloud_edit_count ?? 0) + 1 };
}

async function sha256Joined(head: Uint8Array, tail: Uint8Array): Promise<string> {
  const Digest = (globalThis as { DigestStream?: new (algorithm: string) => {
    digest: Promise<ArrayBuffer>;
    getWriter(): { write(chunk: Uint8Array): Promise<void>; close(): Promise<void> };
  } }).DigestStream;
  if (!Digest) {
    const out = new Uint8Array(head.byteLength + tail.byteLength);
    out.set(head, 0);
    out.set(tail, head.byteLength);
    return sha256Hex(out);
  }
  const digest = new Digest("SHA-256");
  const writer = digest.getWriter();
  await writer.write(head);
  await writer.write(tail);
  await writer.close();
  return [...new Uint8Array(await digest.digest)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

export async function deletePage(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawPageId: string,
  now = Date.now(),
  notebook?: string | null,
): Promise<{ ok: true; deleted: boolean; page_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  const nb = notebook === undefined ? undefined : notebookKey(notebook);
  const notebooks = nb === undefined ? null : [nb];
  return cloudWrite<{ ok: true; deleted: boolean; page_id: string }>(db, scope.userId, now, { notebooks }, async (snap) => {
    try {
      const ready = await findLog(snap, storage, id, nb);
      const tear = pageDeleteTear(ready.log, id);
      if (ready.ids.filter((x) => x !== id).length !== ready.ids.length - 1) {
        throw new BadRequest("structure write refused: torn log page set mismatch");
      }
      const after = await sha256Joined(ready.log, tear);
      if (storage.putJoined) await storage.putJoined(after, ready.log, tear);
      else {
        const out = new Uint8Array(ready.log.byteLength + tear.byteLength);
        out.set(ready.log, 0);
        out.set(tear, ready.log.byteLength);
        await storage.put(after, out);
      }
      return {
        result: { ok: true, deleted: true, page_id: id },
        commit: {
          logs: [rewrite(ready, after, ready.log.byteLength + tear.byteLength, "cloud_structure")],
          writer: {
            ...UNDO_CLEAR,
            ...edited(snap),
            cloud_undo_log: ready.id,
            cloud_undo_prev: ready.ink_hash,
            cloud_undo_after: after,
            cloud_undo_page: id,
          },
          op: { kind: "delete", page_id: id, payload: { notebook_id: ready.notebook_id } },
        },
      };
    } catch (err) {
      if (err instanceof NotFound && snap.cloud_undo_page === id && !snap.cloud_undo_dest_log) {
        return { result: { ok: true, deleted: false, page_id: id } };
      }
      throw err;
    }
  });
}

/** Undo the open page-delete slot. Move, reorder, and place do not leave an undo. */
export async function undoDelete(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawId: string,
  now = Date.now(),
): Promise<{ ok: true; restored: boolean; page_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawId, "page");
  return cloudWrite<{ ok: true; restored: boolean; page_id: string }>(db, scope.userId, now, { notebooks: [] }, async (undo) => {
    if (
      undo.cloud_undo_page !== id ||
      undo.cloud_undo_dest_log ||
      undo.cloud_undo_nb_position != null ||
      undo.cloud_undo_nb_after_position != null ||
      !undo.cloud_undo_log ||
      !undo.cloud_undo_prev
    ) {
      throw new NotFound("page not found");
    }
    const src = undo.logs.find((l) => l.id === undo.cloud_undo_log);
    if (src?.ink_hash === undo.cloud_undo_prev) {
      return { result: { ok: true, restored: false, page_id: id } };
    }
    if (!src || src.ink_hash !== undo.cloud_undo_after) {
      throw new BadRequest("Undo refused: the notebook changed after this delete.");
    }
    const prevBytes = storage.size
      ? await storage.size(undo.cloud_undo_prev)
      : (await storage.get(undo.cloud_undo_prev)).byteLength;
    if (prevBytes === null) {
      throw new BadRequest("Undo refused: previous ink blob missing from storage.");
    }
    return {
      result: { ok: true, restored: true, page_id: id },
      commit: {
        logs: [rewrite(src, undo.cloud_undo_prev, prevBytes, "cloud_undo")],
        writer: UNDO_CLEAR,
        op: { kind: "undo", page_id: id, payload: {} },
      },
    };
  });
}

export async function reorderPage(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawPageId: string,
  afterId: string | null,
  now = Date.now(),
  notebook?: string | null,
): Promise<{ ok: true; page_id: string; after_id: string | null; order: string[] }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  const after = afterId && UUID.test(afterId) ? afterId.toLowerCase() : null;
  if (afterId && !after) throw new BadRequest("after_id must be a page id or null");
  const nb = notebook === undefined ? undefined : notebookKey(notebook);
  return cloudWrite(db, scope.userId, now, { notebooks: nb === undefined ? null : [nb] }, async (snap) => {
    const ready = await findLog(snap, storage, id, nb);
    if (after && !ready.ids.includes(after)) throw new NotFound("after page not found");
    const without = ready.ids.filter((x) => x !== id);
    const next = without.slice();
    next.splice(after === null ? 0 : without.indexOf(after) + 1, 0, id);
    if (after === id || next.join() === ready.ids.join()) {
      return { result: { ok: true, page_id: id, after_id: after, order: ready.ids }, commit: { writer: UNDO_CLEAR } };
    }
    const out = reorderPageLog(ready.log, id, next.indexOf(id));
    const ids = readSliceIndex(out).map((s) => s.id);
    if (ids.length !== next.length || ids.some((page, i) => page !== next[i])) {
      throw new BadRequest("structure write refused: torn log page set mismatch");
    }
    const hash = await sha256Hex(out);
    await storage.put(hash, out);
    return {
      result: { ok: true, page_id: id, after_id: after, order: next },
      commit: {
        logs: [rewrite(ready, hash, out.byteLength, "cloud_structure")],
        writer: { ...UNDO_CLEAR, ...edited(snap) },
        op: { kind: "reorder", page_id: id, payload: { after_id: after, order: next } },
      },
    };
  });
}

/** Move one page to another notebook. Both logs change in one commit. */
export async function movePage(
  db: SqlRunner,
  storage: BlobStore,
  scope: SyncScope,
  rawPageId: string,
  destNotebook: string,
  beforeId: string | null,
  now = Date.now(),
  sourceNotebook?: string | null,
): Promise<{ ok: true; page_id: string; notebook_id: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawPageId, "page");
  const scratch = destNotebook === "scratchpad";
  if (!scratch && !UUID.test(destNotebook)) throw new NotFound("notebook not found");
  const destId = scratch ? null : destNotebook.toLowerCase();
  const before = beforeId && UUID.test(beforeId) ? beforeId.toLowerCase() : null;
  if (beforeId && !before) throw new BadRequest("before_id must be a page id or null");
  const sourceId = sourceNotebook === undefined ? undefined : notebookKey(sourceNotebook);
  const notebooks = sourceId === undefined ? null : [sourceId, destId];
  return cloudWrite(db, scope.userId, now, { notebooks }, async (snap) => {
    const source = await findLog(snap, storage, id, sourceId);
    if (source.notebook_id === destId) throw new BadRequest("Move needs a different notebook.");
    const dest = await openLog(storage, logHead(snap, destId));
    if (before && !dest.ids.includes(before)) throw new NotFound("before page not found");
    const moved = movePageLogs(source.log, dest.log, id, before);
    const destIds = readSliceIndex(moved.dest).map((s) => s.id);
    const sourceIds = readSliceIndex(moved.source).map((s) => s.id);
    if (!destIds.includes(id) || sourceIds.includes(id)) {
      throw new BadRequest("Move refused: page did not land in the destination.");
    }
    const destHash = await sha256Hex(moved.dest);
    const sourceHash = await sha256Hex(moved.source);
    await storage.put(destHash, moved.dest);
    await storage.put(sourceHash, moved.source);
    return {
      result: { ok: true, page_id: id, notebook_id: destId ?? "scratchpad" },
      commit: {
        logs: [
          rewrite(dest, destHash, moved.dest.byteLength, "cloud_move_dest"),
          rewrite(source, sourceHash, moved.source.byteLength, "cloud_move_src"),
        ],
        writer: { ...UNDO_CLEAR, ...edited(snap) },
        op: { kind: "move", page_id: id, payload: { from: source.notebook_id, to: destId, before_id: before } },
      },
    };
  });
}

/** Place a notebook under parentId, before beforeId. Null beforeId appends. */
export async function placeNotebook(
  db: SqlRunner,
  scope: SyncScope,
  rawNotebookId: string,
  parentId: string | null,
  beforeId: string | null,
  now = Date.now(),
): Promise<{ ok: true; notebook_id: string; parent_id: string | null; position: string }> {
  if (scope.kind !== "user") throw new NotLiveWriter("Google sign-in required");
  const id = parseUuid(rawNotebookId, "notebook");
  const parent = parentId && UUID.test(parentId) ? parentId.toLowerCase() : null;
  if (parentId && !parent) throw new BadRequest("parent_id must be a notebook id or null");
  const before = beforeId && UUID.test(beforeId) ? beforeId.toLowerCase() : null;
  if (beforeId && !before) throw new BadRequest("before_id must be a notebook id or null");
  return cloudWrite(db, scope.userId, now, { notebooks: [], tree: true }, async (snap) => {
    const all = snap.notebooks ?? [];
    const rows = new Map(all.map((r) => [r.id, r]));
    const row = rows.get(id);
    if (!row) throw new NotFound("notebook not found");
    if (parent && !rows.has(parent)) throw new NotFound("parent notebook not found");
    if (parent === id) throw new BadRequest("A notebook cannot be placed under itself.");
    for (let up = parent; up; up = shownParent(rows, up)) {
      if (up === id) throw new BadRequest("A notebook cannot be placed under its own child.");
    }
    const siblings = all
      .filter((r) => shownParent(rows, r.id) === parent && r.id !== id)
      .sort((a, b) => (a.position < b.position ? -1 : a.position > b.position ? 1 : a.id < b.id ? -1 : 1));
    const at = before == null ? siblings.length : siblings.findIndex((r) => r.id === before);
    if (before && at < 0) throw new NotFound("before notebook not found");
    const left = at > 0 ? siblings[at - 1].position : null;
    const right = at < siblings.length ? siblings[at].position : null;
    if (left != null && right != null && left >= right) {
      throw new BadRequest("No position between those notebooks.");
    }
    if (
      shownParent(rows, id) === parent &&
      (left == null || left < row.position) &&
      (right == null || row.position < right)
    ) {
      return { result: { ok: true, notebook_id: id, parent_id: parent, position: row.position } };
    }
    const position = positionBetween(left, right);
    const notebooks: PlacedNotebook[] = [];
    if (parent && isAbove(rows, id, parent)) {
      let loop = rows.get(parent)!;
      while (shownParent(rows, loop.id)) loop = rows.get(loop.parent_id!)!;
      notebooks.push({ ...loop, parent_id: null });
    }
    notebooks.push({ id, parent_id: parent, position });
    return {
      result: { ok: true, notebook_id: id, parent_id: parent, position },
      commit: {
        notebooks,
        writer: edited(snap),
        op: { kind: "place_notebook", page_id: id, payload: { parent_id: parent, before_id: before } },
      },
    };
  });
}

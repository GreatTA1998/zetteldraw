/**
 * Row resolution under single-live-writer lease (not CRDT / peer merge).
 *
 * Live writer pushes with matching base_rev (or idempotent retry) always apply —
 * including compactions or page deletions that reduce ink_bytes (F2 fix). Every
 * replaced ink_hash is preserved in append-only notebook_log_versions (I-5).
 */

export interface NotebookRow {
  id: string;
  title: string;
  position: string;
  parent_id: string | null;
  created_at: number;
  updated_at: number;
  deleted_at: number | null;
  archived: boolean;
  rev: number;
}

export interface BoardRow {
  id: string;
  notebook_id: string | null;
  position: string;
  ink_hash: string | null;
  ink_bytes: number;
  thumb_hash: string | null;
  conflict_of: string | null;
  created_at: number;
  updated_at: number;
  deleted_at: number | null;
  rev: number;
}

export interface LogRow {
  id: string;
  notebook_id: string | null;
  ink_hash: string | null;
  ink_bytes: number;
  slice_height: number;
  conflict_of: string | null;
  created_at: number;
  updated_at: number;
  deleted_at: number | null;
  rev: number;
}

export interface LinkRow {
  id: string;
  source_id: string;
  target_id: string;
  created_at: number;
  updated_at: number;
  deleted_at: number | null;
  rev: number;
}

export type Incoming<T> = Omit<T, "rev"> & { base_rev: number };
export type Status = "applied" | "conflict_won" | "conflict_lost";

export interface Decision<T> {
  status: Status;
  write: Omit<T, "rev"> | null;
  restamp: boolean;
}

function stripBase<T>(incoming: Incoming<T>): Omit<T, "rev"> {
  const { base_rev: _ignored, ...row } = incoming;
  return row as unknown as Omit<T, "rev">;
}

function sameNotebook(a: Omit<NotebookRow, "rev">, b: Omit<NotebookRow, "rev">): boolean {
  return (
    a.title === b.title &&
    a.position === b.position &&
    a.parent_id === b.parent_id &&
    a.deleted_at === b.deleted_at &&
    a.archived === b.archived &&
    a.updated_at === b.updated_at
  );
}

function sameLog(a: Omit<LogRow, "rev">, b: Omit<LogRow, "rev">): boolean {
  return (
    a.notebook_id === b.notebook_id &&
    a.ink_hash === b.ink_hash &&
    a.ink_bytes === b.ink_bytes &&
    a.slice_height === b.slice_height &&
    a.conflict_of === b.conflict_of &&
    a.deleted_at === b.deleted_at &&
    a.updated_at === b.updated_at
  );
}

function sameLink(a: Omit<LinkRow, "rev">, b: Omit<LinkRow, "rev">): boolean {
  return (
    a.source_id === b.source_id &&
    a.target_id === b.target_id &&
    a.deleted_at === b.deleted_at &&
    a.updated_at === b.updated_at
  );
}

/**
 * Whole notebook log apply. Never shrink-rejects or creates conflict_of shelves:
 * single-writer lease protects against stale peers, and notebook_log_versions
 * preserves every replaced ink_hash for recovery.
 */
export function resolveLog(existing: LogRow | null, incoming: Incoming<LogRow>): Decision<LogRow> {
  const row = stripBase(incoming);
  if (existing === null) {
    return { status: "applied", write: row, restamp: false };
  }
  if (sameLog(existing, row)) {
    return { status: "applied", write: null, restamp: false };
  }
  if (incoming.base_rev === existing.rev) {
    return { status: "applied", write: row, restamp: false };
  }
  return row.updated_at > existing.updated_at
    ? { status: "conflict_won", write: row, restamp: false }
    : { status: "conflict_lost", write: null, restamp: true };
}

export function resolveLink(existing: LinkRow | null, incoming: Incoming<LinkRow>): Decision<LinkRow> {
  const row = stripBase(incoming);
  if (existing === null) {
    return { status: "applied", write: row, restamp: false };
  }
  if (sameLink(existing, row)) {
    return { status: "applied", write: null, restamp: false };
  }
  if (incoming.base_rev === existing.rev) {
    return { status: "applied", write: row, restamp: false };
  }
  return row.updated_at > existing.updated_at
    ? { status: "conflict_won", write: row, restamp: false }
    : { status: "conflict_lost", write: null, restamp: true };
}

export type NotebookPush = Omit<Incoming<NotebookRow>, "parent_id"> & { parent_id?: string | null };

export function resolveNotebook(existing: NotebookRow | null, incoming: NotebookPush): Decision<NotebookRow> {
  const row = stripBase(incoming) as Omit<NotebookRow, "rev"> & { parent_id?: string | null };
  if (row.parent_id === undefined) {
    row.parent_id = existing?.parent_id ?? null;
  }
  if (existing === null) {
    return { status: "applied", write: row, restamp: false };
  }
  if (sameNotebook(existing, row)) {
    return { status: "applied", write: null, restamp: false };
  }
  // Untouched install placeholders (updated_at === 0) must never overwrite a server notebook.
  if (row.updated_at === 0) {
    return { status: "conflict_lost", write: null, restamp: true };
  }
  if (incoming.base_rev === existing.rev) {
    return { status: "applied", write: row, restamp: false };
  }
  return row.updated_at > existing.updated_at
    ? { status: "conflict_won", write: row, restamp: false }
    : { status: "conflict_lost", write: null, restamp: true };
}

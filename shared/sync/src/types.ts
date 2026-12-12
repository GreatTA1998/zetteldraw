/** Shared runtime-agnostic primitives for Render (pg.Pool) and Cloudflare Worker (postgres.js). */

export const SCHEMA_VERSION = 5;
export const UUID = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;
export const SHA256 = /^[0-9a-f]{64}$/;
export const CLOUD_DEVICE_ID = "cloud";

/** How long a Hand off / Hand back window stays open before safely falling back to return_state. */
export const HANDOFF_MS = 48 * 60 * 60 * 1000;

export type SyncScope = { kind: "user"; userId: string } | { kind: "unowned" };

export type OwnerTable = "notebooks" | "boards" | "notebook_logs" | "page_links";

export type LeaseState = "device_live" | "device_prepared" | "cloud_live" | "handoff_open";
export type PrepareReason = "prepared" | "lost_device";
export type ReturnState = "device_live" | "cloud_live";

export interface SqlClient {
  query<T = Record<string, unknown>>(sql: string, params?: readonly unknown[]): Promise<{ rows: T[] }>;
}

export interface SqlRunner extends SqlClient {
  transaction<T>(fn: (tx: SqlClient) => Promise<T>): Promise<T>;
}

export interface BlobStore {
  has(hash: string): Promise<boolean>;
  get(hash: string): Promise<Uint8Array>;
  put(hash: string, bytes: Uint8Array): Promise<unknown>;
  /** Cheap byte length without loading the body (R2 HEAD). */
  size?(hash: string): Promise<number | null>;
  /** Stream the object. Used to index page ids without holding the log. */
  open?(hash: string): Promise<{ body: ReadableStream<Uint8Array>; size: number } | null>;
  /** Single-list presence index (R2 list) so backupStatus / prepareSeal use O(1) subrequests. */
  listHashes?(): Promise<Set<string>>;
}

export class NeedsSync extends Error {
  constructor(message = "This page needs a Boox sync before it can be edited on the web.") {
    super(message);
    this.name = "NeedsSync";
  }
}

export class BadRequest extends Error {
  constructor(message: string) {
    super(message);
    this.name = "BadRequest";
  }
}

export class NotFound extends Error {
  constructor(message: string) {
    super(message);
    this.name = "NotFound";
  }
}

export class Forbidden extends Error {
  constructor(message: string) {
    super(message);
    this.name = "Forbidden";
  }
}

export class Busy extends Error {
  constructor(message = "Another library write is already running.") {
    super(message);
    this.name = "Busy";
  }
}

export class NotLiveWriter extends Error {
  readonly sotLabel: string;
  readonly sotSince: number | null;

  constructor(message: string, sotLabel = "", sotSince: number | null = null) {
    super(message);
    this.name = "NotLiveWriter";
    this.sotLabel = sotLabel;
    this.sotSince = sotSince;
  }
}

/** Structured missing-blob refusal so v276 Prepare can upload only the missing hashes once. */
export class MissingBlobsError extends BadRequest {
  readonly missingHashes: string[];

  constructor(message: string, missingHashes: string[]) {
    super(message);
    this.name = "MissingBlobsError";
    this.missingHashes = missingHashes;
  }
}

export async function sha256Hex(bytes: Uint8Array): Promise<string> {
  // A 32 MB log is hashed while the source log is still live. Copy only a partial view.
  const owned =
    bytes.byteOffset === 0 && bytes.buffer instanceof ArrayBuffer && bytes.byteLength === bytes.buffer.byteLength
      ? (bytes as Uint8Array<ArrayBuffer>)
      : new Uint8Array(bytes);
  const dig = await crypto.subtle.digest("SHA-256", owned);
  return [...new Uint8Array(dig)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

export function base64ToBytes(b64: string): Uint8Array {
  const bin = atob(b64);
  const out = new Uint8Array(bin.length);
  for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
  return out;
}

export function bytesToBase64(bytes: Uint8Array): string {
  let bin = "";
  const chunk = 0x8000;
  for (let i = 0; i < bytes.length; i += chunk) {
    bin += String.fromCharCode(...bytes.subarray(i, i + chunk));
  }
  return btoa(bin);
}

/** SQL predicates shared by push, pull, logHeads, backupStatus, and structure writes. */
export function ownedByUserSql(table: OwnerTable, alias: string, userParam: number): string {
  return `EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = '${table}' AND o.row_id = ${alias}.id AND o.user_id = $${userParam})`;
}

export function unownedSql(table: OwnerTable, alias: string): string {
  return `NOT EXISTS (SELECT 1 FROM row_owners o WHERE o.table_name = '${table}' AND o.row_id = ${alias}.id)`;
}

export function visibilitySql(table: OwnerTable, alias: string, scope: SyncScope, userParam: number): string {
  return scope.kind === "user" ? ownedByUserSql(table, alias, userParam) : unownedSql(table, alias);
}

export async function currentMaxRev(tx: SqlClient, scope: SyncScope): Promise<number> {
  const params = scope.kind === "user" ? [scope.userId] : [];
  const nVis = visibilitySql("notebooks", "n", scope, 1);
  const lVis = visibilitySql("notebook_logs", "l", scope, 1);
  const kVis = visibilitySql("page_links", "k", scope, 1);
  const res = await tx.query<{ rev: number }>(
    `SELECT GREATEST(
       COALESCE((SELECT max(n.rev) FROM notebooks n WHERE ${nVis}), 0),
       COALESCE((SELECT max(l.rev) FROM notebook_logs l WHERE ${lVis}), 0),
       COALESCE((SELECT max(k.rev) FROM page_links k WHERE ${kVis}), 0)
     )::bigint AS rev`,
    params,
  );
  return Number(res.rows[0]?.rev ?? 0);
}

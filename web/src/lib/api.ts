export interface Notebook {
  id: string;
  kind: "scratchpad" | "notebook";
  title: string;
  position: string | null;
  /** Shown parent. A missing or looping stored parent is returned as null. */
  parent_id?: string | null;
  archived?: boolean;
  /** -1 when the notebook has a Ready log whose page count is not cached yet. */
  page_count: number;
  last_edited_at: number | null;
  updated_at: number | null;
  rev: number | null;
}

export interface PageLink {
  id: string;
  direction: "out" | "in";
  other_id: string;
  other_notebook_id: string;
  other_notebook_title: string;
  other_index: number;
  other_count: number;
}

export interface Page {
  id: string;
  notebook_id: string | null;
  position: string;
  ink_hash: string | null;
  ink_bytes: number;
  created_at: number;
  updated_at: number;
  rev: number;
  /** Absent on older servers until /web pages enrichment ships. */
  links?: PageLink[];
}

export interface PagePlace {
  page_id: string;
  notebook_id: string;
  notebook_title: string;
  index: number;
  count: number;
}

export const SCRATCHPAD = "scratchpad";

export class ApiError extends Error {
  constructor(
    readonly status: number,
    message: string,
  ) {
    super(message);
  }
}

/** Server /web/... paths as served through the Next.js proxy. */
export function proxied(serverPath: string | null): string | null {
  return serverPath ? serverPath.replace(/^\/web\//, "/api/zd/") : null;
}

/** Ready .zdl bytes, streamed by the sync worker on this origin. `rev` busts the paper cache after a move. */
export function notebookInkUrl(notebookId: string, rev?: number | null): string {
  const url = `/web/notebooks/${notebookId}/ink`;
  return rev == null ? url : `${url}?v=${rev}`;
}

/** Download a notebook log and refuse a short or altered body. */
export async function readInk(url: string, bytes: number, hash: string): Promise<Uint8Array> {
  const res = await fetch(url, { cache: "no-store", credentials: "same-origin", signal: AbortSignal.timeout(90_000) });
  if (!res.ok) throw new Error(res.status === 404 ? "Ink log missing" : `Ink fetch failed (${res.status})`);
  const buf = await res.arrayBuffer();
  if (buf.byteLength !== bytes) throw new Error("Ink log incomplete");
  const digest = await crypto.subtle.digest("SHA-256", buf);
  const hex = Array.from(new Uint8Array(digest), (b) => b.toString(16).padStart(2, "0")).join("");
  if (hex !== hash) throw new Error("Ink log incomplete");
  return new Uint8Array(buf);
}

const REQUEST_TIMEOUT_MS = 90_000;

/** Toast text for a failed library call. A 500 keeps the server's error text. */
export function libraryError(status: number, body: { error?: string; message?: string } | null): string {
  const detail = body?.message || body?.error;
  if (status === 401) return detail ? `401: ${detail}` : "Sign-in expired or was not accepted. Sign in again.";
  if (status === 502 || status === 504) return detail ? `${status}: ${detail}` : "The zetteldraw server is not responding.";
  if (status === 429) return detail ? `429: ${detail}` : "The library is busy. Wait a moment and try again.";
  return detail ? `${status}: ${detail}` : `Request failed (${status}).`;
}

async function request<T>(path: string, init?: RequestInit): Promise<T> {
  const timeout = AbortSignal.timeout(REQUEST_TIMEOUT_MS);
  const signal = init?.signal ? AbortSignal.any([init.signal, timeout]) : timeout;
  let res: Response;
  try {
    res = await fetch(path, {
      ...init,
      signal,
      headers: init?.body
        ? { "content-type": "application/json", ...(init.headers as Record<string, string> | undefined) }
        : init?.headers,
      cache: "no-store",
    });
  } catch {
    throw new ApiError(
      0,
      timeout.aborted
        ? "The library did not answer in time. Try again."
        : "Can't reach the overview server. Check your connection.",
    );
  }
  const text = await res.text();
  let body: ({ error?: string; message?: string } & T) | null = null;
  if (text) {
    try {
      body = JSON.parse(text) as { error?: string; message?: string } & T;
    } catch {
      if (res.ok) throw new ApiError(res.status, "The library response was incomplete. Try again.");
    }
  }
  if (!res.ok) throw new ApiError(res.status, libraryError(res.status, body));
  if (body === null) throw new ApiError(res.status, "The library response was incomplete. Try again.");
  return body;
}

export const fetcher = <T,>(path: string) => request<T>(path);

export const api = {
  session: () =>
    request<{ authenticated: boolean; shared?: boolean; google?: boolean }>("/api/session"),
  signInWithGoogle: (idToken: string) =>
    request<{ authenticated: boolean }>("/api/session", {
      method: "POST",
      body: JSON.stringify({ id_token: idToken }),
    }),
  /** Legacy device-token sign-in (only when Google client id is unset). */
  signIn: (token: string) =>
    request<{ authenticated: boolean }>("/api/session", { method: "POST", body: JSON.stringify({ token }) }),
  signOut: () => request<{ authenticated: boolean }>("/api/session", { method: "DELETE" }),
  notebooksKey: "/api/zd/notebooks",
  pagesKey: (notebookId: string) => `/api/zd/notebooks/${notebookId}/pages`,
  backupStatusKey: "/api/zd/backup-status",
  writerKey: "/api/zd/writer",
  handOffWriter: () => request<WriterStatus>("/api/writer/hand-off", { method: "POST", body: "{}" }),
  cancelHandOff: () => request<WriterStatus>("/api/writer/cancel", { method: "POST", body: "{}" }),
  ackLostDevice: () => request<WriterStatus>("/api/writer/lost-device", { method: "POST", body: "{}" }),
  handBackWriter: () => request<WriterStatus>("/api/writer/hand-back", { method: "POST", body: "{}" }),
  commitLog: (notebookId: string, bytes: Uint8Array, baseHash: string, baseRev: number, undoPage?: string) =>
    request<{ ok: true; rev: number; ink_hash: string }>(`/api/zd/notebooks/${notebookId}/log`, {
      method: "POST",
      body: bytes as BodyInit,
      headers: {
        "content-type": "application/octet-stream",
        "x-base-hash": baseHash,
        "x-base-rev": String(baseRev),
        ...(undoPage ? { "x-undo-page": undoPage } : {}),
      },
    }),
  commitMove: (
    sourceId: string,
    destId: string,
    source: Uint8Array,
    dest: Uint8Array,
    sourceHash: string,
    sourceRev: number,
    destHash: string,
    destRev: number,
  ) => {
    const body = new Uint8Array(dest.byteLength + source.byteLength);
    body.set(dest, 0);
    body.set(source, dest.byteLength);
    return request<{ ok: true; source_rev: number; dest_rev: number }>(`/api/zd/notebooks/${sourceId}/move`, {
      method: "POST",
      body: body as BodyInit,
      headers: {
        "content-type": "application/octet-stream",
        "x-base-hash": sourceHash,
        "x-base-rev": String(sourceRev),
        "x-dest-notebook": destId,
        "x-dest-hash": destHash,
        "x-dest-rev": String(destRev),
        "x-dest-bytes": String(dest.byteLength),
      },
    });
  },
  undoDeletePage: (pageId: string) =>
    request<{ ok: true; restored: boolean; page_id: string }>(`/api/zd/pages/${pageId}/undo`, {
      method: "POST",
      body: "{}",
    }),
  placeNotebook: (notebookId: string, parentId: string | null, beforeId: string | null) =>
    request<{ ok: true; notebook_id: string }>(`/api/zd/notebooks/${notebookId}/place`, {
      method: "POST",
      body: JSON.stringify({ parent_id: parentId, before_id: beforeId }),
    }),
  createNotebook: (title: string, parentId: string | null, log: Uint8Array, sliceHeight: number) =>
    request<{ ok: true; notebook_id: string; title: string }>("/api/zd/notebooks", {
      method: "POST",
      body: JSON.stringify({
        title,
        parent_id: parentId,
        slice_height: sliceHeight,
        log_b64: btoa(String.fromCharCode(...log)),
      }),
    }),
  renameNotebook: (notebookId: string, title: string) =>
    request<{ ok: true; notebook_id: string; title: string }>(`/api/zd/notebooks/${notebookId}/rename`, {
      method: "POST",
      body: JSON.stringify({ title }),
    }),
  archiveNotebook: (notebookId: string, archived: boolean) =>
    request<{ ok: true; notebook_id: string; archived: boolean }>(`/api/zd/notebooks/${notebookId}/archive`, {
      method: "POST",
      body: JSON.stringify({ archived }),
    }),
  deleteNotebook: (notebookId: string, inkHash: string) =>
    request<{ ok: true; notebook_id: string; moved: number }>(`/api/zd/notebooks/${notebookId}/delete`, {
      method: "POST",
      body: JSON.stringify({ ink_hash: inkHash }),
    }),
};

export interface BackupStatus {
  ok: boolean;
  ready_for_device_restore: boolean;
  notebooks: number;
  /** Board ink with no covering Ready notebook_log (restore-critical). */
  boards_with_ink: number;
  logs_with_ink: number;
  missing: Array<{ table: "boards" | "notebook_logs"; id: string; ink_hash: string }>;
  note: string;
}

/** Live-writer (source of truth) lease for Play / new-device cutover. */
export interface WriterStatus {
  state: "live" | "cloud_live" | "handoff_open" | "none";
  lease_state?: "device_live" | "device_prepared" | "cloud_live" | "handoff_open" | "none";
  prepare_reason?: "prepared" | "lost_device" | null;
  prepared_rev?: number | null;
  handoff_rev?: number | null;
  writer_kind?: "device" | "cloud" | null;
  can_hand_back?: boolean;
  can_cancel_cloud?: boolean;
  cloud_edit_count?: number;
  device_id: string | null;
  device_label: string;
  claimed_at: number | null;
  last_seen_at: number | null;
  handoff_until: number | null;
  handoff_open: boolean;
  transfer_prepared: boolean;
  transfer_prepared_at: number | null;
  lost_device_ack: boolean;
  lost_device_ack_at: number | null;
  can_hand_off: boolean;
  backup_ready: boolean;
  note: string;
}

/** Android-style link label: "→ journal 3/12". */
export function pageLinkLabel(link: PageLink): string {
  const arrow = link.direction === "out" ? "→" : "←";
  return `${arrow} ${link.other_notebook_title} ${link.other_index}/${link.other_count}`;
}

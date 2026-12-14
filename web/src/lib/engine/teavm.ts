import type { PageInk } from "./types";

type WorkerReply = {
  ok: boolean;
  error?: string;
  digest?: string;
  xy?: Float32Array;
  widths?: Float32Array;
  counts?: Int32Array;
  heights?: Int32Array;
  origins?: Float32Array;
  strokeAt?: Int32Array;
  pageIds?: string[];
  pageWidth?: number;
  sliceHeight?: number;
  bytes?: Uint8Array;
  dest?: Uint8Array;
  worker_ms?: number;
  notebook?: string;
};

const OPEN_MS = 90_000;
let library: Worker | null = null;
let chain: Promise<unknown> = Promise.resolve();
let openHash = "";
const readyHash = new Map<string, string>();

function paperStore(mode: IDBTransactionMode): Promise<IDBObjectStore> {
  return new Promise((resolve, reject) => {
    const open = indexedDB.open("zd-paper", 1);
    open.onupgradeneeded = () => open.result.createObjectStore("paper");
    open.onsuccess = () => resolve(open.result.transaction("paper", mode).objectStore("paper"));
    open.onerror = () => reject(open.error);
  });
}

function paperRequest<T>(mode: IDBTransactionMode, run: (store: IDBObjectStore) => IDBRequest<T>): Promise<T> {
  return paperStore(mode).then((store) => new Promise((resolve, reject) => {
    const req = run(store);
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  }));
}

/** Keep the replayed paper so a reload can paint before the worker opens again. */
export function rememberPaper(id: string, hash: string, ink: PageInk): void {
  void paperRequest("readwrite", (store) => store.put({ hash, ink }, id)).catch(() => {});
}

/** Last painted paper for this notebook. The worker still has to open before a stroke. */
export async function restorePaper(id: string): Promise<PageInk | null> {
  const row = await paperRequest<{ hash: string; ink: PageInk } | undefined>("readonly", (store) => store.get(id)).catch(() => undefined);
  return row?.ink?.xy ? row.ink : null;
}

function transferable(bytes: Uint8Array): ArrayBuffer {
  if (bytes.byteOffset === 0 && bytes.byteLength === bytes.buffer.byteLength && bytes.buffer instanceof ArrayBuffer) {
    return bytes.buffer;
  }
  const copy = new ArrayBuffer(bytes.byteLength);
  new Uint8Array(copy).set(bytes);
  return copy;
}

function call(message: Record<string, unknown>, transfer: Transferable[] = []): Promise<WorkerReply> {
  const run = async () => {
    if (!library) library = new Worker("/engine/worker.js");
    const worker = library;
    return await new Promise<WorkerReply>((resolve, reject) => {
      const timer = window.setTimeout(() => reject(new Error("Ink did not load in time")), OPEN_MS);
      worker.onmessage = (event) => {
        window.clearTimeout(timer);
        const reply = event.data as WorkerReply;
        if (!reply.ok) reject(new Error(reply.error || "engine call failed"));
        else {
          resolve(reply);
        }
      };
      worker.onerror = (event) => {
        window.clearTimeout(timer);
        reject(new Error(event.message || "engine worker failed"));
      };
      worker.postMessage(message, transfer);
    });
  };
  const next = chain.then(run, run);
  chain = next.then(() => undefined, () => undefined);
  return next;
}

function inkOf(reply: WorkerReply): PageInk {
  if (!reply.xy || !reply.counts || !reply.widths || !reply.heights || !reply.strokeAt || !reply.origins) {
    throw new Error("engine pages missing");
  }
  const line = reply.digest?.split("\n").find((item) => item.startsWith("page1_sha256="));
  return {
    digest: line ? line.slice("page1_sha256=".length) : reply.digest || "",
    xy: reply.xy,
    widths: reply.widths,
    counts: reply.counts,
    heights: reply.heights,
    origins: reply.origins,
    strokeAt: reply.strokeAt,
    pageIds: reply.pageIds ?? [],
    notebookId: reply.notebook || "",
    pageWidth: reply.pageWidth ?? 1264,
    sliceHeight: reply.sliceHeight ?? 1420,
    replayMs: reply.worker_ms ?? -1,
  };
}

let held: PageInk | null = null;
const watchers = new Set<() => void>();

function publish(ink: PageInk): PageInk {
  held = ink;
  for (const watch of watchers) watch();
  return ink;
}

export function watchPaper(cb: () => void): () => void {
  watchers.add(cb);
  return () => { watchers.delete(cb); };
}

/** Last pages the engine returned. Empty until openNotebook or paperPages. */
export function heldPaper(): PageInk | null {
  return held;
}

export function touchPaper(): void {
  if (held) publish({ ...held });
}

export function notebookHash(): string {
  return openHash;
}

export function noteNotebookHash(hash: string): void {
  openHash = hash;
}

export async function lastNotebook(): Promise<string> {
  const id = await paperRequest<string | undefined>("readonly", (store) => store.get("__open")).catch(() => undefined);
  return typeof id === "string" && id ? id : "scratchpad";
}

/** NotebookPaper.replay, kept resident. InkSheetStore keeps every Ready sheet the same way. */
export async function openNotebook(id: string, bytes: Uint8Array, hash: string): Promise<PageInk> {
  const payload = transferable(bytes);
  const reply = await call({ op: "open", id, bytes: payload }, [payload]);
  const ink = inkOf(reply);
  if (ink.notebookId !== id) throw new Error("Could not open that notebook.");
  openHash = hash;
  readyHash.set(id, hash);
  rememberPaper(id, hash, ink);
  void paperRequest("readwrite", (store) => store.put(id, "__open")).catch(() => {});
  return publish(ink);
}

/** Replay a log into the engine without changing the notebook that is open. A log the engine already holds at this hash is not read again. */
export async function readyNotebook(id: string, hash: string, read: () => Promise<Uint8Array>): Promise<void> {
  if (readyHash.get(id) === hash) return;
  const payload = transferable(await read());
  await call({ op: "ready", id, bytes: payload }, [payload]);
  readyHash.set(id, hash);
}

export function forgetNotebook(id: string): void {
  readyHash.delete(id);
}

/** Pages of the notebook the engine currently holds. */
export async function paperPages(): Promise<PageInk> {
  return publish(inkOf(await call({ op: "pages" })));
}

/** Pen-up. InkRenderer measures the widths, then NotebookPaper.appendStroke records the stroke. */
export async function appendStroke(
  notebookId: string,
  pageId: string,
  strokeId: string,
  xy: Float32Array,
  pressure: Float32Array,
): Promise<{ bytes: Uint8Array; ink: PageInk }> {
  const reply = await call({ op: "stroke", id: notebookId, pageId, strokeId, xy, pressure });
  if (!reply.bytes) throw new Error("Stroke did not rewrite the log");
  return { bytes: reply.bytes, ink: publish(inkOf(reply)) };
}

/** CanvasActivity.movePageToNotebook → RoomBoardRepository.movePageToNotebook. */
export async function movePageToNotebook(pageId: string, destId: string): Promise<{ bytes: Uint8Array; dest: Uint8Array }> {
  const reply = await call({ op: "move", pageId, to: destId });
  if (!reply.bytes || !reply.dest) throw new Error("Move did not rewrite both logs");
  return { bytes: reply.bytes, dest: reply.dest };
}

/** CanvasActivity reorder confirm → RoomBoardRepository.placePageBefore. */
export async function placePageBefore(pageId: string, beforeId: string | null, notebookId: string): Promise<{ bytes: Uint8Array; dest?: Uint8Array }> {
  const reply = await call({ op: "place", pageId, beforeId, notebookId });
  if (!reply.bytes) throw new Error("Reorder did not rewrite the log");
  return { bytes: reply.bytes, dest: reply.dest };
}

/** CanvasActivity.deletePage → RoomBoardRepository.deletePage. */
export async function deletePage(pageId: string): Promise<Uint8Array> {
  const reply = await call({ op: "delete", pageId });
  if (!reply.bytes) throw new Error("Delete did not rewrite the log");
  return reply.bytes;
}

export async function undoPendingDelete(): Promise<Uint8Array | undefined> {
  return (await call({ op: "undo" })).bytes;
}

export async function commitPendingDelete(): Promise<void> {
  await call({ op: "commitDelete" });
}

export async function emptyLog(pageWidth: number, sliceHeight: number): Promise<Uint8Array> {
  const reply = await call({ op: "empty", pageWidth, sliceHeight });
  if (!reply.bytes) throw new Error("empty log failed");
  return reply.bytes;
}

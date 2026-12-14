import type { PageInk, PaperEngine } from "./types";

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
};

const OPEN_MS = 90_000;
let library: Worker | null = null;
let chain: Promise<unknown> = Promise.resolve();
const opened = new Map<string, string>();
const held = new Set<string>();
const resident = new Map<string, PageInk>();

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
  opened.set(id, hash);
  resident.set(id, ink);
  void paperRequest("readwrite", (store) => store.put({ hash, ink }, id)).catch(() => {});
}

/** Last painted paper for this notebook. The worker still has to open before a stroke. */
export async function restorePaper(id: string): Promise<PageInk | null> {
  if (resident.has(id)) return resident.get(id) ?? null;
  const row = await paperRequest<{ hash: string; ink: PageInk } | undefined>("readonly", (store) => store.get(id)).catch(() => undefined);
  if (!row?.ink?.xy || resident.has(id)) return resident.get(id) ?? null;
  opened.set(id, row.hash);
  resident.set(id, row.ink);
  return row.ink;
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
          if (message.op !== "open" && message.op !== "pages" && message.op !== "stroke") resident.clear();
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
    pageWidth: reply.pageWidth ?? 1264,
    sliceHeight: reply.sliceHeight ?? 1420,
    replayMs: reply.worker_ms ?? -1,
  };
}

/** NotebookPaper.replay, kept resident. InkSheetStore keeps every Ready sheet the same way. */
export async function openNotebook(id: string, bytes: Uint8Array, hash: string): Promise<PageInk> {
  const payload = transferable(bytes);
  const reply = await call({ op: "open", id, bytes: payload }, [payload]);
  held.add(id);
  const ink = inkOf(reply);
  rememberPaper(id, hash, ink);
  return ink;
}

export function notebookHeld(id: string): boolean {
  return held.has(id);
}

export function notebookReady(id: string, hash: string): boolean {
  if (!opened.has(id)) return false;
  return hash === "" || opened.get(id) === hash;
}

export function forgetNotebook(id: string): void {
  opened.delete(id);
  held.delete(id);
  resident.delete(id);
}

/** Pages of a Ready notebook. Refuses when that log has not been opened. */
export async function paperPages(id: string): Promise<PageInk> {
  const hit = resident.get(id);
  if (hit && opened.has(id)) return hit;
  const ink = inkOf(await call({ op: "pages", id }));
  resident.set(id, ink);
  return ink;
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
  const ink = inkOf(reply);
  resident.set(notebookId, ink);
  return { bytes: reply.bytes, ink };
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

export class TeaVmEngine implements PaperEngine {
  readonly runtime = "teavm" as const;

  async open(bytes: Uint8Array): Promise<PageInk> {
    return openNotebook("held", bytes, "");
  }

  close(): void {}
}

export async function rewriteLog(
  bytes: Uint8Array,
  op: "delete" | "reorder" | "move",
  pageId: string,
  beforeId: string | null,
  dest?: Uint8Array,
): Promise<{ bytes: Uint8Array; dest?: Uint8Array }> {
  await openNotebook("held", bytes, "held");
  if (op === "move") {
    if (!dest) throw new Error("destination ink missing");
    await openNotebook("dest", dest, "dest");
    return movePageToNotebook(pageId, "dest");
  }
  if (op === "delete") return { bytes: await deletePage(pageId) };
  return placePageBefore(pageId, beforeId, "held");
}

export async function emptyLog(pageWidth: number, sliceHeight: number): Promise<Uint8Array> {
  const reply = await call({ op: "empty", pageWidth, sliceHeight });
  if (!reply.bytes) throw new Error("empty log failed");
  return reply.bytes;
}

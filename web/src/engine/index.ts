/**
 * The notebook engine's public API: the only module the UI may import for
 * notebook state. Every call runs Boox's repository in the engine worker and
 * resolves after the change is in browser storage and the sync outbox.
 */
import { bindHere, handBack as openHandBack } from "./lease";
import type { EngineStatus, Notebook, PageInk, PageLink, Reply } from "./types";

export { pageSlice, SCRATCHPAD } from "./types";
export type { EngineStatus, Notebook, Page, PageInk, PageLink } from "./types";
export { cancelHandOff, confirmLostDevice, writerStatus, type WriterStatus } from "./lease";

/** "editing": this tab runs the engine. "elsewhere": another tab does. */
export type EngineMode = "starting" | "editing" | "elsewhere" | "failed";

const LOCK = "zetteldraw-engine";
const BUDGET_BYTES = 64 * 1024 * 1024;
const PAGE_HEIGHT = 1407;

let worker: Worker | null = null;
let seq = 0;
const pending = new Map<number, { resolve: (reply: Reply) => void; reject: (err: Error) => void }>();
let mode: EngineMode = "starting";
let locking = false;
let failure = "";
let status: EngineStatus | null = null;
let held: PageInk | null = null;
const watchers = new Set<() => void>();

function changed(): void {
  for (const watch of watchers) watch();
}

export function watchEngine(cb: () => void): () => void {
  watchers.add(cb);
  return () => {
    watchers.delete(cb);
  };
}

export const engineMode = (): EngineMode => mode;
export const engineFailure = (): string => failure;
export const engineStatus = (): EngineStatus | null => status;
/** Pages of the open notebook. Null until {@link openNotebook} resolves. */
export const heldPaper = (): PageInk | null => held;

function spawn(): void {
  worker = new Worker(new URL("./worker.ts", import.meta.url), { type: "module" });
  worker.onmessage = (event: MessageEvent<Reply & { status?: EngineStatus }>) => {
    if (event.data.status) {
      status = { ...event.data.status };
      changed();
      return;
    }
    const waiter = pending.get(event.data.id);
    pending.delete(event.data.id);
    if (event.data.error !== undefined) waiter?.reject(new Error(event.data.error));
    else waiter?.resolve(event.data);
  };
}

function call(op: string, ...args: unknown[]): Promise<Reply> {
  if (!worker || mode !== "editing") return Promise.reject(new Error("Editing is open in another tab. Switch editing here first."));
  const id = ++seq;
  return new Promise((resolve, reject) => {
    pending.set(id, { resolve, reject });
    worker!.postMessage({ id, op, args });
  });
}

async function boot(fresh: boolean): Promise<void> {
  worker?.terminate();
  spawn();
  mode = "editing";
  changed();
  try {
    await call("boot", BUDGET_BYTES, PAGE_HEIGHT, fresh);
  } catch (err) {
    mode = "failed";
    failure = err instanceof Error ? err.message : String(err);
    worker?.terminate();
  }
  changed();
}

/**
 * Run the engine in this tab while it holds the browser-wide lock; one tab
 * writes browser storage at a time. {@code steal} is "Switch editing here".
 */
export function startEngine(steal = false): void {
  if (!steal && (mode === "editing" || locking)) return;
  locking = true;
  mode = "starting";
  changed();
  void navigator.locks
    .request(LOCK, steal ? { steal: true } : { ifAvailable: true }, async (lock) => {
      locking = false;
      if (!lock) {
        mode = "elsewhere";
        changed();
        return;
      }
      const onHide = () => {
        const id = status?.deviceId;
        if (!id) return;
        navigator.sendBeacon("/web/writer/release", new Blob([JSON.stringify({ device_id: id })], { type: "application/json" }));
      };
      addEventListener("pagehide", onHide);
      await boot(false);
      await new Promise(() => {});
    })
    .catch(() => {
      // Another tab took editing over: close this tab's storage handles.
      worker?.terminate();
      worker = null;
      for (const waiter of pending.values()) waiter.reject(new Error("Editing moved to another tab."));
      pending.clear();
      mode = "elsewhere";
      changed();
    });
}

/**
 * Make this browser the cloud writer. It starts from a fresh copy of the
 * cloud library; changes this browser never synced are dropped.
 */
export async function handOff(): Promise<void> {
  if (!status?.deviceId) throw new Error("This browser's notebook engine is not running.");
  await bindHere(status.deviceId);
  held = null;
  await boot(true);
}

/** Take a vacant cloud seat without dropping this browser's library. */
export async function resumeHere(): Promise<void> {
  if (!status?.deviceId) throw new Error("This browser's notebook engine is not running.");
  await bindHere(status.deviceId);
}

/** A read-only browser is frozen like a Boox that is not the writer; this restores the cloud's copy again. */
export async function refreshCopy(): Promise<void> {
  if (status?.outbox) throw new Error("This browser has changes the cloud never received. Refreshing would drop them.");
  held = null;
  await boot(true);
}

/** Let a Boox take the lease back once this browser's changes are on the server. */
export async function handBack(): Promise<void> {
  await syncNow();
  if (status?.outbox) throw new Error(status.syncError || "Some changes are not synced yet. Try again when you're online.");
  await openHandBack();
}

function paperOf(reply: Reply): PageInk {
  const r = reply.result as Record<string, unknown>;
  if (!reply.paint) throw new Error("The engine returned no pages.");
  held = {
    notebookId: String(r.notebook),
    pageIds: r.pageIds as string[],
    heights: r.heights as number[],
    origins: r.origins as number[],
    links: (r.links as Record<string, PageLink[]>) ?? {},
    pageWidth: Number(r.pageWidth),
    sliceHeight: Number(r.sliceHeight),
    ...reply.paint,
  };
  changed();
  return held;
}

const pages = async (op: string, ...args: unknown[]) => paperOf(await call(op, ...args));

export async function library(): Promise<Notebook[]> {
  return (await call("library")).result!.notebooks as Notebook[];
}

export const openNotebook = (id: string) => pages("open", id);
/** {@code xy} is in paper coordinates: page y plus the page's {@link pageSlice} origin. */
export const appendStroke = (pageId: string, xy: Float32Array, pressure: Float32Array) =>
  pages("stroke", pageId, crypto.randomUUID(), xy, pressure);
export const addPage = () => pages("createPage");
export const movePage = (pageId: string, notebookId: string) => pages("movePage", pageId, notebookId);
export const placePage = (pageId: string, beforeId: string | null) => pages("placePage", pageId, beforeId);
/** Held for Undo until {@link commitDelete}; a reload before that keeps the page. */
export const deletePage = (pageId: string) => pages("deletePage", pageId);
export const undoDelete = () => pages("undoDelete");
export const commitDelete = async () => void (await call("commitDelete"));
export const createNotebook = async (title: string, parentId: string | null) =>
  String((await call("createNotebook", title, parentId)).result!.id);
export const renameNotebook = async (id: string, title: string) => void (await call("renameNotebook", id, title));
export const archiveNotebook = async (id: string, archived: boolean) => void (await call("archiveNotebook", id, archived));
export const deleteNotebook = async (id: string) => void (await call("deleteNotebook", id));
export const placeNotebook = async (id: string, parentId: string | null, beforeId: string | null) =>
  void (await call("placeNotebook", id, parentId, beforeId));
export const syncNow = async () => void (await call("sync"));
/** Drop every notebook but the open one from memory (tests). The files stay. */
export const evictNotebooks = async () => void (await call("evict"));

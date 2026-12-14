/// <reference lib="webworker" />
import { http } from "./http";
import { Storage } from "./storage";
import type { EngineStatus, Reply, Request } from "./types";

declare const self: DedicatedWorkerGlobalScope & {
  zdfs?: Storage;
  zdhttp?: typeof http;
  /** Engine wasm memory. JsBytes splat reads it; set before the module instantiates. */
  zdmem?: WebAssembly.Memory;
};

const origInstantiate = WebAssembly.instantiate;
WebAssembly.instantiate = function (this: typeof WebAssembly, ...args: never[]) {
  const imports = args[1] as { env?: { memory?: WebAssembly.Memory } } | undefined;
  if (imports?.env?.memory) self.zdmem = imports.env.memory;
  return origInstantiate.apply(this, args as unknown as Parameters<typeof WebAssembly.instantiate>);
} as typeof WebAssembly.instantiate;

type Exports = Record<string, (...args: unknown[]) => unknown>;
type Result = Record<string, unknown> & { ok: boolean; error?: string; outbox?: number };

const SYNC_AFTER_WRITE_MS = 1_500;
const SYNC_EVERY_MS = 60_000;
const READS = new Set(["library", "open", "sync", "evict"]);

let engine: Exports;
let storage: Storage;
let chain: Promise<unknown> = Promise.resolve();
let timer: ReturnType<typeof setTimeout> | undefined;
const status: EngineStatus = { deviceId: "", outbox: 0, lastSyncedAt: 0, restoring: false, resident: [], syncing: false, syncError: null, online: true };

function publish(): void {
  status.online = navigator.onLine;
  self.postMessage({ status });
}

async function call(op: string, args: unknown[]): Promise<Result> {
  const result = JSON.parse(await (engine[op](...args) as Promise<string>)) as Result;
  if (!result.ok) throw new Error(result.error || "The notebook engine refused that.");
  for (const key of ["outbox", "lastSyncedAt", "restoring", "resident"] as const) {
    if (key in result) Object.assign(status, { [key]: result[key] });
  }
  return result;
}

function deviceId(): string {
  const path = "/device-id";
  if (storage.stat(path) > 0) return new TextDecoder().decode(new Uint8Array(storage.read(path, 0, 64)));
  const id = `web-${crypto.randomUUID()}`;
  if (!storage.create(path) || !storage.write(path, 0, new Int8Array(new TextEncoder().encode(id))) || !storage.flush(path)) {
    throw new Error("This browser can't keep notebooks (storage is unavailable, as in a private window).");
  }
  return id;
}

/** {@code fresh} drops this browser's copy so the next sync restores the cloud's. */
async function boot(budget: number, pageHeight: number, fresh: boolean): Promise<Result> {
  try {
    storage = await Storage.open();
  } catch {
    throw new Error("This browser can't keep notebooks (storage is unavailable, as in a private window).");
  }
  if (fresh && !storage.reset("/device-id")) throw new Error("Could not clear this browser's copy. Try again.");
  self.zdfs = storage;
  self.zdhttp = http;
  const runtime = (await import(/* webpackIgnore: true */ /* turbopackIgnore: true */ "/engine/runtime.js" as string)) as {
    load(src: string): Promise<{ exports: Exports }>;
  };
  engine = (await runtime.load("/engine/engine.wasm")).exports;
  engine.main([]);
  status.deviceId = deviceId();
  const result = await call("boot", [location.origin, status.deviceId, budget, pageHeight]);
  self.addEventListener("online", () => schedule(0));
  self.addEventListener("offline", publish);
  schedule(0);
  return result;
}

function schedule(ms: number): void {
  clearTimeout(timer);
  timer = setTimeout(() => void enqueue(sync), ms);
}

async function sync(): Promise<void> {
  if (!navigator.onLine) {
    status.syncError = "Offline. Your work is saved in this browser and syncs when you're back online.";
    return;
  }
  status.syncing = true;
  publish();
  let more = false;
  try {
    const result = await call("sync", []);
    status.syncError = result.blocked ? String(result.message || "Another device is the live writer.") : null;
    more = result.more === true;
  } catch (err) {
    status.syncError = err instanceof Error ? err.message : String(err);
  } finally {
    status.syncing = false;
  }
  await storage.topUp();
  schedule(more ? 0 : SYNC_EVERY_MS);
}

function enqueue<T>(run: () => Promise<T> | T): Promise<T> {
  const next = chain.then(run, run);
  chain = next.then(publish, publish);
  return next;
}

self.onmessage = (event: MessageEvent<Request>) => {
  const { id, op, args } = event.data;
  void enqueue(async () => {
    try {
      const result =
        op === "boot"
          ? await boot(args[0] as number, args[1] as number, args[2] === true)
          : op === "sync"
            ? (await sync(), { ok: true })
            : await call(op, args);
      await storage.topUp();
      // The last pass's verdict does not cover this write; the next pass sets a fresh one.
      if (!READS.has(op)) {
        status.syncError = null;
        schedule(SYNC_AFTER_WRITE_MS);
      }
      const reply: Reply = { id, result };
      if (Array.isArray(result.pageIds)) {
        reply.paint = {
          xy: engine.paintXY() as Float32Array,
          widths: engine.paintWidths() as Float32Array,
          counts: engine.paintCounts() as Int32Array,
          strokeAt: engine.paintStrokeAt() as Int32Array,
        };
        self.postMessage(reply, [reply.paint.xy.buffer, reply.paint.widths.buffer, reply.paint.counts.buffer, reply.paint.strokeAt.buffer]);
      } else {
        self.postMessage(reply);
      }
    } catch (err) {
      self.postMessage({ id, error: err instanceof Error ? err.message : String(err) } satisfies Reply);
    }
  });
};

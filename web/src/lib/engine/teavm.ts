import type { PageInk, PaperEngine } from "./types";

type WorkerReply = {
  ok: boolean;
  error?: string;
  digest?: string;
  xy?: Float32Array;
  widths?: Float32Array;
  counts?: Int32Array;
  heights?: Int32Array;
  strokeAt?: Int32Array;
  pageIds?: string[];
  pageWidth?: number;
  sliceHeight?: number;
  bytes?: Uint8Array;
  dest?: Uint8Array;
  worker_ms?: number;
};

const OPEN_MS = 90_000;
let openWorker: Worker | null = null;
let openReject: ((error: Error) => void) | null = null;

/** Stop the in-flight notebook replay. The next open starts a new worker. */
export function cancelOpen(): void {
  const reject = openReject;
  openReject = null;
  openWorker?.terminate();
  openWorker = null;
  reject?.(new Error("Notebook open cancelled"));
}

function runWorker(message: unknown, transfer: Transferable[], trackOpen = false): Promise<WorkerReply> {
  const worker = new Worker("/engine/worker.js");
  if (trackOpen) {
    openWorker?.terminate();
    openWorker = worker;
  }
  return new Promise<WorkerReply>((resolve, reject) => {
    const timer = window.setTimeout(() => {
      worker.terminate();
      if (openWorker === worker) openWorker = null;
      reject(new Error("Ink did not load in time"));
    }, OPEN_MS);
    const finish = (reply: WorkerReply | null, error?: Error) => {
      window.clearTimeout(timer);
      if (openWorker === worker) {
        openWorker = null;
        openReject = null;
      }
      worker.terminate();
      if (error) reject(error);
      else resolve(reply as WorkerReply);
    };
    if (trackOpen) openReject = (error) => finish(null, error);
    worker.onmessage = (event) => finish(event.data as WorkerReply);
    worker.onerror = (event) => finish(null, new Error(event.message || "engine worker failed"));
    worker.postMessage(message, transfer);
  });
}

function transferable(bytes: Uint8Array): ArrayBuffer {
  if (bytes.byteOffset === 0 && bytes.byteLength === bytes.buffer.byteLength && bytes.buffer instanceof ArrayBuffer) {
    return bytes.buffer;
  }
  const copy = new ArrayBuffer(bytes.byteLength);
  new Uint8Array(copy).set(bytes);
  return copy;
}

export class TeaVmEngine implements PaperEngine {
  readonly runtime = "teavm" as const;
  private worker: Worker | null = null;

  async open(bytes: Uint8Array): Promise<PageInk> {
    this.close();
    const payload = transferable(bytes);
    const reply = await runWorker({ bytes: payload }, [payload], true);
    if (!reply.ok || !reply.digest || !reply.xy || !reply.counts || !reply.widths || !reply.heights || !reply.strokeAt) {
      throw new Error(reply.error || "engine replay failed");
    }
    const line = reply.digest.split("\n").find((item) => item.startsWith("page1_sha256="));
    return {
      digest: line ? line.slice("page1_sha256=".length) : reply.digest,
      xy: reply.xy,
      widths: reply.widths,
      counts: reply.counts,
      heights: reply.heights,
      strokeAt: reply.strokeAt,
      pageIds: reply.pageIds ?? [],
      pageWidth: reply.pageWidth ?? 1264,
      sliceHeight: reply.sliceHeight ?? 1420,
      replayMs: reply.worker_ms ?? -1,
    };
  }

  close(): void {
    this.worker?.terminate();
    this.worker = null;
  }
}

export async function rewriteLog(
  bytes: Uint8Array,
  op: "delete" | "reorder" | "move",
  pageId: string,
  beforeId: string | null,
  dest?: Uint8Array,
): Promise<{ bytes: Uint8Array; dest?: Uint8Array }> {
  const payload = transferable(bytes);
  const destPayload = dest ? transferable(dest) : undefined;
  const reply = await runWorker(
    { bytes: payload, dest: destPayload, op, pageId, beforeId },
    destPayload ? [payload, destPayload] : [payload],
  );
  if (!reply.ok || !reply.bytes) throw new Error(reply.error || "engine rewrite failed");
  return { bytes: reply.bytes, dest: reply.dest };
}

export async function emptyLog(pageWidth: number, sliceHeight: number): Promise<Uint8Array> {
  const reply = await runWorker({ op: "empty", pageWidth, sliceHeight }, []);
  if (!reply.ok || !reply.bytes) throw new Error(reply.error || "empty log failed");
  return reply.bytes;
}

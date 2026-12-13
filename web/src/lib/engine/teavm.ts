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
  worker_ms?: number;
};

export class TeaVmEngine implements PaperEngine {
  readonly runtime = "teavm" as const;
  private worker: Worker | null = null;

  async open(bytes: Uint8Array): Promise<PageInk> {
    this.close();
    const worker = new Worker("/engine/worker.js");
    this.worker = worker;
    const reply = await new Promise<WorkerReply>((resolve, reject) => {
      worker.onmessage = (event) => resolve(event.data as WorkerReply);
      worker.onerror = (event) => reject(new Error(event.message));
      const payload = bytes.byteOffset === 0 && bytes.byteLength === bytes.buffer.byteLength
        ? bytes.buffer
        : bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength);
      worker.postMessage({ bytes: payload }, [payload]);
    });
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
      replayMs: reply.worker_ms ?? -1,
    };
  }

  close(): void {
    this.worker?.terminate();
    this.worker = null;
  }
}

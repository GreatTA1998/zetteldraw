import type { PageInk, PaperEngine } from "./types";

type WorkerReply = {
  ok: boolean;
  error?: string;
  digest?: string;
  xy?: Float64Array;
  counts?: Float64Array;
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
      worker.postMessage({ bytes });
    });
    if (!reply.ok || !reply.digest || !reply.xy || !reply.counts) {
      throw new Error(reply.error || "engine replay failed");
    }
    const line = reply.digest.split("\n").find((item) => item.startsWith("page1_sha256="));
    return {
      digest: line ? line.slice("page1_sha256=".length) : reply.digest,
      xy: Float32Array.from(reply.xy),
      counts: Int32Array.from(reply.counts),
      pageIds: reply.pageIds ?? [],
      replayMs: reply.worker_ms ?? -1,
    };
  }

  close(): void {
    this.worker?.terminate();
    this.worker = null;
  }
}

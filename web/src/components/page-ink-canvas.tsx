"use client";

import { useEffect, useRef, useState } from "react";
import { PAGE_ASPECT } from "@/components/page-grid";
import { readInk } from "@/lib/api";
import { cancelOpen, openEngine, pageSlice, type PageInk } from "@/lib/engine";

const PAGE_WIDTH_PX = 1264;
const paperCache = new Map<string, Promise<PageInk>>();
const inkExpect = new Map<string, { bytes: number; hash: string }>();
let paperUrl = "";
let paperGen = 0;

/** Record the advertised length and hash before a replay. */
export function expectInk(inkUrl: string, bytes: number, hash: string): void {
  inkExpect.set(inkUrl, { bytes, hash });
}

/** Start a new notebook open. A late load of the previous notebook cannot cancel this one. */
export function beginPaper(): void {
  paperGen += 1;
  paperUrl = "";
  cancelOpen();
}

export function paperGeneration(): number {
  return paperGen;
}

/** Drop a failed or cancelled replay so the next open starts clean. */
export function forgetPaper(inkUrl: string): void {
  paperCache.delete(inkUrl);
}

/** One engine replay per notebook ink URL. A stale URL does not cancel the current open. */
export function loadPaper(inkUrl: string, gen = paperGen, hold = true): Promise<PageInk> {
  if (hold && gen !== paperGen) return Promise.reject(new Error("Notebook open cancelled"));
  if (hold && paperUrl && paperUrl !== inkUrl) return Promise.reject(new Error("Notebook open cancelled"));
  if (hold) paperUrl = inkUrl;
  let job = paperCache.get(inkUrl);
  if (!job) {
    const expect = inkExpect.get(inkUrl);
    job = (expect ? readInk(inkUrl, expect.bytes, expect.hash) : Promise.reject(new Error("Ink log incomplete")))
      .then(async (bytes) => {
        if (hold && (gen !== paperGen || paperUrl !== inkUrl)) throw new Error("Notebook open cancelled");
        const engine = openEngine("teavm");
        try {
          return await engine.open(bytes);
        } finally {
          engine.close();
        }
      })
      .catch((err) => {
        paperCache.delete(inkUrl);
        throw err;
      });
    paperCache.set(inkUrl, job);
  }
  return job;
}

export function prefetchPaper(inkUrl: string): void {
  void loadPaper(inkUrl).catch(() => {});
}

function drawPage(ctx: CanvasRenderingContext2D, ink: PageInk, pageId: string, scale: number) {
  const slice = pageSlice(ink, pageId);
  if (!slice) return 0;
  ctx.lineCap = "round";
  ctx.lineJoin = "round";
  ctx.strokeStyle = "#111111";
  ctx.fillStyle = "#111111";
    const minWidth = 1.1 / scale;
  let point = slice.pointAt;
  let strokes = 0;
  const yAt = (i: number) => ink.xy[(point + i) * 2 + 1] - slice.origin;
  for (let s = slice.from; s < slice.to; s++) {
    const n = ink.counts[s] ?? 0;
    if (n <= 0) continue;
    strokes += 1;
    const widthAt = (i: number) => Math.max(ink.widths[point + i] ?? minWidth, minWidth);
    if (n === 1) {
      ctx.beginPath();
      ctx.arc(ink.xy[point * 2], yAt(0), widthAt(0) / 2, 0, Math.PI * 2);
      ctx.fill();
    } else {
      for (let i = 1; i < n; i++) {
        ctx.lineWidth = (widthAt(i - 1) + widthAt(i)) / 2;
        ctx.beginPath();
        ctx.moveTo(ink.xy[(point + i - 1) * 2], yAt(i - 1));
        ctx.lineTo(ink.xy[(point + i) * 2], yAt(i));
        ctx.stroke();
      }
    }
    point += n;
  }
  return strokes;
}

interface Props {
  inkUrl: string | null;
  pageId: string;
  pageHeight?: number;
  className?: string;
  compact?: boolean;
  quiet?: boolean;
}

export function PageInkCanvas({ inkUrl, pageId, pageHeight = 1680, className, compact, quiet }: Props) {
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const [status, setStatus] = useState<"loading" | "ready" | "blank" | "error">("loading");
  const [message, setMessage] = useState<string | null>(null);

  useEffect(() => {
    if (!inkUrl) {
      setStatus("blank");
      setMessage(null);
      return;
    }
    let cancelled = false;
    setStatus("loading");
    setMessage(null);
    loadPaper(inkUrl)
      .then((ink) => {
        if (cancelled) return;
        const slice = pageSlice(ink, pageId);
        const canvas = canvasRef.current;
        if (!slice || !canvas) {
          setStatus("blank");
          return;
        }
        const height = slice.height || pageHeight;
        const outWidth = compact ? 480 : PAGE_WIDTH_PX;
        const scale = outWidth / PAGE_WIDTH_PX;
        const outHeight = Math.round(height * scale);
        canvas.width = outWidth;
        canvas.height = outHeight;
        const ctx = canvas.getContext("2d");
        if (!ctx) {
          setStatus("error");
          setMessage("Canvas unavailable");
          return;
        }
        ctx.fillStyle = "#ffffff";
        ctx.fillRect(0, 0, outWidth, outHeight);
        ctx.save();
        ctx.scale(scale, scale);
        const strokes = drawPage(ctx, ink, pageId, scale);
        ctx.restore();
        setStatus(strokes === 0 ? "blank" : "ready");
      })
      .catch((err) => {
        if (cancelled) return;
        setStatus("error");
        setMessage(err instanceof Error ? err.message : "Ink failed");
      });
    return () => {
      cancelled = true;
    };
  }, [inkUrl, pageId, pageHeight, compact]);

  return (
    <div className={className ?? "relative size-full overflow-hidden bg-white"} style={{ aspectRatio: PAGE_ASPECT }}>
      <canvas
        ref={canvasRef}
        aria-hidden={status !== "ready"}
        className="absolute inset-0 size-full object-contain"
        style={{ opacity: status === "ready" || status === "blank" ? 1 : 0 }}
      />
      {!quiet && status === "loading" && (
        <div className="absolute inset-0 flex items-center justify-center text-sm text-neutral-400">Loading ink…</div>
      )}
      {!quiet && status === "blank" && (
        <div className="absolute inset-0 flex items-center justify-center text-sm text-neutral-400">Blank page</div>
      )}
      {status === "error" && (
        <div className="absolute inset-0 flex items-center justify-center p-4 text-center text-sm text-neutral-500">
          {quiet ? "…" : (message ?? "This page's ink could not be rendered.")}
        </div>
      )}
    </div>
  );
}

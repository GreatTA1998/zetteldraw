"use client";

import { useEffect, useRef, useState } from "react";
import { pageSlice, type PageInk } from "@/engine";

export const PAGE_ASPECT = "1264 / 1680";

/**
 * Paints one page of the open notebook from the engine's arrays. Returns the stroke count.
 * Segments are batched by width, quantized to a quarter output pixel: one stroke() per width
 * instead of one per segment. Ink is one opaque colour, so draw order does not show.
 * Points closer than half an output pixel to the last drawn one are skipped.
 */
function paint(canvas: HTMLCanvasElement, ink: PageInk, pageId: string, outWidth: number): number {
  const slice = pageSlice(ink, pageId);
  const scale = outWidth / ink.pageWidth;
  canvas.width = outWidth;
  canvas.height = Math.round((slice?.height ?? ink.sliceHeight) * scale);
  const ctx = canvas.getContext("2d");
  if (!ctx || !slice) return 0;
  ctx.fillStyle = "#ffffff";
  ctx.fillRect(0, 0, canvas.width, canvas.height);
  ctx.scale(scale, scale);
  ctx.translate(0, -slice.origin);
  ctx.lineCap = "round";
  ctx.strokeStyle = ctx.fillStyle = "#111111";
  const minWidth = 1.1 / scale;
  const near = 0.5 / scale;
  const widths = new Map<number, Path2D>();
  const dots = new Path2D();
  let p = slice.pointAt;
  for (let s = slice.from; s < slice.to; p += ink.counts[s++]) {
    const n = ink.counts[s];
    const width = (i: number) => Math.max(ink.widths[p + i], minWidth);
    if (n === 1) {
      dots.moveTo(ink.xy[p * 2] + width(0) / 2, ink.xy[p * 2 + 1]);
      dots.arc(ink.xy[p * 2], ink.xy[p * 2 + 1], width(0) / 2, 0, Math.PI * 2);
    }
    for (let i = 1, from = 0; i < n; i++) {
      const [fx, fy, x, y] = [ink.xy[(p + from) * 2], ink.xy[(p + from) * 2 + 1], ink.xy[(p + i) * 2], ink.xy[(p + i) * 2 + 1]];
      if (i < n - 1 && Math.abs(x - fx) + Math.abs(y - fy) < near) continue;
      const key = Math.round(((width(from) + width(i)) / 2) * scale * 4);
      const path = widths.get(key) ?? widths.set(key, new Path2D()).get(key)!;
      path.moveTo(fx, fy);
      path.lineTo(x, y);
      from = i;
    }
  }
  for (const [key, path] of widths) {
    ctx.lineWidth = key / 4 / scale;
    ctx.stroke(path);
  }
  ctx.fill(dots);
  return slice.to - slice.from;
}

interface Props {
  ink: PageInk;
  pageId: string;
  className?: string;
  compact?: boolean;
  quiet?: boolean;
  /** Paper coordinates. Absent when this browser can't write. */
  onStroke?: (stroke: { xy: Float32Array; pressure: Float32Array }) => void;
}

export function PageInkCanvas({ ink, pageId, className, compact, quiet, onStroke }: Props) {
  const canvasRef = useRef<HTMLCanvasElement>(null);
  const strokeRef = useRef<{ xy: number[]; pressure: number[] } | null>(null);
  const [strokes, setStrokes] = useState(-1);
  const [shown, setShown] = useState(0);
  const outWidth = compact ? shown : ink.pageWidth;

  useEffect(() => {
    const observer = new ResizeObserver(([entry]) => setShown(Math.ceil(entry.contentRect.width * devicePixelRatio)));
    observer.observe(canvasRef.current!);
    return () => observer.disconnect();
  }, []);

  useEffect(() => {
    if (canvasRef.current && outWidth) setStrokes(paint(canvasRef.current, ink, pageId, outWidth));
  }, [ink, pageId, outWidth]);

  function paperPoint(event: React.PointerEvent<HTMLCanvasElement>) {
    const box = event.currentTarget.getBoundingClientRect();
    const slice = pageSlice(ink, pageId);
    if (!slice || box.width < 1) return null;
    const unit = ink.pageWidth / box.width;
    return [(event.clientX - box.left) * unit, (event.clientY - box.top) * unit + slice.origin, event.pressure || 0.5];
  }

  function draw(event: React.PointerEvent<HTMLCanvasElement>) {
    const stroke = strokeRef.current;
    const point = paperPoint(event);
    const ctx = canvasRef.current?.getContext("2d");
    if (!stroke || !point || !ctx) return;
    stroke.xy.push(point[0], point[1]);
    stroke.pressure.push(point[2]);
    const n = stroke.xy.length;
    if (n < 4) return;
    ctx.lineWidth = 3.2;
    ctx.beginPath();
    ctx.moveTo(stroke.xy[n - 4], stroke.xy[n - 3]);
    ctx.lineTo(stroke.xy[n - 2], stroke.xy[n - 1]);
    ctx.stroke();
  }

  return (
    <div className={className ?? "relative size-full overflow-hidden bg-white"} style={{ aspectRatio: PAGE_ASPECT }}>
      <canvas
        ref={canvasRef}
        aria-label={onStroke ? "Draw on this page" : undefined}
        className="absolute inset-0 size-full object-contain"
        style={{ touchAction: onStroke ? "none" : undefined, cursor: onStroke ? "crosshair" : undefined }}
        onPointerDown={onStroke && ((event) => {
          event.currentTarget.setPointerCapture(event.pointerId);
          strokeRef.current = { xy: [], pressure: [] };
          draw(event);
        })}
        onPointerMove={onStroke && draw}
        onPointerUp={onStroke && ((event) => {
          draw(event);
          const stroke = strokeRef.current;
          strokeRef.current = null;
          if (stroke && stroke.xy.length >= 4) onStroke({ xy: new Float32Array(stroke.xy), pressure: new Float32Array(stroke.pressure) });
        })}
      />
      {!quiet && strokes === 0 && !onStroke && (
        <div className="absolute inset-0 flex items-center justify-center text-sm text-neutral-400">Blank page</div>
      )}
    </div>
  );
}

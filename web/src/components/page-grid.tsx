"use client";

import { memo, useEffect, useRef, useState } from "react";
import { Skeleton } from "@/components/ui/skeleton";
import { PAGE_ASPECT, PageInkCanvas } from "@/components/page-ink-canvas";
import type { PageInk, PageLink } from "@/engine";
import { cn } from "@/lib/utils";

/** Android-style link label: "→ journal 3/12". */
export function linkLabel(link: PageLink): string {
  return `${link.direction === "out" ? "→" : "←"} ${link.other_notebook_title} ${link.other_index}/${link.other_count}`;
}

export function gridStyle(columns: number): React.CSSProperties {
  return {
    gridTemplateColumns: `repeat(${columns}, minmax(0, 1fr))`,
    gap: columns >= 12 ? "0.25rem" : columns >= 7 ? "0.375rem" : "0.625rem",
  };
}

export function PageGridSkeleton({ columns }: { columns: number }) {
  return (
    <div className="grid" style={gridStyle(columns)} aria-busy="true" aria-label="Loading pages">
      {Array.from({ length: columns * 2 }, (_, i) => (
        <Skeleton key={i} className="w-full rounded-sm" style={{ aspectRatio: PAGE_ASPECT }} />
      ))}
    </div>
  );
}

interface CardProps {
  ink: PageInk;
  pageId: string;
  index: number;
  compact: boolean;
  onOpen: (index: number) => void;
  onDelete?: (pageId: string) => void;
  onMove?: (pageId: string) => void;
  onDragPage?: (pageId: string) => void;
}

/** Compact (many-column) cards stay text-only for density. */
export const PageCard = memo(function PageCard({ ink, pageId, index, compact, onOpen, onDelete, onMove, onDragPage }: CardProps) {
  const links = ink.links[pageId] ?? [];
  const ref = useRef<HTMLButtonElement>(null);
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    const el = ref.current;
    if (!el || compact) return;
    const io = new IntersectionObserver((entries) => setVisible(entries.some((e) => e.isIntersecting)), { rootMargin: "240px" });
    io.observe(el);
    return () => io.disconnect();
  }, [compact]);
  const action = "absolute top-1 z-20 rounded-sm bg-white/90 px-1 text-xs text-neutral-700";
  return (
    <div
      className="relative"
      draggable={!!onDragPage}
      onDragStart={(e) => {
        e.dataTransfer.setData("text/plain", pageId);
        onDragPage?.(pageId);
      }}
      onDragEnd={() => onDragPage?.("")}
      onDragOver={(e) => onDragPage && e.preventDefault()}
      onDrop={(e) => {
        e.preventDefault();
        onDragPage?.(pageId);
      }}
    >
      <button
        ref={ref}
        type="button"
        onClick={() => onOpen(index)}
        className={cn(
          "group relative flex w-full flex-col items-start justify-end overflow-hidden rounded-sm border border-neutral-200/80 bg-white text-left transition hover:border-neutral-400 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-foreground",
          compact ? "min-h-10 px-1.5 py-1" : "min-h-14",
        )}
        style={compact ? undefined : { aspectRatio: PAGE_ASPECT }}
        aria-label={`Open page ${index + 1} of ${ink.pageIds.length}`}
      >
        {!compact && visible ? <PageInkCanvas ink={ink} pageId={pageId} compact quiet className="absolute inset-0 size-full" /> : null}
        <span
          className={cn(
            "z-10 tabular-nums",
            compact ? "text-[0.65rem] text-neutral-600" : "absolute left-2 top-1.5 rounded-sm bg-white/85 px-1 text-sm font-medium text-neutral-800",
          )}
        >
          {index + 1}
        </span>
        {!compact && links.length > 0 && (
          <span className="absolute bottom-1.5 left-2 z-10 max-w-[85%] truncate rounded-sm bg-white/85 px-1 text-left text-[0.65rem] text-neutral-500">
            {linkLabel(links[0])}
            {links.length > 1 ? ` · +${links.length - 1}` : ""}
          </span>
        )}
      </button>
      {onMove ? (
        <button type="button" className={cn(action, "right-12")} aria-label={`Move page ${index + 1}`} onClick={() => onMove(pageId)}>
          Move
        </button>
      ) : null}
      {onDelete ? (
        <button type="button" className={cn(action, "right-1")} aria-label={`Delete page ${index + 1}`} onClick={() => onDelete(pageId)}>
          Delete
        </button>
      ) : null}
    </div>
  );
});

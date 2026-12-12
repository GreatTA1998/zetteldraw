"use client";

import { memo, useEffect, useRef, useState } from "react";
import { Skeleton } from "@/components/ui/skeleton";
import { PageInkCanvas } from "@/components/page-ink-canvas";
import { pageLinkLabel, type Page } from "@/lib/api";
import { cn } from "@/lib/utils";

export const PAGE_ASPECT = "1264 / 1680";

/** Gaps ~50% of the prior chrome (was 0.5 / 0.75 / 1.25rem). */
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
  page: Page;
  index: number;
  total: number;
  compact: boolean;
  /** Proxied Ready `.zdl` URL; one fetch shared across cards via paperCache. */
  inkUrl: string | null;
  onOpen: (index: number) => void;
  onDelete?: () => void;
  onMove?: () => void;
  onDragPage?: (pageId: string) => void;
}

/**
 * Page list cell with Ready `.zdl` stroke preview (same SoT as the page viewer).
 * Compact (many-column) mode stays text-only for density.
 */
export const PageCard = memo(function PageCard({
  page,
  index,
  total,
  compact,
  inkUrl,
  onOpen,
  onDelete,
  onMove,
  onDragPage,
}: CardProps) {
  const links = page.links ?? [];
  const ref = useRef<HTMLButtonElement>(null);
  const [visible, setVisible] = useState(false);
  useEffect(() => {
    const el = ref.current;
    if (!el || compact) return;
    const io = new IntersectionObserver(
      (entries) => {
        if (entries.some((e) => e.isIntersecting)) setVisible(true);
      },
      { rootMargin: "240px" },
    );
    io.observe(el);
    return () => io.disconnect();
  }, [compact]);
  return (
    <div
      className="relative"
      draggable={!!onDragPage}
      onDragStart={(e) => {
        e.dataTransfer.setData("text/plain", page.id);
        onDragPage?.(page.id);
      }}
      onDragEnd={() => onDragPage?.("")}
      onDragOver={(e) => {
        if (onDragPage) e.preventDefault();
      }}
      onDrop={(e) => {
        e.preventDefault();
        onDragPage?.(page.id);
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
      aria-label={`Open page ${index + 1} of ${total}`}
    >
      {!compact && inkUrl && visible ? (
        <PageInkCanvas
          inkUrl={inkUrl}
          pageId={page.id}
          compact
          quiet
          className="absolute inset-0 size-full"
        />
      ) : null}
      <span
        className={cn(
          "z-10 tabular-nums",
          compact
            ? "text-[0.65rem] text-neutral-600"
            : "absolute left-2 top-1.5 rounded-sm bg-white/85 px-1 text-sm font-medium text-neutral-800",
        )}
      >
        {index + 1}
      </span>
      {!compact && links.length > 0 && (
        <span className="absolute bottom-1.5 left-2 z-10 max-w-[85%] truncate rounded-sm bg-white/85 px-1 text-left text-[0.65rem] text-neutral-500">
          {pageLinkLabel(links[0])}
          {links.length > 1 ? ` · +${links.length - 1}` : ""}
        </span>
      )}
    </button>
    {onMove ? (
      <button
        type="button"
        className="absolute right-12 top-1 z-20 rounded-sm bg-white/90 px-1 text-xs text-neutral-700"
        aria-label={`Move page ${index + 1}`}
        onClick={(e) => {
          e.stopPropagation();
          onMove();
        }}
      >
        Move
      </button>
    ) : null}
    {onDelete ? (
      <button
        type="button"
        className="absolute right-1 top-1 z-20 rounded-sm bg-white/90 px-1 text-xs text-neutral-700"
        aria-label={`Delete page ${index + 1}`}
        onClick={(e) => {
          e.stopPropagation();
          onDelete();
        }}
      >
        Delete
      </button>
    ) : null}
    </div>
  );
});

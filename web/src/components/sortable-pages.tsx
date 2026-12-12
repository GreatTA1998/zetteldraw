"use client";

import { DndContext, PointerSensor, closestCenter, useSensor, useSensors, type DragEndEvent } from "@dnd-kit/core";
import { SortableContext, rectSortingStrategy, useSortable } from "@dnd-kit/sortable";
import { CSS } from "@dnd-kit/utilities";
import { toast } from "sonner";
import { gridStyle, PageCard } from "@/components/page-grid";
import { api, type Page } from "@/lib/api";
import { reorder } from "@/lib/reorder";

export function SortablePages({
  pages,
  columns,
  inkUrl,
  onOpen,
  onChanged,
}: {
  pages: Page[];
  columns: number;
  inkUrl: string | null;
  onOpen: (index: number) => void;
  onChanged: () => void;
}) {
  const sensors = useSensors(useSensor(PointerSensor, { activationConstraint: { distance: 6 } }));

  async function onDragEnd(event: DragEndEvent) {
    const over = event.over?.id;
    if (!over || event.active.id === over) return;
    const next = reorder(pages, String(event.active.id), String(over));
    if (!next) return;
    try {
      await api.reorderPage(String(event.active.id), next.afterId);
      onChanged();
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "Reorder failed");
    }
  }

  async function onDelete(page: Page) {
    try {
      await api.deletePage(page.id);
      onChanged();
      toast("Page deleted", {
        duration: 5000,
        action: {
          label: "Undo",
          onClick: () => {
            void api.undoDeletePage(page.id).then(onChanged).catch((err) => {
              toast.error(err instanceof Error ? err.message : "Undo failed");
            });
          },
        },
      });
    } catch (err) {
      toast.error(err instanceof Error ? err.message : "Delete failed");
    }
  }

  return (
    <DndContext sensors={sensors} collisionDetection={closestCenter} onDragEnd={(e) => void onDragEnd(e)}>
      <SortableContext items={pages.map((p) => p.id)} strategy={rectSortingStrategy}>
        <div className="grid" style={gridStyle(columns)}>
          {pages.map((page, i) => (
            <SortableCard
              key={page.id}
              page={page}
              index={i}
              total={pages.length}
              compact={columns >= 10}
              inkUrl={inkUrl}
              onOpen={onOpen}
              onDelete={() => void onDelete(page)}
            />
          ))}
        </div>
      </SortableContext>
    </DndContext>
  );
}

function SortableCard(props: {
  page: Page;
  index: number;
  total: number;
  compact: boolean;
  inkUrl: string | null;
  onOpen: (index: number) => void;
  onDelete: () => void;
}) {
  const { attributes, listeners, setNodeRef, transform, transition } = useSortable({ id: props.page.id });
  return (
    <PageCard
      {...props}
      drag={{
        setNodeRef,
        style: { transform: CSS.Transform.toString(transform), transition },
        handle: { ...attributes, ...listeners },
      }}
    />
  );
}

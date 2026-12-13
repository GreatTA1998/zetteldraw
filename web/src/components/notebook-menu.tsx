"use client";

import { useEffect, useState } from "react";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogHeader, DialogTitle } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { SCRATCHPAD, type Notebook } from "@/lib/api";
import { notebookMenuRows, subtreeIds } from "../../../shared/sync/src/tree";

export type MenuMode =
  | { kind: "browse" }
  | { kind: "move"; pageId: string }
  | { kind: "place"; notebookId: string }
  | { kind: "rename"; notebookId: string }
  | { kind: "delete"; notebookId: string };

export function NotebookMenu({
  mode,
  notebooks,
  selectedId,
  highlightId,
  writable,
  onClose,
  onSelect,
  onMove,
  onPlace,
  onCreate,
  onRename,
  onArchive,
  onDelete,
  onMode,
}: {
  mode: MenuMode | null;
  notebooks: Notebook[];
  selectedId: string | undefined;
  highlightId?: string | null;
  writable: boolean;
  onClose: () => void;
  onSelect: (id: string) => void;
  onMove: (pageId: string, notebookId: string) => void;
  onPlace: (notebookId: string, parentId: string | null, beforeId: string | null) => void;
  onCreate: (title: string, parentId: string | null, movePageId: string | null) => void;
  onRename: (notebookId: string, title: string) => void;
  onArchive: (notebookId: string, archived: boolean) => void;
  onDelete: (notebookId: string) => void;
  onMode: (mode: MenuMode) => void;
}) {
  const [archiveView, setArchiveView] = useState(false);
  const [name, setName] = useState("");
  const [dragId, setDragId] = useState<string | null>(null);
  useEffect(() => {
    if (mode === null) {
      setArchiveView(false);
      setName("");
    } else if (mode.kind !== "rename") setName("");
  }, [mode]);
  useEffect(() => {
    if (!highlightId || mode === null) return;
    setName("");
    const row = document.getElementById(`notebook-row-${highlightId}`);
    row?.scrollIntoView({ block: "nearest" });
  }, [highlightId, mode, notebooks]);
  const selected = notebooks.find((n) => n.id === selectedId);
  const placing = mode?.kind === "place" ? mode.notebookId : null;
  const skip = placing ? subtreeIds(notebooks, placing) : new Set<string>();
  if (mode?.kind === "move" && selectedId) skip.add(selectedId);
  const rows = notebookMenuRows(notebooks, {
    archived: mode?.kind === "browse" ? archiveView : false,
    skip,
    includeScratchpad: mode?.kind === "move" || mode?.kind === "browse",
  });
  const title =
    mode?.kind === "place"
      ? "Place notebook under"
      : mode?.kind === "move"
        ? "Move page to notebook"
        : mode?.kind === "rename"
          ? "Rename notebook"
          : mode?.kind === "delete"
            ? "Delete notebook"
            : archiveView
              ? "Archive"
              : "Notebooks";

  return (
    <Dialog
      open={mode !== null}
      onOpenChange={(open) => {
        if (!open) {
          setArchiveView(false);
          setName("");
          onClose();
        }
      }}
    >
      <DialogContent className="sm:max-w-lg">
        <DialogHeader>
          <DialogTitle>{title}</DialogTitle>
        </DialogHeader>
        {mode?.kind === "rename" ? (
          <form
            className="flex gap-2"
            onSubmit={(e) => {
              e.preventDefault();
              onRename(mode.notebookId, name);
            }}
          >
            <Input aria-label="Notebook name" value={name} onChange={(e) => setName(e.target.value)} autoFocus />
            <Button type="submit">Save</Button>
          </form>
        ) : mode?.kind === "delete" ? (
          <div className="flex flex-col gap-3">
            <p>Pages in this notebook move to Scratchpad. Child notebooks move up one level.</p>
            <Button variant="destructive" onClick={() => onDelete(mode.notebookId)}>
              Delete
            </Button>
          </div>
        ) : (
          <>
            {mode?.kind === "browse" && writable && selected?.kind === "notebook" ? (
              <div className="flex flex-wrap gap-1">
                <Button size="sm" variant="outline" onClick={() => { onMode({ kind: "rename", notebookId: selected.id }); setName(selected.title); }}>
                  Rename
                </Button>
                {!selected.archived ? (
                  <>
                    <Button size="sm" variant="outline" onClick={() => onMode({ kind: "place", notebookId: selected.id })}>
                      Place under
                    </Button>
                    <Button size="sm" variant="outline" onClick={() => onPlace(selected.id, null, null)}>
                      Make top level
                    </Button>
                  </>
                ) : null}
                <Button size="sm" variant="outline" onClick={() => onArchive(selected.id, !selected.archived)}>
                  {selected.archived ? "Unarchive" : "Archive"}
                </Button>
                <Button size="sm" variant="outline" onClick={() => onMode({ kind: "delete", notebookId: selected.id })}>
                  Delete
                </Button>
              </div>
            ) : null}
            <div className="flex max-h-[min(70vh,32rem)] flex-col gap-1 overflow-y-auto">
              {mode?.kind === "move" && highlightId ? (
                <p className="px-2 py-1 text-sm">
                  {notebooks.find((n) => n.id === highlightId)?.title ?? "New notebook"} is ready. Move this page here?
                </p>
              ) : null}
              {mode?.kind === "place" ? (
                <button type="button" className="rounded-sm px-2 py-1 text-left text-sm hover:bg-muted" onClick={() => onPlace(mode.notebookId, null, null)}>
                  Top level
                </button>
              ) : null}
              {rows.length === 0 ? <p className="px-2 py-1 text-sm text-muted-foreground">No notebooks here.</p> : null}
              {rows.map((row) => (
                <button
                  key={row.id}
                  id={`notebook-row-${row.id}`}
                  type="button"
                  draggable={writable && mode?.kind === "browse" && !archiveView && row.id !== SCRATCHPAD}
                  onDragStart={() => setDragId(row.id)}
                  onDragOver={(e) => {
                    if (dragId) e.preventDefault();
                  }}
                  onDrop={(e) => {
                    e.preventDefault();
                    if (!dragId || dragId === row.id || row.id === SCRATCHPAD) return;
                    const rect = e.currentTarget.getBoundingClientRect();
                    const into = e.clientY > rect.top + rect.height / 2;
                    const target = notebooks.find((n) => n.id === row.id);
                    if (into) onPlace(dragId, row.id, null);
                    else onPlace(dragId, target?.parent_id ?? null, row.id);
                    setDragId(null);
                  }}
                  className={`rounded-sm px-2 py-1 text-left text-sm hover:bg-muted ${row.id === highlightId ? "bg-muted font-medium ring-1 ring-foreground" : ""}`}
                  style={{ paddingLeft: 8 + row.depth * 16 }}
                  onClick={() => {
                    if (mode?.kind === "move") onMove(mode.pageId, row.id);
                    else if (mode?.kind === "place") onPlace(mode.notebookId, row.id, null);
                    else onSelect(row.id);
                  }}
                >
                  {row.id === highlightId && mode?.kind === "move" ? `${row.title} · Move page here` : row.title}
                </button>
              ))}
              {writable && mode?.kind !== "place" && !(mode?.kind === "browse" && archiveView) ? (
                <form
                  className="mt-1 flex gap-2"
                  onSubmit={(e) => {
                    e.preventDefault();
                    const parent = mode?.kind === "move" ? null : selected?.kind === "notebook" ? selected.id : null;
                    onCreate(name, parent, mode?.kind === "move" ? mode.pageId : null);
                  }}
                >
                  <Input aria-label="New notebook" placeholder="New notebook" value={name} onChange={(e) => setName(e.target.value)} />
                  <Button type="submit" variant="outline">
                    Create
                  </Button>
                </form>
              ) : null}
            </div>
            {mode?.kind === "browse" ? (
              <div className="flex gap-2">
                <Button size="sm" variant="ghost" onClick={() => onSelect(SCRATCHPAD)}>
                  Scratchpad
                </Button>
                <Button size="sm" variant={archiveView ? "secondary" : "ghost"} onClick={() => setArchiveView((v) => !v)}>
                  {archiveView ? "Notebooks" : "Archive"}
                </Button>
              </div>
            ) : null}
          </>
        )}
      </DialogContent>
    </Dialog>
  );
}

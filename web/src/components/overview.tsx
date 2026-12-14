"use client";

import { AlertCircle, Grid2x2, Grid3x3, Loader2, RefreshCw } from "lucide-react";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import useSWR, { useSWRConfig } from "swr";
import { NotebookMenu, type MenuMode } from "@/components/notebook-menu";
import { NotebookNav } from "@/components/notebook-nav";
import { gridStyle, PageCard, PageGridSkeleton } from "@/components/page-grid";
import { toast } from "sonner";
import { acceptPush, appendStroke, deletePage, emptyLog, forgetNotebook, movePageToNotebook, notebookHeld, paperPages, placePageBefore, rememberPaper, residentPaper, restorePaper, undoPendingDelete, type PageInk } from "@/lib/engine";
import { busy, movedPagesToast, type WriteOp } from "@/lib/write-queue";
import { beginPaper, forgetNotebookPaper, forgetPaper } from "@/components/page-ink-canvas";
import { holdLibrary, loadLibrary, loadPages, noteLogRev, prefetchInk } from "@/lib/pages";
import { PageViewer } from "@/components/page-viewer";
import { SignIn } from "@/components/sign-in";
import { Alert, AlertDescription, AlertTitle } from "@/components/ui/alert";
import { Button } from "@/components/ui/button";
import { Slider } from "@/components/ui/slider";
import {
  api,
  ApiError,
  fetcher,
  SCRATCHPAD,
  type BackupStatus,
  type Notebook,
  type Page,
  type PageLink,
  type WriterStatus,
} from "@/lib/api";

const MIN_COLUMNS = 2;
const MAX_COLUMNS = 16;
const REFRESH_MS = 30_000;

type NotebooksResponse = { notebooks: Notebook[] };
type PagesResponse = { notebook_id: string; rev: number; ink_hash: string; ink_bytes: number; pages: Page[] };

function usePersistent<T>(key: string, initial: T): [T, (v: T) => void] {
  const [value, setValue] = useState<T>(() => {
    if (typeof window === "undefined") return initial;
    try {
      const raw = window.localStorage.getItem(key);
      return raw === null ? initial : (JSON.parse(raw) as T);
    } catch {
      return initial;
    }
  });
  const set = useCallback(
    (v: T) => {
      setValue(v);
      try {
        window.localStorage.setItem(key, JSON.stringify(v));
      } catch {}
    },
    [key],
  );
  return [value, set];
}

export function Overview({ googleClientId }: { googleClientId: string | null }) {
  const session = useSWR<{ authenticated: boolean; shared?: boolean; google?: boolean }>(
    "/api/session",
    fetcher,
    { revalidateOnFocus: false },
  );
  const { mutate } = useSWRConfig();
  useEffect(() => {
    void fetcher<NotebooksResponse>(api.notebooksKey)
      .then((data) => mutate(api.notebooksKey, data, { revalidate: false }))
      .catch(() => {});
    let id = SCRATCHPAD;
    try {
      const raw = window.localStorage.getItem("zd.notebook");
      if (raw) id = JSON.parse(raw) as string;
    } catch {}
    prefetchInk(id);
    void restorePaper(id);
  }, [mutate]);

  if (session.error) {
    return (
      <CenteredMessage
        title="Can't reach the zetteldraw server"
        body={session.error instanceof ApiError ? session.error.message : "Something went wrong."}
        onRetry={() => session.mutate()}
      />
    );
  }
  if (!session.data) {
    return (
      <div className="flex min-h-dvh flex-col items-center justify-center gap-3 px-6 text-center">
        <Loader2 className="size-5 animate-spin text-foreground" aria-label="Loading" />
        <p className="text-sm text-foreground">Loading zetteldraw…</p>
      </div>
    );
  }
  if (session.data.shared) {
    if (!session.data.authenticated) {
      return (
        <CenteredMessage
          title="The library is unavailable"
          body="The sync server rejected this site's device token (ZD_DEVICE_TOKEN)."
          onRetry={() => session.mutate()}
        />
      );
    }
    return <Library onSignedOut={() => session.mutate()} />;
  }
  if (!session.data.authenticated) {
    return (
      <SignIn
        googleClientId={googleClientId}
        onSignedIn={() => session.mutate({ authenticated: true, google: !!googleClientId }, { revalidate: false })}
      />
    );
  }
  return (
    <Library
      canSignOut
      onSignedOut={() => session.mutate({ authenticated: false }, { revalidate: false })}
    />
  );
}

function Library({ onSignedOut, canSignOut = false }: { onSignedOut: () => void; canSignOut?: boolean }) {
  const [selectedId, setSelectedId] = usePersistent<string>("zd.notebook", SCRATCHPAD);
  const [columns, setColumns] = usePersistent<number>("zd.columns", 8);
  const [narrow, setNarrow] = useState(false);
  useEffect(() => {
    const mq = window.matchMedia("(max-width: 639px)");
    const sync = () => setNarrow(mq.matches);
    sync();
    mq.addEventListener("change", sync);
    return () => mq.removeEventListener("change", sync);
  }, []);
  const shownColumns = narrow ? Math.min(columns, 2) : columns;
  /** Open by index in the current notebook, or by page id while a notebook switch settles. */
  const [viewerTarget, setViewerTarget] = useState<
    { kind: "index"; index: number } | { kind: "page"; pageId: string } | null
  >(null);

  const writing = useRef(false);
  const [writeBusy, setWriteBusy] = useState(false);
  const writeGen = useRef(0);
  const { mutate } = useSWRConfig();
  const queue = useRef<(WriteOp & { bytes?: Uint8Array; dest?: Uint8Array; from?: string; hash?: string; rev?: number; destHash?: string; destRev?: number; undone?: boolean })[]>([]);
  const draining = useRef(false);
  const holdDelete = useRef(0);
  const refreshMs = viewerTarget !== null || writeBusy ? 0 : REFRESH_MS;
  const notebooksRes = useSWR<NotebooksResponse>(api.notebooksKey, fetcher, {
    refreshInterval: refreshMs,
    keepPreviousData: true,
    errorRetryCount: 0,
  });
  const notebooks = notebooksRes.data?.notebooks;
  const selected = notebooks?.find((n) => n.id === selectedId);
  useEffect(() => {
    if (!notebooks?.length || notebooks.some((n) => n.id === selectedId)) return;
    setSelectedId(notebooks.find((n) => n.kind === "scratchpad")?.id ?? notebooks[0].id);
  }, [notebooks, selectedId, setSelectedId]);
  const pagesKey = selected ? `${api.pagesKey(selected.id)}?links=0` : null;
  const enrichingLinks = useRef(false);
  const pagesRes = useSWR<PagesResponse>(
    pagesKey,
    async (key: string) => {
      const id = key.slice("/api/zd/notebooks/".length, key.indexOf("/pages"));
      return loadPages(id, false, true, selected);
    },
    {
    refreshInterval: refreshMs,
    keepPreviousData: true,
    errorRetryCount: 0,
    onSuccess: (data) => {
      if (!selected || data.notebook_id !== selected.id) return;
      if (writing.current || queue.current.length) return;
      if (enrichingLinks.current) {
        enrichingLinks.current = false;
        return;
      }
      enrichingLinks.current = true;
      const started = writeGen.current;
      void loadPages(data.notebook_id, true)
        .then((full) => {
          if (started !== writeGen.current || writing.current || queue.current.length) {
            enrichingLinks.current = false;
            return;
          }
          void mutate(`${api.pagesKey(full.notebook_id)}?links=0`, full, { revalidate: false });
        })
        .catch(() => {
          enrichingLinks.current = false;
        });
    },
  });
  const [cached, setCached] = useState<{ id: string; hash: string; ink: PageInk } | null>(null);
  useEffect(() => {
    let stop = false;
    void restorePaper(selectedId).then((ink) => {
      if (stop || !ink) return;
      setCached({ id: selectedId, hash: ink.digest, ink });
    });
    return () => {
      stop = true;
    };
  }, [selectedId]);
  const freshPages = pagesRes.data?.notebook_id === selected?.id ? pagesRes.data?.pages : undefined;
  const heldInk = residentPaper(selectedId);
  const pages = heldInk
    ? heldInk.pageIds.map((id, index) => ({
        id,
        notebook_id: selectedId === SCRATCHPAD ? null : selectedId,
        position: String(index).padStart(10, "0"),
        ink_hash: pagesRes.data?.notebook_id === selectedId ? pagesRes.data.ink_hash : cached?.hash ?? null,
        ink_bytes: 0,
        created_at: 0,
        updated_at: 0,
        rev: pagesRes.data?.notebook_id === selectedId ? pagesRes.data.rev : 0,
        links: [],
      }))
    : freshPages ?? (cached?.id === selectedId
      ? cached.ink.pageIds.map((id, index) => ({
          id,
          notebook_id: selectedId === SCRATCHPAD ? null : selectedId,
          position: String(index).padStart(10, "0"),
          ink_hash: cached.hash,
          ink_bytes: 0,
          created_at: 0,
          updated_at: 0,
          rev: 0,
          links: [],
        }))
      : undefined);
  useEffect(() => {
    if (!selected?.id || !pagesRes.data || pagesRes.data.notebook_id === selected.id || pagesRes.isValidating) return;
    void pagesRes.mutate();
  }, [selected?.id, pagesRes.data, pagesRes.isValidating, pagesRes.mutate]);
  const paperUrl = selected
    ? `/web/notebooks/${selected.id}/ink?v=${pages?.[0]?.rev ?? selected.rev ?? ""}`
    : pages
      ? `/web/notebooks/${selectedId}/ink?v=cache`
      : null;
  const [backupReady, setBackupReady] = useState(false);
  useEffect(() => {
    const t = window.setTimeout(() => setBackupReady(true), 0);
    return () => window.clearTimeout(t);
  }, []);
  useEffect(() => {
    if (!notebooks?.length || !selected?.id || !pages) return;
    void loadLibrary(notebooks.map((notebook) => notebook.id), selected.id).catch(() => {});
  }, [notebooks, selected?.id, pages?.length, pagesRes.data?.ink_hash]);
  const backupRes = useSWR<BackupStatus>(backupReady ? api.backupStatusKey : null, fetcher, {
    refreshInterval: refreshMs,
    keepPreviousData: true,
    errorRetryCount: 0,
  });
  const writerRes = useSWR<WriterStatus>(api.writerKey, fetcher, {
    refreshInterval: refreshMs,
    keepPreviousData: true,
    errorRetryCount: 0,
  });
  const dragId = useRef<string | null>(null);
  const cloudWriter = writerRes.data?.state === "cloud_live";
  const [menu, setMenu] = useState<MenuMode | null>(null);
  const [createdId, setCreatedId] = useState<string | null>(null);

  const viewerIndex = useMemo(() => {
    if (!viewerTarget || !pages) return null;
    if (viewerTarget.kind === "index") {
      return viewerTarget.index >= 0 && viewerTarget.index < pages.length ? viewerTarget.index : null;
    }
    const i = pages.findIndex((p) => p.id === viewerTarget.pageId);
    return i >= 0 ? i : null;
  }, [viewerTarget, pages]);

  const unauthorized = [notebooksRes.error, pagesRes.error, backupRes.error].some(
    (e) => e instanceof ApiError && e.status === 401,
  );
  const openCancelled = pagesRes.error instanceof Error && pagesRes.error.message === "Notebook open cancelled";
  useEffect(() => {
    if (unauthorized) onSignedOut();
  }, [unauthorized, onSignedOut]);
  useEffect(() => {
    if (openCancelled && selected?.id && !pagesRes.isValidating) void pagesRes.mutate();
  }, [openCancelled, selected?.id, pagesRes.isValidating, pagesRes.mutate]);

  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      const target = e.target as HTMLElement | null;
      if (viewerIndex !== null || target?.closest("input, textarea, [contenteditable=true], [role=dialog]")) return;
      if (e.key === "-" || e.key === "_") setColumns(Math.min(MAX_COLUMNS, columns + 1));
      if (e.key === "=" || e.key === "+") setColumns(Math.max(MIN_COLUMNS, columns - 1));
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [columns, setColumns, viewerIndex]);

  const select = useCallback(
    (id: string) => {
      beginPaper();
      setSelectedId(id);
      setViewerTarget(null);
      void mutate(`${api.pagesKey(id)}?links=0`);
    },
    [mutate, setSelectedId],
  );

  const openAt = useCallback((index: number) => {
    setViewerTarget({ kind: "index", index });
  }, []);

  function beginWrite(): boolean {
    if (!selected) {
      toast.error("No notebook is open.");
      return false;
    }
    if (writing.current) {
      toast.error("Still saving. Try again.");
      return false;
    }
    writing.current = true;
    setWriteBusy(true);
    return true;
  }

  function endWrite() {
    writing.current = false;
    setWriteBusy(queue.current.length > 0);
    if (!queue.current.length) holdLibrary(false);
    if (queue.current.length) void drain();
  }

  async function showResident(notebookId: string, rev?: number, hash?: string) {
    const prior = pagesRes.data?.notebook_id === notebookId ? pagesRes.data : undefined;
    const log = notebookHeld(notebookId)
      ? await paperPages(notebookId).then((ink) => {
          const inkHash = hash ?? prior?.ink_hash ?? "";
          rememberPaper(notebookId, inkHash, ink);
          return {
            notebook_id: notebookId,
            rev: rev ?? prior?.rev ?? 0,
            ink_hash: inkHash,
            ink_bytes: prior?.ink_bytes ?? 0,
            pages: ink.pageIds.map((id, index) => ({
              id,
              notebook_id: notebookId === "scratchpad" ? null : notebookId,
              position: String(index).padStart(10, "0"),
              ink_hash: inkHash,
              ink_bytes: 0,
              created_at: 0,
              updated_at: 0,
              rev: rev ?? prior?.rev ?? 0,
              links: [],
            })),
          };
        })
      : await loadPages(notebookId, false, notebookId === selected?.id);
    noteLogRev(notebookId, log.rev);
    forgetNotebookPaper(notebookId);
    void mutate(`${api.pagesKey(notebookId)}?links=0`, log, { revalidate: false });
  }

  async function send(op: (typeof queue.current)[number]) {
    const writer = await fetcher<WriterStatus>(api.writerKey);
    const decision = acceptPush({
      lease: writer.state === "cloud_live" ? "cloud" : "device",
      baseRev: op.rev ?? -1,
      currentRev: op.rev ?? -1,
    });
    if (!decision.ok) throw new ApiError(409, decision.reason);
    if (!op.bytes || op.hash == null || op.rev == null) throw new ApiError(500, "Edit did not rewrite the log.");
    if (op.kind === "delete") {
      await api.commitLog(op.notebookId, op.bytes, op.hash, op.rev, op.page.id);
    } else if (op.kind === "move") {
      if (!op.dest || !op.from || op.destHash == null || op.destRev == null) throw new ApiError(500, "Move did not rewrite the destination.");
      const saved = await api.commitMove(op.from, op.to, op.bytes, op.dest, op.hash, op.rev, op.destHash, op.destRev);
      const digest = async (bytes: Uint8Array) => {
        const copy = new Uint8Array(bytes.byteLength);
        copy.set(bytes);
        return [...new Uint8Array(await crypto.subtle.digest("SHA-256", copy))].map((b) => b.toString(16).padStart(2, "0")).join("");
      };
      await showResident(op.from, saved.source_rev, await digest(op.bytes));
      await showResident(op.to, saved.dest_rev, await digest(op.dest));
    } else {
      await api.commitLog(op.notebookId, op.bytes, op.hash, op.rev);
    }
  }

  async function drain() {
    window.clearTimeout(holdDelete.current);
    if (draining.current || writing.current) return;
    draining.current = true;
    writing.current = true;
    setWriteBusy(true);
    let moved = 0;
    let movedTo: string | null = null;
    try {
      while (queue.current.length) {
        const op = queue.current[0];
        let wait = 400;
        for (;;) {
          try {
            await send(op);
            queue.current = queue.current.slice(1);
            if (op.kind === "delete") await import("@/lib/engine").then((engine) => engine.commitPendingDelete());
            if (op.kind !== "move" && "notebookId" in op) forgetNotebook(op.notebookId);
            if (op.kind === "move") {
              moved += 1;
              movedTo = op.to;
            }
            break;
          } catch (err) {
            if (err instanceof ApiError && busy(err.status) && wait <= 3200) {
              await new Promise((resolve) => setTimeout(resolve, wait));
              wait *= 2;
              continue;
            }
            const dropped = queue.current.length;
            queue.current = [];
            holdLibrary(false);
            if (op.kind === "move") {
              forgetNotebook(op.from!);
              forgetNotebook(op.to);
            } else if ("notebookId" in op) forgetNotebook(op.notebookId);
            void pagesRes.mutate();
            const message = err instanceof Error ? err.message : "Edit failed";
            toast.error(dropped > 1 ? `${message} Later edits on that notebook were undone.` : message);
            break;
          }
        }
      }
      if (moved > 0 && movedTo) void notebooksRes.mutate();
    } finally {
      writeGen.current += 1;
      draining.current = false;
      writing.current = false;
      setWriteBusy(queue.current.length > 0);
      if (!queue.current.length) holdLibrary(false);
    }
  }

  function enqueue(op: WriteOp) {
    const held = queue.current[0];
    if (held?.kind === "delete" && queue.current.length === 1 && !draining.current) {
      window.clearTimeout(holdDelete.current);
      void drain().then(() => enqueue(op));
      return;
    }
    void (async () => {
      try {
        holdLibrary(true);
        setWriteBusy(true);
        if (op.kind === "delete") {
          const now = await loadPages(op.notebookId, false, false);
          const bytes = await deletePage(op.page.id);
          queue.current = [{ ...op, bytes, hash: now.ink_hash, rev: now.rev }];
          await showResident(op.notebookId);
          toast("Deleted. Sync to apply.", {
            duration: 5000,
            action: {
              label: "Undo",
              onClick: () => {
                const held = queue.current[0];
                if (held?.kind !== "delete" || held.page.id !== op.page.id || draining.current) return;
                window.clearTimeout(holdDelete.current);
                queue.current = [];
                void undoPendingDelete().then(() => showResident(held.notebookId)).catch((err) => toast.error(err instanceof Error ? err.message : "Undo failed"));
                holdLibrary(false);
                setWriteBusy(false);
              },
            },
          });
          holdDelete.current = window.setTimeout(() => void drain(), 5000);
          return;
        }
        if (op.kind === "move") {
          const fromLog = await loadPages(op.from, false, false);
          const destLog = await loadPages(op.to, false, false);
          if (fromLog.notebook_id !== op.from) throw new Error("Move failed: the open notebook changed.");
          const moved = await movePageToNotebook(op.pageId, op.to);
          if ((await paperPages(op.from)).pageIds.includes(op.pageId)) throw new Error("Move failed: the page is still in this notebook.");
          queue.current = [{ ...op, bytes: moved.bytes, dest: moved.dest, from: fromLog.notebook_id, hash: fromLog.ink_hash, rev: fromLog.rev, destHash: destLog.ink_hash, destRev: destLog.rev }];
          await showResident(fromLog.notebook_id);
          await showResident(op.to);
          toast(`${movedPagesToast(1, notebooks?.find((n) => n.id === op.to)?.title ?? "notebook")}. Sync to apply.`);
          void drain();
          return;
        }
        const now = await loadPages(op.notebookId, false, false);
        const placed = await placePageBefore(op.pageId, op.beforeId, op.notebookId);
        queue.current = [{ ...op, bytes: placed.bytes, hash: now.ink_hash, rev: now.rev }];
        await showResident(op.notebookId);
        void drain();
      } catch (err) {
        holdLibrary(false);
        setWriteBusy(false);
        toast.error(err instanceof Error ? err.message : "Edit failed");
      }
    })();
  }

  useEffect(() => {
    const onLeave = (event: BeforeUnloadEvent) => {
      if (queue.current.length === 0) return;
      event.preventDefault();
      event.returnValue = "";
    };
    const commitHeld = () => {
      if (queue.current.length) void drain();
    };
    window.addEventListener("beforeunload", onLeave);
    window.addEventListener("pagehide", commitHeld);
    return () => {
      window.removeEventListener("beforeunload", onLeave);
      window.removeEventListener("pagehide", commitHeld);
    };
  }, []);

  function notebookWrite(run: () => Promise<void>, fail: string) {
    if (!beginWrite()) return;
    setMenu(null);
    void run()
      .then(() => notebooksRes.mutate())
      .catch((err) => toast.error(err instanceof Error ? err.message : fail))
      .finally(endWrite);
  }

  const refreshAll = useCallback(() => {
    if (writing.current) return;
    notebooksRes.mutate();
    pagesRes.mutate();
    backupRes.mutate();
    writerRes.mutate();
  }, [notebooksRes, pagesRes, backupRes, writerRes]);

  async function signOut() {
    await api.signOut().catch(() => {});
    onSignedOut();
  }

  const followLink = useCallback(
    (link: PageLink) => {
      const targetNotebook = link.other_notebook_id;
      if (selected?.id === targetNotebook && pages) {
        const i = pages.findIndex((p) => p.id === link.other_id);
        if (i >= 0) {
          setViewerTarget({ kind: "index", index: i });
          return;
        }
      }
      select(targetNotebook);
      setViewerTarget({ kind: "page", pageId: link.other_id });
    },
    [pages, select, selected?.id],
  );

  const libraryEmpty = !(pages && pages.length > 0) && notebooks !== undefined && notebooks.every((n) => n.page_count === 0);
  const refreshing = notebooksRes.isValidating || pagesRes.isValidating;

  return (
    <div className="flex h-dvh flex-col overflow-hidden bg-background">
      <NotebookNav
        notebooks={notebooks}
        loadFailed={Boolean(notebooksRes.error && !notebooks)}
        selectedId={selected?.id}
        onSignOut={canSignOut ? signOut : undefined}
        onMenu={() => setMenu({ kind: "browse" })}
      />

      <div className="flex min-h-0 flex-1 flex-col">
        <header className="flex h-11 shrink-0 items-center justify-end gap-2 border-b px-3 sm:gap-3 sm:px-4">
          <p className="mr-auto truncate text-xs text-muted-foreground">
            {writeBusy ? "Not synced" : "Saved"}
            {" · "}
            {libraryStatus(writerRes.data, backupRes.data)}
          </p>
          {writeBusy ? <Button variant="outline" size="sm" onClick={() => void drain()}>Sync</Button> : null}
          <Button
            variant="ghost"
            size="icon-sm"
            aria-label="Refresh"
            className="text-muted-foreground"
            onClick={() => refreshAll()}
          >
            <RefreshCw className={refreshing ? "animate-spin" : undefined} />
          </Button>
          <div className="flex w-36 items-center gap-2 sm:w-52" title="Page size (− / = keys)">
            <Grid2x2 className="size-4 shrink-0 text-muted-foreground" aria-hidden />
            <Slider
              aria-label="Columns"
              min={MIN_COLUMNS}
              max={MAX_COLUMNS}
              step={1}
              value={columns}
              onValueChange={(v) => setColumns(Array.isArray(v) ? v[0] : v)}
            />
            <Grid3x3 className="size-4 shrink-0 text-muted-foreground" aria-hidden />
            <span className="w-5 text-right text-xs tabular-nums text-muted-foreground">{columns}</span>
          </div>
        </header>

        <div className="flex-1 overflow-y-auto bg-muted/40 p-2 sm:p-3">
          {notebooksRes.error && !unauthorized ? (
            <LoadError error={notebooksRes.error} onRetry={() => refreshAll()} />
          ) : pagesRes.error && !unauthorized && !openCancelled ? (
            <LoadError
              error={pagesRes.error}
              onRetry={() => {
                beginPaper();
                if (paperUrl) forgetPaper(paperUrl);
                void pagesRes.mutate();
              }}
            />
          ) : !pages ? (
            <PageGridSkeleton columns={shownColumns} />
          ) : libraryEmpty ? (
            <EmptyLibrary />
          ) : pages.length === 0 ? (
            <EmptyNotebook title={selected?.title ?? "this notebook"} />
          ) : (
            <div className="grid" style={gridStyle(shownColumns)}>
              {pages.map((page, i) => (
                <PageCard
                  key={page.id}
                  page={page}
                  index={i}
                  total={pages.length}
                  compact={shownColumns >= 10}
                  inkUrl={paperUrl}
                  onOpen={openAt}
                  onMove={cloudWriter ? () => setMenu({ kind: "move", pageId: page.id }) : undefined}
                  onDelete={
                    cloudWriter
                      ? () => {
                          if (!selected) return;
                          enqueue({ kind: "delete", page, notebookId: selected.id });
                        }
                      : undefined
                  }
                  onDragPage={
                    cloudWriter
                      ? (overId) => {
                          if (!overId) {
                            window.setTimeout(() => {
                              dragId.current = null;
                            }, 0);
                            return;
                          }
                          if (!dragId.current) {
                            dragId.current = overId;
                            return;
                          }
                          if (dragId.current === overId) return;
                          const moved = dragId.current;
                          dragId.current = null;
                          if (!selected || moved === overId) return;
                          enqueue({ kind: "reorder", notebookId: selected.id, pageId: moved, beforeId: overId });
                        }
                      : undefined
                  }
                />
              ))}
            </div>
          )}
        </div>
      </div>

      <NotebookMenu
        mode={menu}
        notebooks={notebooks ?? []}
        selectedId={selected?.id}
        highlightId={createdId}
        writable={cloudWriter}
        onClose={() => {
          setMenu(null);
          setCreatedId(null);
        }}
        onMode={setMenu}
        onSelect={(id) => {
          select(id);
          setMenu(null);
          setCreatedId(null);
        }}
        onMove={(pageId, notebookId) => {
          setMenu(null);
          setCreatedId(null);
          const from = selected?.id;
          if (!from) {
            toast.error("Move failed: no notebook is open.");
            return;
          }
          if (notebookId === from) {
            toast.error("Move failed: that page is already in this notebook.");
            return;
          }
          if (notebookId === createdId) select(notebookId);
          enqueue({ kind: "move", pageId, from, to: notebookId });
        }}
        onPlace={(notebookId, parentId, beforeId) =>
          notebookWrite(async () => {
            await api.placeNotebook(notebookId, parentId, beforeId);
            toast(parentId ? "Notebook placed" : "Notebook moved to top level");
          }, "Place failed")
        }
        onCreate={(title, parentId, movePageId) => {
          if (!beginWrite()) return;
          void (async () => {
            try {
              const scratch = await paperPages(SCRATCHPAD).catch(() => null);
              const height = scratch?.sliceHeight ?? 1420;
              const log = await emptyLog(scratch?.pageWidth ?? 1264, height);
              const created = await api.createNotebook(title, parentId, log, height);
              await notebooksRes.mutate();
              toast(`Created ${created.title}`);
              setCreatedId(created.notebook_id);
              if (!movePageId) select(created.notebook_id);
            } catch (err) {
              toast.error(err instanceof Error ? err.message : "Create failed");
            } finally {
              endWrite();
            }
          })();
        }}
        onRename={(notebookId, title) =>
          notebookWrite(async () => {
            const renamed = await api.renameNotebook(notebookId, title);
            toast(`Renamed to ${renamed.title}`);
          }, "Rename failed")
        }
        onArchive={(notebookId, archived) =>
          notebookWrite(async () => {
            await api.archiveNotebook(notebookId, archived);
            if (archived && selectedId === notebookId) select(SCRATCHPAD);
            toast(archived ? "Notebook archived" : "Notebook unarchived");
          }, "Archive failed")
        }
        onDelete={(notebookId) =>
          notebookWrite(async () => {
            const doomed = await loadPages(notebookId, false, false);
            for (const page of doomed.pages) {
              const from = await loadPages(notebookId, false, false);
              const scratch = await loadPages(SCRATCHPAD, false, false);
              const moved = await movePageToNotebook(page.id, SCRATCHPAD);
              await api.commitMove(notebookId, SCRATCHPAD, moved.bytes, moved.dest, from.ink_hash, from.rev, scratch.ink_hash, scratch.rev);
              forgetNotebook(notebookId);
              forgetNotebook(SCRATCHPAD);
            }
            const left = await loadPages(notebookId, false, false);
            if (left.pages.length > 0) throw new ApiError(409, "Delete refused: pages were not returned to Scratchpad.");
            const deleted = await api.deleteNotebook(notebookId, left.ink_hash);
            if (selectedId === notebookId) select(SCRATCHPAD);
            else void pagesRes.mutate();
            toast(deleted.moved ? `Notebook deleted. ${deleted.moved} page${deleted.moved === 1 ? "" : "s"} moved to Scratchpad` : "Notebook deleted");
          }, "Delete failed")
        }
      />

      <PageViewer
        pages={pages ?? []}
        index={viewerIndex}
        notebookTitle={selected?.title ?? ""}
        inkUrl={paperUrl}
        canDraw={cloudWriter && !writeBusy && pagesRes.data?.notebook_id === selected?.id}
        onStroke={(pageId, stroke) => {
          const log = pagesRes.data;
          if (!selected || !log || log.notebook_id !== selected.id) return;
          if (!beginWrite()) return;
          void (async () => {
            try {
              const writer = await fetcher<WriterStatus>(api.writerKey);
              const decision = acceptPush({
                lease: writer.state === "cloud_live" ? "cloud" : "device",
                baseRev: log.rev,
                currentRev: log.rev,
              });
              if (!decision.ok) throw new ApiError(409, decision.reason);
              const next = await appendStroke(selected.id, pageId, crypto.randomUUID(), stroke.xy, stroke.pressure);
              const saved = await api.commitLog(selected.id, next.bytes, log.ink_hash, log.rev);
              rememberPaper(selected.id, saved.ink_hash, next.ink);
              await showResident(selected.id, saved.rev, saved.ink_hash);
            } catch (err) {
              toast.error(err instanceof Error ? err.message : "Stroke failed");
              await showResident(selected.id).catch(() => {});
            } finally {
              endWrite();
            }
          })();
        }}
        onIndexChange={(i) => setViewerTarget(i === null ? null : { kind: "index", index: i })}
        onFollowLink={followLink}
      />
    </div>
  );
}

function libraryStatus(writer: WriterStatus | undefined, backup: BackupStatus | undefined): string {
  if (!writer) return "Source of truth: none";
  const name = writer.device_label || "Boox";
  if (writer.state === "cloud_live") return "Cloud is the source of truth. Devices stay read-only until Hand back.";
  if (writer.state === "handoff_open" && writer.writer_kind === "cloud") {
    return "Hand back is open. Cloud stays the source of truth until a Boox claims.";
  }
  if (writer.state === "handoff_open") return "Hand off is open. The Boox stays the source of truth until the cloud claims.";
  if (writer.transfer_prepared) return `${name} is the source of truth. Transfer is prepared. Hand off to make the cloud the writer.`;
  if (writer.lost_device_ack) return `${name} is the source of truth. Lost-device ceremony is confirmed. Hand off when the backup is ready.`;
  if (writer.state === "live") {
    if (backup && !backup.ready_for_device_restore) return `${name} is the source of truth. Cloud backup is incomplete. Do not uninstall the Boox.`;
    return `${name} is the source of truth. Cloud is a backup.`;
  }
  return "No live writer yet.";
}

function LoadError({ error, onRetry }: { error: unknown; onRetry: () => void }) {
  return (
    <Alert variant="destructive" className="mx-auto max-w-lg bg-background">
      <AlertCircle />
      <AlertTitle>Couldn&apos;t load the library</AlertTitle>
      <AlertDescription>
        <p>{error instanceof Error ? error.message.split("\n")[0] : "Something went wrong."}</p>
        <Button variant="outline" size="sm" className="mt-2" onClick={onRetry}>
          Try again
        </Button>
      </AlertDescription>
    </Alert>
  );
}

function EmptyNotebook({ title }: { title: string }) {
  return (
    <div className="mx-auto mt-16 max-w-sm text-center">
      <div className="mx-auto mb-4 grid w-24 grid-cols-3 gap-1 opacity-40" aria-hidden>
        {Array.from({ length: 6 }, (_, i) => (
          <div key={i} className="rounded-sm border border-dashed border-foreground/40" style={{ aspectRatio: "3/4" }} />
        ))}
      </div>
      <h2 className="font-medium">No pages in {title} yet</h2>
      <p className="mt-1 text-sm text-muted-foreground">Add pages by writing in it on the Boox.</p>
    </div>
  );
}

function EmptyLibrary() {
  return (
    <div className="mx-auto mt-16 max-w-md text-center">
      <h2 className="font-medium">Nothing synced yet</h2>
      <p className="mt-1 text-sm text-muted-foreground">
        Pages show up here after the Boox syncs with this server. It syncs about every 15 minutes, and whenever the app
        goes to the background.
      </p>
    </div>
  );
}

function CenteredMessage({ title, body, onRetry }: { title: string; body: string; onRetry: () => void }) {
  return (
    <main className="flex min-h-dvh items-center justify-center p-6">
      <div className="max-w-sm text-center">
        <AlertCircle className="mx-auto mb-3 size-6 text-destructive" />
        <h1 className="font-medium">{title}</h1>
        <p className="mt-1 text-sm text-muted-foreground">{body}</p>
        <Button variant="outline" className="mt-4" onClick={onRetry}>
          Try again
        </Button>
      </div>
    </main>
  );
}

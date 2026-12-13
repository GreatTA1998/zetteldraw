"use client";

import { AlertCircle, Grid2x2, Grid3x3, Loader2, RefreshCw } from "lucide-react";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import useSWR, { useSWRConfig } from "swr";
import { NotebookMenu, type MenuMode } from "@/components/notebook-menu";
import { NotebookNav } from "@/components/notebook-nav";
import { gridStyle, PageCard, PageGridSkeleton } from "@/components/page-grid";
import { toast } from "sonner";
import { reorder } from "@/lib/reorder";
import { acceptPush } from "@/lib/engine";
import {
  applyOp,
  busy,
  movedPagesToast,
  notebookOf,
  replay,
  rollback,
  type View,
  type WriteOp,
} from "@/lib/write-queue";
import { beginPaper, expectInk, forgetPaper, loadPaper, paperGeneration, prefetchPaper } from "@/components/page-ink-canvas";
import { cancelOpen, emptyLog, rewriteLog } from "@/lib/engine";
import { loadPages } from "@/lib/pages";
import { PageViewer } from "@/components/page-viewer";
import { SignIn } from "@/components/sign-in";
import { Alert, AlertDescription, AlertTitle } from "@/components/ui/alert";
import { Button } from "@/components/ui/button";
import { Slider } from "@/components/ui/slider";
import {
  api,
  ApiError,
  fetcher,
  notebookInkUrl,
  readInk,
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
  const queue = useRef<WriteOp[]>([]);
  const synced = useRef<View>({ pages: {}, undo: null });
  const draining = useRef(false);
  const holdDelete = useRef(0);
  const refreshMs = viewerTarget !== null || writeBusy ? 0 : REFRESH_MS;
  const notebooksRes = useSWR<NotebooksResponse>(api.notebooksKey, fetcher, {
    refreshInterval: refreshMs,
    keepPreviousData: true,
    errorRetryCount: 0,
  });
  const notebooks = notebooksRes.data?.notebooks;
  const selected = notebooks?.find((n) => n.id === selectedId) ?? notebooks?.[0];
  const pagesKey = selected ? `${api.pagesKey(selected.id)}?links=0` : null;
  const enrichingLinks = useRef(false);
  const pagesRes = useSWR<PagesResponse>(
    pagesKey,
    async (key: string) => {
      const id = key.slice("/api/zd/notebooks/".length, key.indexOf("/pages"));
      const started = writeGen.current;
      const opened = paperGeneration();
      try {
        const data = await loadPages(id, false);
        return started === writeGen.current ? data : loadPages(id, false);
      } catch (err) {
        if (!(err instanceof Error) || err.message !== "Notebook open cancelled" || opened !== paperGeneration()) throw err;
        beginPaper();
        return loadPages(id, false);
      }
    },
    {
    refreshInterval: refreshMs,
    keepPreviousData: true,
    errorRetryCount: 0,
    onSuccess: (data) => {
      if (!selected || data.notebook_id !== selected.id) return;
      const inkUrl = notebookInkUrl(selected.id, data.pages[0]?.rev ?? selected.rev);
      expectInk(inkUrl, data.ink_bytes, data.ink_hash);
      prefetchPaper(inkUrl);
      if (writing.current || queue.current.length) {
        synced.current = { ...synced.current, pages: { ...synced.current.pages, [data.notebook_id]: data.pages } };
        paint();
        return;
      }
      synced.current = { pages: { ...synced.current.pages, [data.notebook_id]: data.pages }, undo: synced.current.undo };
      if (enrichingLinks.current) {
        enrichingLinks.current = false;
        return;
      }
      enrichingLinks.current = true;
      const started = writeGen.current;
      void loadPages(selected.id, true)
        .then((full) => {
          if (started !== writeGen.current || writing.current || queue.current.length) {
            enrichingLinks.current = false;
            return;
          }
          if (full.notebook_id === selected.id) void pagesRes.mutate(full, { revalidate: false });
          else enrichingLinks.current = false;
        })
        .catch(() => {
          enrichingLinks.current = false;
        });
    },
  });
  const pendingPages = writeBusy && selected ? replay(synced.current, queue.current).pages[selected.id] : undefined;
  const pages = pendingPages ?? (pagesRes.data?.notebook_id === selected?.id ? pagesRes.data?.pages : undefined);
  const paperUrl = selected ? notebookInkUrl(selected.id, pages?.[0]?.rev ?? selected.rev) : null;
  const [backupReady, setBackupReady] = useState(false);
  useEffect(() => {
    const t = window.setTimeout(() => setBackupReady(true), 0);
    return () => window.clearTimeout(t);
  }, []);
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
    if (writing.current || !selected) return false;
    writing.current = true;
    setWriteBusy(true);
    return true;
  }

  function endWrite() {
    writing.current = false;
    setWriteBusy(queue.current.length > 0);
    if (queue.current.length) void drain();
  }

  function showPages(notebookId: string, next: Page[]) {
    void mutate(`${api.pagesKey(notebookId)}?links=0`, { notebook_id: notebookId, pages: next }, { revalidate: false });
  }

  function paint() {
    const view = replay(synced.current, queue.current);
    for (const [notebookId, next] of Object.entries(view.pages)) showPages(notebookId, next);
    void notebooksRes.mutate(
      (cur) =>
        cur && {
          notebooks: cur.notebooks.map((n) => {
            const shown = view.pages[n.id];
            return shown && n.page_count >= 0 ? { ...n, page_count: shown.length } : n;
          }),
        },
      { revalidate: false },
    );
  }

  async function send(op: WriteOp) {
    const writer = await fetcher<WriterStatus>(api.writerKey);
    const notebookId =
      op.kind === "move"
        ? notebookOf(synced.current, op.pageId)
        : op.kind === "undo"
          ? synced.current.undo?.notebookId
          : op.notebookId;
    if (!notebookId) throw new ApiError(404, "That page was moved.");
    const baseRev =
      op.kind === "delete"
        ? op.page.rev
        : op.kind === "reorder"
          ? (op.pages[0]?.rev ?? -1)
          : (synced.current.pages[notebookId]?.find((page) => page.id === op.pageId)?.rev ?? -1);
    const now = await loadPages(notebookId, false, false);
    const decision = acceptPush({
      lease: writer.state === "cloud_live" ? "cloud" : "device",
      baseRev,
      currentRev: now.pages[0]?.rev ?? (baseRev < 0 ? baseRev : -2),
    });
    if (!decision.ok) throw new ApiError(409, decision.reason);
    const destNow = op.kind === "move" ? await loadPages(op.to, false, false) : undefined;
    if (op.kind === "move") {
      const destBase = synced.current.pages[op.to]?.[0]?.rev;
      const destRev = destNow?.pages[0]?.rev;
      if (destBase != null && destRev != null && destBase !== destRev) {
        throw new ApiError(409, "Stale base_rev. Reload before pushing.");
      }
    }
    const ink = (id: string, log: { rev: number; ink_bytes: number; ink_hash: string }) =>
      readInk(notebookInkUrl(id, log.rev), log.ink_bytes, log.ink_hash);
    if (op.kind === "undo") throw new ApiError(409, "Undo is only available before the delete is saved.");
    else if (op.kind === "delete") {
      const source = await ink(op.notebookId, now);
      const next = await rewriteLog(source, "delete", op.page.id, null);
      await api.commitLog(op.notebookId, next.bytes, now.ink_hash, now.rev, op.page.id);
    } else if (op.kind === "move") {
      if (destNow && notebookId !== op.to) {
        const moved = await rewriteLog(await ink(notebookId, now), "move", op.pageId, null, await ink(op.to, destNow));
        if (!moved.dest) throw new ApiError(500, "Move did not rewrite the destination.");
        await api.commitMove(notebookId, op.to, moved.bytes, moved.dest, now.ink_hash, now.rev, destNow.ink_hash, destNow.rev);
      }
    } else {
      const i = op.pages.findIndex((page) => page.id === op.pageId);
      const before = i < 0 || i === op.pages.length - 1 ? null : op.pages[i + 1]?.id ?? null;
      const next = await rewriteLog(await ink(op.notebookId, now), "reorder", op.pageId, before);
      await api.commitLog(op.notebookId, next.bytes, now.ink_hash, now.rev);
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
            synced.current = applyOp(synced.current, op);
            queue.current = queue.current.slice(1);
            paint();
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
            const kept = rollback(queue.current, 0, synced.current);
            const dropped = queue.current.length - kept.length;
            queue.current = kept;
            paint();
            const message = err instanceof Error ? err.message : "Edit failed";
            toast.error(dropped > 1 ? `${message} Later edits on that notebook were undone.` : message);
            break;
          }
        }
      }
      if (moved > 0 && movedTo) {
        void mutate((key) => typeof key === "string" && key.includes("/pages"));
        void notebooksRes.mutate();
      }
    } finally {
      writeGen.current += 1;
      draining.current = false;
      writing.current = false;
      setWriteBusy(queue.current.length > 0);
    }
  }

  function enqueue(op: WriteOp) {
    const held = queue.current.length === 1 && queue.current[0]?.kind === "delete" && !draining.current;
    if (op.kind === "undo") {
      if (!held || queue.current[0]?.kind !== "delete" || queue.current[0].page.id !== op.pageId) return;
      window.clearTimeout(holdDelete.current);
      queue.current = [];
      synced.current = { ...synced.current, undo: null };
      paint();
      setWriteBusy(false);
      return;
    }
    if (held) {
      window.clearTimeout(holdDelete.current);
      void drain().then(() => enqueue(op));
      return;
    }
    if (selected && pages && !synced.current.pages[selected.id] && queue.current.length === 0) {
      synced.current = { ...synced.current, pages: { ...synced.current.pages, [selected.id]: pages } };
    }
    queue.current = [...queue.current, op];
    setWriteBusy(true);
    paint();
    if (op.kind === "delete") {
      holdDelete.current = window.setTimeout(() => void drain(), 5000);
      return;
    }
    void drain();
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
                          toast("Deleted. Sync to apply.", {
                            duration: 5000,
                            action: {
                              label: "Undo",
                              onClick: () => enqueue({ kind: "undo", pageId: page.id }),
                            },
                          });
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
                          const next = reorder(pages, moved, overId);
                          if (!next) return;
                          if (!selected) return;
                          enqueue({ kind: "reorder", notebookId: selected.id, pageId: moved, pages: next.pages });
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
        onMove={(_pageId, notebookId) => {
          setMenu(null);
          setCreatedId(null);
          if (notebookId === createdId) select(notebookId);
          void loadPages(notebookId, false, false).then((dest) => {
            synced.current = { ...synced.current, pages: { ...synced.current.pages, [notebookId]: dest.pages } };
            enqueue({ kind: "move", pageId: _pageId, to: notebookId });
            toast(`${movedPagesToast(1, notebooks?.find((n) => n.id === notebookId)?.title ?? "notebook")}. Sync to apply.`);
          }).catch((err) => toast.error(err instanceof Error ? err.message : "Move failed"));
        }}
        onPlace={(notebookId, parentId, beforeId) =>
          notebookWrite(async () => {
            await api.placeNotebook(notebookId, parentId, beforeId);
            toast(parentId ? "Notebook placed" : "Notebook moved to top level");
          }, "Place failed")
        }
        onCreate={(title, parentId, movePageId) => {
          if (!beginWrite()) {
            toast.error("Still saving. Try again.");
            return;
          }
          void (async () => {
            try {
              const scratchMeta = await loadPages(SCRATCHPAD, false, false).catch(() => null);
              const scratchUrl = scratchMeta ? notebookInkUrl(SCRATCHPAD, scratchMeta.rev) : "";
              if (scratchMeta) expectInk(scratchUrl, scratchMeta.ink_bytes, scratchMeta.ink_hash);
              const scratch = scratchMeta ? await loadPaper(scratchUrl, paperGeneration(), false).catch(() => null) : null;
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
              const moved = await rewriteLog(
                await readInk(notebookInkUrl(notebookId, from.rev), from.ink_bytes, from.ink_hash),
                "move",
                page.id,
                null,
                await readInk(notebookInkUrl(SCRATCHPAD, scratch.rev), scratch.ink_bytes, scratch.ink_hash),
              );
              if (!moved.dest) throw new ApiError(500, "Delete did not return the page to Scratchpad.");
              await api.commitMove(notebookId, SCRATCHPAD, moved.bytes, moved.dest, from.ink_hash, from.rev, scratch.ink_hash, scratch.rev);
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

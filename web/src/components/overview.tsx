"use client";

import { AlertCircle, Grid2x2, Grid3x3, Loader2, RefreshCw } from "lucide-react";
import { useCallback, useEffect, useMemo, useRef, useState, useSyncExternalStore } from "react";
import useSWR, { useSWRConfig } from "swr";
import { NotebookMenu, type MenuMode } from "@/components/notebook-menu";
import { NotebookNav } from "@/components/notebook-nav";
import { gridStyle, PageCard, PageGridSkeleton } from "@/components/page-grid";
import { toast } from "sonner";
import { acceptPush, appendStroke, commitPendingDelete, deletePage, emptyLog, forgetNotebook, heldPaper, lastNotebook, movePageToNotebook, noteNotebookHash, notebookHash, paperPages, placePageBefore, undoPendingDelete, watchPaper } from "@/lib/engine";
import { busy, movedPagesToast, type WriteOp } from "@/lib/write-queue";
import { beginPaper, forgetNotebookPaper, forgetPaper } from "@/components/page-ink-canvas";
import { enginePages, holdLibrary, loadLibrary, loadPages, logRev, noteLogRev, readyLog } from "@/lib/pages";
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
  type PageLink,
  type WriterStatus,
} from "@/lib/api";

const MIN_COLUMNS = 2;
const MAX_COLUMNS = 16;
const REFRESH_MS = 30_000;

type NotebooksResponse = { notebooks: Notebook[] };
type Queued = WriteOp & { bytes?: Uint8Array; dest?: Uint8Array; from?: string; hash?: string; rev?: number; destHash?: string; destRev?: number };

async function sha256(bytes: Uint8Array): Promise<string> {
  const copy = new Uint8Array(bytes.byteLength);
  copy.set(bytes);
  return [...new Uint8Array(await crypto.subtle.digest("SHA-256", copy))].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function readable(err: unknown, fallback: string): string {
  const raw = err instanceof Error ? err.message : "";
  const line = raw.split("\n")[0].replace(/^Error:\s*/, "").trim();
  if (!line || /\bat\b|worker\.js|onmessage/.test(line)) return fallback;
  return line;
}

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
  const ink = useSyncExternalStore(watchPaper, heldPaper, () => null);
  const openId = ink?.notebookId || "";
  const pages = ink ? enginePages(ink) : undefined;
  if (ink && typeof document !== "undefined") {
    document.documentElement.dataset.paperDigest = ink.digest;
    document.documentElement.dataset.paperPages = String(ink.pageIds.length);
    document.documentElement.dataset.paperNotebook = openId;
  }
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
  const [viewerTarget, setViewerTarget] = useState<{ kind: "index"; index: number } | { kind: "page"; pageId: string } | null>(null);
  const writing = useRef(false);
  const [writeBusy, setWriteBusy] = useState(false);
  const [opening, setOpening] = useState(true);
  const [openError, setOpenError] = useState<unknown>(null);
  const openGen = useRef(0);
  const queue = useRef<Queued[]>([]);
  const draining = useRef(false);
  const holdDelete = useRef(0);
  const refreshMs = viewerTarget !== null || writeBusy ? 0 : REFRESH_MS;
  const notebooksRes = useSWR<NotebooksResponse>(api.notebooksKey, fetcher, {
    refreshInterval: refreshMs,
    keepPreviousData: true,
    errorRetryCount: 0,
  });
  const notebooks = notebooksRes.data?.notebooks;
  const notebooksRef = useRef(notebooks);
  notebooksRef.current = notebooks;
  const selected = notebooks?.find((n) => n.id === openId);
  const switchTo = useCallback((id: string, quiet = false) => {
    const gen = ++openGen.current;
    setOpenError(null);
    setOpening(true);
    void loadPages(id, true, true, notebooksRef.current?.find((notebook) => notebook.id === id)).catch(async (err) => {
      if (gen !== openGen.current) return;
      if (err instanceof Error && err.message === "Notebook open cancelled") return;
      await paperPages().catch(() => {});
      if (gen !== openGen.current) return;
      setOpenError(heldPaper() ? null : err);
      if (!quiet || !heldPaper()) toast.error(readable(err, "Could not open that notebook."));
    }).finally(() => {
      if (gen === openGen.current) setOpening(false);
    });
  }, []);
  useEffect(() => {
    let stop = false;
    void lastNotebook().then((id) => {
      if (!stop) switchTo(id);
    });
    return () => { stop = true; };
  }, [switchTo]);
  useEffect(() => {
    if (!notebooks?.length || !openId || notebooks.some((notebook) => notebook.id === openId)) return;
    switchTo(notebooks.find((notebook) => notebook.kind === "scratchpad")?.id ?? notebooks[0].id);
  }, [notebooks, openId, switchTo]);
  useEffect(() => {
    if (!refreshMs || !openId) return;
    const timer = window.setInterval(() => {
      if (!writing.current && !queue.current.length) switchTo(openId, true);
    }, refreshMs);
    return () => window.clearInterval(timer);
  }, [refreshMs, openId, switchTo]);
  const paperUrl = openId ? `/web/notebooks/${openId}/ink?v=${logRev(openId)}-${ink?.pageIds.length ?? 0}` : null;
  const [backupReady, setBackupReady] = useState(false);
  useEffect(() => {
    const t = window.setTimeout(() => setBackupReady(true), 0);
    return () => window.clearTimeout(t);
  }, []);
  useEffect(() => {
    if (!notebooks?.length || !openId || !pages) return;
    void loadLibrary(notebooks.map((notebook) => notebook.id), openId).catch(() => {});
  }, [notebooks, openId, pages?.length]);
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
    if (viewerTarget.kind === "index") return viewerTarget.index >= 0 && viewerTarget.index < pages.length ? viewerTarget.index : null;
    const i = pages.findIndex((p) => p.id === viewerTarget.pageId);
    return i >= 0 ? i : null;
  }, [viewerTarget, pages]);
  const unauthorized = [notebooksRes.error, openError, backupRes.error].some((e) => e instanceof ApiError && e.status === 401);
  useEffect(() => {
    if (unauthorized) onSignedOut();
  }, [unauthorized, onSignedOut]);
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
  const select = useCallback((id: string) => {
    beginPaper();
    setViewerTarget(null);
    switchTo(id);
  }, [switchTo]);
  const openAt = useCallback((index: number) => setViewerTarget({ kind: "index", index }), []);

  function beginWrite(): boolean {
    if (!heldPaper()?.notebookId) {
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

  async function refreshOpen(notebookId: string, rev?: number, hash?: string) {
    const inkNow = await paperPages();
    forgetNotebookPaper(notebookId);
    if (rev != null) noteLogRev(notebookId, rev);
    if (hash && inkNow.notebookId === notebookId) noteNotebookHash(hash);
  }

  async function send(op: Queued) {
    const writer = await fetcher<WriterStatus>(api.writerKey);
    const decision = acceptPush({
      lease: writer.state === "cloud_live" ? "cloud" : "device",
      baseRev: op.rev ?? -1,
      currentRev: op.rev ?? -1,
    });
    if (!decision.ok) throw new ApiError(409, decision.reason);
    if (!op.bytes || op.hash == null || op.rev == null) throw new ApiError(500, "Edit did not rewrite the log.");
    if (op.kind === "move") {
      if (!op.dest || !op.from || op.destHash == null || op.destRev == null) throw new ApiError(500, "Move did not rewrite the destination.");
      const saved = await api.commitMove(op.from, op.to, op.bytes, op.dest, op.hash, op.rev, op.destHash, op.destRev);
      await refreshOpen(op.from, saved.source_rev, await sha256(op.bytes));
      await refreshOpen(op.to, saved.dest_rev, await sha256(op.dest));
      return;
    }
    const saved = await api.commitLog(op.notebookId, op.bytes, op.hash, op.rev, op.kind === "delete" ? op.page.id : undefined);
    await refreshOpen(op.notebookId, saved.rev, saved.ink_hash);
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
            if (op.kind === "delete") await commitPendingDelete();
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
            noteNotebookHash("");
            if (op.kind === "move") {
              forgetNotebook(op.from!);
              forgetNotebook(op.to);
            } else if ("notebookId" in op) forgetNotebook(op.notebookId);
            switchTo(heldPaper()?.notebookId || SCRATCHPAD, true);
            const message = readable(err, "Edit failed");
            toast.error(dropped > 1 ? `${message} Later edits on that notebook were undone.` : message);
            break;
          }
        }
      }
      if (moved > 0 && movedTo) void notebooksRes.mutate();
    } finally {
      draining.current = false;
      writing.current = false;
      setWriteBusy(queue.current.length > 0);
      if (!queue.current.length) holdLibrary(false);
    }
  }

  function enqueue(op: WriteOp) {
    if (queue.current[0]?.kind === "delete" && queue.current.length === 1 && !draining.current) {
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
          await refreshOpen(op.notebookId);
          toast("Deleted. Sync to apply.", {
            duration: 5000,
            action: {
              label: "Undo",
              onClick: () => {
                const held = queue.current[0];
                if (held?.kind !== "delete" || held.page.id !== op.page.id || draining.current) return;
                window.clearTimeout(holdDelete.current);
                queue.current = [];
                void undoPendingDelete().then(() => refreshOpen(held.notebookId)).catch((err) => toast.error(readable(err, "Undo failed")));
                holdLibrary(false);
                setWriteBusy(false);
              },
            },
          });
          holdDelete.current = window.setTimeout(() => void drain(), 5000);
          return;
        }
        if (op.kind === "move") {
          const open = await paperPages();
          if (open.notebookId !== op.from) throw new Error("Move failed: the open notebook changed.");
          if (!open.pageIds.includes(op.pageId)) throw new Error("Move failed: that page is not in the open notebook.");
          const fromLog = await loadPages(op.from, false, false);
          const destLog = await readyLog(op.to);
          const moved = await movePageToNotebook(op.pageId, op.to);
          const after = await paperPages();
          if (after.notebookId !== op.from || after.pageIds.includes(op.pageId)) throw new Error("Move failed: the page is still in this notebook.");
          queue.current = [{ ...op, bytes: moved.bytes, dest: moved.dest, from: fromLog.notebook_id, hash: fromLog.ink_hash, rev: fromLog.rev, destHash: destLog.ink_hash, destRev: destLog.rev }];
          toast(`${movedPagesToast(1, notebooks?.find((n) => n.id === op.to)?.title ?? "notebook")}. Sync to apply.`);
          void drain();
          return;
        }
        const now = await loadPages(op.notebookId, false, false);
        const placed = await placePageBefore(op.pageId, op.beforeId, op.notebookId);
        queue.current = [{ ...op, bytes: placed.bytes, hash: now.ink_hash, rev: now.rev }];
        await refreshOpen(op.notebookId);
        void drain();
      } catch (err) {
        holdLibrary(false);
        setWriteBusy(false);
        noteNotebookHash("");
        toast.error(readable(err, "Edit failed"));
        const id = heldPaper()?.notebookId;
        if (id) switchTo(id, true);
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
    void run().then(() => notebooksRes.mutate()).catch((err) => toast.error(readable(err, fail))).finally(endWrite);
  }

  const refreshAll = useCallback(() => {
    if (writing.current) return;
    notebooksRes.mutate();
    const id = heldPaper()?.notebookId;
    if (id) switchTo(id);
    backupRes.mutate();
    writerRes.mutate();
  }, [notebooksRes, switchTo, backupRes, writerRes]);

  async function signOut() {
    await api.signOut().catch(() => {});
    onSignedOut();
  }

  const followLink = useCallback((link: PageLink) => {
    if (heldPaper()?.notebookId === link.other_notebook_id && pages) {
      const i = pages.findIndex((p) => p.id === link.other_id);
      if (i >= 0) {
        setViewerTarget({ kind: "index", index: i });
        return;
      }
    }
    select(link.other_notebook_id);
    setViewerTarget({ kind: "page", pageId: link.other_id });
  }, [pages, select]);

  const libraryEmpty = !(pages && pages.length > 0) && notebooks !== undefined && notebooks.every((n) => n.page_count === 0);
  const refreshing = notebooksRes.isValidating || opening;

  return (
    <div className="flex h-dvh flex-col overflow-hidden bg-background">
      <NotebookNav
        notebooks={notebooks}
        loadFailed={Boolean(notebooksRes.error && !notebooks)}
        selectedId={openId || undefined}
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
          ) : openError && !pages && !unauthorized ? (
            <LoadError
              error={openError}
              onRetry={() => {
                beginPaper();
                if (paperUrl) forgetPaper(paperUrl);
                switchTo(heldPaper()?.notebookId || SCRATCHPAD);
              }}
            />
          ) : !pages ? (
            <PageGridSkeleton columns={shownColumns} />
          ) : libraryEmpty ? (
            <EmptyLibrary />
          ) : pages.length === 0 ? (
            <EmptyNotebook title={selected?.title ?? "this notebook"} />
          ) : (
            <div key={openId} className="grid" style={gridStyle(shownColumns)}>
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
                          if (!openId) return;
                          enqueue({ kind: "delete", page, notebookId: openId });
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
                          if (!openId || moved === overId) return;
                          enqueue({ kind: "reorder", notebookId: openId, pageId: moved, beforeId: overId });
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
        selectedId={openId || undefined}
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
          const from = heldPaper()?.notebookId;
          if (!from) {
            toast.error("Move failed: no notebook is open.");
            return;
          }
          if (notebookId === from) {
            toast.error("Move failed: that page is already in this notebook.");
            return;
          }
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
              const scratch = await paperPages().catch(() => null);
              const height = scratch?.sliceHeight ?? 1420;
              const log = await emptyLog(scratch?.pageWidth ?? 1264, height);
              const created = await api.createNotebook(title, parentId, log, height);
              await notebooksRes.mutate();
              toast(`Created ${created.title}`);
              setCreatedId(created.notebook_id);
              if (!movePageId) select(created.notebook_id);
            } catch (err) {
              toast.error(readable(err, "Create failed"));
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
            if (archived && openId === notebookId) select(SCRATCHPAD);
            toast(archived ? "Notebook archived" : "Notebook unarchived");
          }, "Archive failed")
        }
        onDelete={(notebookId) =>
          notebookWrite(async () => {
            const doomed = await loadPages(notebookId, false, false);
            let dest = await readyLog(SCRATCHPAD);
            let hash = doomed.ink_hash;
            let rev = doomed.rev;
            for (const page of doomed.pages) {
              const moved = await movePageToNotebook(page.id, SCRATCHPAD);
              const saved = await api.commitMove(notebookId, SCRATCHPAD, moved.bytes, moved.dest, hash, rev, dest.ink_hash, dest.rev);
              hash = await sha256(moved.bytes);
              rev = saved.source_rev;
              dest = { ...dest, ink_hash: await sha256(moved.dest), rev: saved.dest_rev };
              forgetNotebook(notebookId);
              forgetNotebook(SCRATCHPAD);
            }
            const left = await paperPages();
            if (left.notebookId !== notebookId || left.pageIds.length > 0) throw new ApiError(409, "Delete refused: pages were not returned to Scratchpad.");
            const deleted = await api.deleteNotebook(notebookId, hash);
            noteLogRev(SCRATCHPAD, dest.rev);
            select(SCRATCHPAD);
            toast(deleted.moved ? `Notebook deleted. ${deleted.moved} page${deleted.moved === 1 ? "" : "s"} moved to Scratchpad` : "Notebook deleted");
          }, "Delete failed")
        }
      />

      <PageViewer
        pages={pages ?? []}
        index={viewerIndex}
        notebookTitle={selected?.title ?? ""}
        inkUrl={paperUrl}
        canDraw={cloudWriter && !writeBusy && !!openId}
        onStroke={(pageId, stroke) => {
          const notebookId = heldPaper()?.notebookId;
          if (!notebookId) return;
          if (!beginWrite()) return;
          const baseRev = logRev(notebookId);
          const baseHash = notebookHash();
          void (async () => {
            try {
              const writer = await fetcher<WriterStatus>(api.writerKey);
              const decision = acceptPush({
                lease: writer.state === "cloud_live" ? "cloud" : "device",
                baseRev,
                currentRev: baseRev,
              });
              if (!decision.ok) throw new ApiError(409, decision.reason);
              const next = await appendStroke(notebookId, pageId, crypto.randomUUID(), stroke.xy, stroke.pressure);
              const saved = await api.commitLog(notebookId, next.bytes, baseHash, baseRev);
              await refreshOpen(notebookId, saved.rev, saved.ink_hash);
            } catch (err) {
              toast.error(readable(err, "Stroke failed"));
              await paperPages().catch(() => {});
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
        <p>{readable(error, "Something went wrong.")}</p>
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

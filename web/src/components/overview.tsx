"use client";

import { AlertCircle, Grid2x2, Grid3x3, Loader2, RefreshCw } from "lucide-react";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import useSWR from "swr";
import { NotebookNav } from "@/components/notebook-nav";
import { gridStyle, PageCard, PageGridSkeleton } from "@/components/page-grid";
import { toast } from "sonner";
import { reorder } from "@/lib/reorder";
import { prefetchPaper } from "@/components/page-ink-canvas";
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
type PagesResponse = { notebook_id: string; pages: Page[] };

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
  /** Open by index in the current notebook, or by page id while a notebook switch settles. */
  const [viewerTarget, setViewerTarget] = useState<
    { kind: "index"; index: number } | { kind: "page"; pageId: string } | null
  >(null);

  const notebooksRes = useSWR<NotebooksResponse>(api.notebooksKey, fetcher, {
    refreshInterval: viewerTarget !== null ? 0 : REFRESH_MS,
    keepPreviousData: true,
    errorRetryCount: 1,
  });
  const notebooks = notebooksRes.data?.notebooks;
  const selected = notebooks?.find((n) => n.id === selectedId) ?? notebooks?.[0];
  const pagesKey = selected ? `${api.pagesKey(selected.id)}?links=0` : null;
  const enrichingLinks = useRef(false);
  const pagesRes = useSWR<PagesResponse>(pagesKey, fetcher, {
    refreshInterval: viewerTarget !== null ? 0 : REFRESH_MS,
    keepPreviousData: true,
    errorRetryCount: 1,
    onSuccess: (data) => {
      if (!selected || data.notebook_id !== selected.id) return;
      prefetchPaper(`/api/zd/notebooks/${selected.id}/ink`);
      if (enrichingLinks.current) {
        enrichingLinks.current = false;
        return;
      }
      enrichingLinks.current = true;
      void fetcher<PagesResponse>(api.pagesKey(selected.id))
        .then((full) => {
          if (full.notebook_id === selected.id) void pagesRes.mutate(full, { revalidate: false });
          else enrichingLinks.current = false;
        })
        .catch(() => {
          enrichingLinks.current = false;
        });
    },
  });
  const pages = pagesRes.data?.notebook_id === selected?.id ? pagesRes.data?.pages : undefined;
  const [backupReady, setBackupReady] = useState(false);
  useEffect(() => {
    const t = window.setTimeout(() => setBackupReady(true), 0);
    return () => window.clearTimeout(t);
  }, []);
  const backupRes = useSWR<BackupStatus>(backupReady ? api.backupStatusKey : null, fetcher, {
    refreshInterval: viewerTarget !== null ? 0 : REFRESH_MS,
    keepPreviousData: true,
    errorRetryCount: 1,
  });
  const writerRes = useSWR<WriterStatus>(api.writerKey, fetcher, {
    refreshInterval: viewerTarget !== null ? 0 : REFRESH_MS,
    keepPreviousData: true,
    errorRetryCount: 1,
  });
  const dragId = useRef<string | null>(null);
  const cloudWriter = writerRes.data?.state === "cloud_live";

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

  const select = useCallback(
    (id: string) => {
      setSelectedId(id);
      setViewerTarget(null);
    },
    [setSelectedId],
  );

  const openAt = useCallback((index: number) => {
    setViewerTarget({ kind: "index", index });
  }, []);

  const refreshAll = useCallback(() => {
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
      setSelectedId(targetNotebook);
      setViewerTarget({ kind: "page", pageId: link.other_id });
    },
    [pages, selected?.id, setSelectedId],
  );

  const libraryEmpty = notebooks !== undefined && notebooks.every((n) => n.page_count === 0);
  const refreshing = notebooksRes.isValidating || pagesRes.isValidating;

  return (
    <div className="flex h-dvh flex-col overflow-hidden bg-background">
      <NotebookNav
        notebooks={notebooks}
        loadFailed={Boolean(notebooksRes.error && !notebooks)}
        selectedId={selected?.id}
        onSelect={select}
        onSignOut={canSignOut ? signOut : undefined}
      />

      <div className="flex min-h-0 flex-1 flex-col">
        <header className="flex h-11 shrink-0 items-center justify-end gap-2 border-b px-3 sm:gap-3 sm:px-4">
          <p className="mr-auto truncate text-xs text-muted-foreground">
            {cloudWriter || (writerRes.data?.state === "handoff_open" && writerRes.data.writer_kind === "cloud")
              ? "Source of truth: Cloud"
              : writerRes.data?.state === "live"
                ? `Source of truth: ${writerRes.data.device_label || "Boox"}`
                : writerRes.data?.state === "handoff_open"
                  ? "Source of truth: Hand off open"
                  : "Source of truth: none"}
          </p>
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
          {backupRes.data ? (
            <Alert
              variant={backupRes.data.ready_for_device_restore ? "default" : "destructive"}
              className="mb-3"
            >
              <AlertCircle />
              <AlertTitle>
                {backupRes.data.ready_for_device_restore
                  ? "Cloud backup ready for a fresh device restore"
                  : "Cloud backup incomplete — do not uninstall the Boox"}
              </AlertTitle>
              <AlertDescription>
                {backupRes.data.note}{" "}
                {backupRes.data.logs_with_ink} notebook log(s),{" "}
                {backupRes.data.boards_with_ink} uncovered page blob(s)
                {backupRes.data.missing.length > 0
                  ? `; ${backupRes.data.missing.length} missing from storage.`
                  : "."}{" "}
                Restore contract: cloud seeds the new Boox once, then that device is the live
                source of truth (offline drawing wins). Seeing page titles alone is not enough
                for a Play cutover.
              </AlertDescription>
            </Alert>
          ) : null}
          {notebooksRes.error && !unauthorized ? (
            <LoadError error={notebooksRes.error} onRetry={() => refreshAll()} />
          ) : pagesRes.error && !unauthorized ? (
            <LoadError error={pagesRes.error} onRetry={() => pagesRes.mutate()} />
          ) : !pages ? (
            <PageGridSkeleton columns={columns} />
          ) : libraryEmpty ? (
            <EmptyLibrary />
          ) : pages.length === 0 ? (
            <EmptyNotebook title={selected?.title ?? "this notebook"} />
          ) : (
            <div className="grid" style={gridStyle(columns)}>
              {pages.map((page, i) => (
                <PageCard
                  key={page.id}
                  page={page}
                  index={i}
                  total={pages.length}
                  compact={columns >= 10}
                  inkUrl={selected ? `/api/zd/notebooks/${selected.id}/ink` : null}
                  onOpen={openAt}
                  onDelete={
                    cloudWriter
                      ? () => {
                          void api
                            .deletePage(page.id)
                            .then(() => {
                              pagesRes.mutate();
                              notebooksRes.mutate();
                              writerRes.mutate();
                              toast("Page deleted", {
                                duration: 5000,
                                action: {
                                  label: "Undo",
                                  onClick: () => {
                                    void api.undoDeletePage(page.id).then(() => pagesRes.mutate());
                                  },
                                },
                              });
                            })
                            .catch((err) => toast.error(err instanceof Error ? err.message : "Delete failed"));
                        }
                      : undefined
                  }
                  onDragPage={
                    cloudWriter
                      ? (overId) => {
                          if (!overId) {
                            dragId.current = null;
                            return;
                          }
                          if (!dragId.current) {
                            dragId.current = overId;
                            return;
                          }
                          const moved = dragId.current;
                          dragId.current = null;
                          const next = reorder(pages, moved, overId);
                          if (!next) return;
                          void api.reorderPage(moved, next.afterId).then(() => pagesRes.mutate()).catch((err) => {
                            toast.error(err instanceof Error ? err.message : "Reorder failed");
                          });
                        }
                      : undefined
                  }
                />
              ))}
            </div>
          )}
        </div>
      </div>

      <PageViewer
        pages={pages ?? []}
        index={viewerIndex}
        notebookTitle={selected?.title ?? ""}
        inkUrl={selected ? `/api/zd/notebooks/${selected.id}/ink` : null}
        onIndexChange={(i) => setViewerTarget(i === null ? null : { kind: "index", index: i })}
        onFollowLink={followLink}
      />
    </div>
  );
}

function LoadError({ error, onRetry }: { error: unknown; onRetry: () => void }) {
  return (
    <Alert variant="destructive" className="mx-auto max-w-lg bg-background">
      <AlertCircle />
      <AlertTitle>Couldn&apos;t load the library</AlertTitle>
      <AlertDescription>
        <p>{error instanceof ApiError ? error.message : "Something went wrong."}</p>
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
      <p className="mt-1 text-sm text-muted-foreground">Write in it on the Boox — this site is read-only.</p>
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

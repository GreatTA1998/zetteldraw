"use client";

import { AlertCircle, Grid2x2, Grid3x3, Loader2, Plus, RefreshCw } from "lucide-react";
import { useCallback, useEffect, useRef, useState, useSyncExternalStore } from "react";
import useSWR from "swr";
import { toast } from "sonner";
import { HandOffDialog } from "@/components/hand-off-dialog";
import { NotebookMenu, type MenuMode } from "@/components/notebook-menu";
import { NotebookNav } from "@/components/notebook-nav";
import { gridStyle, PageCard, PageGridSkeleton } from "@/components/page-grid";
import { PageViewer } from "@/components/page-viewer";
import { SignIn } from "@/components/sign-in";
import { Button } from "@/components/ui/button";
import * as engine from "@/engine";
import { SCRATCHPAD, type EngineStatus, type Notebook, type PageLink, type WriterStatus } from "@/engine";
import { api, ApiError, fetcher } from "@/lib/api";

const MIN_COLUMNS = 2;
const MAX_COLUMNS = 16;
const HELD = "zd.cloud-held";

/** One readable sentence; never a stack trace or an HTML error page. */
function readable(err: unknown): string {
  const line = (err instanceof Error ? err.message : String(err ?? "")).split("\n")[0].replace(/^Error:\s*/, "").trim();
  return !line || line.length > 200 || /<[a-z!]|\bat\s+\S+\.\w+\(/i.test(line) ? "Something went wrong. Try again." : line;
}

function usePersistent<T>(key: string, initial: T): [T, (v: T) => void] {
  const [value, setValue] = useState<T>(() => {
    try {
      const raw = typeof window === "undefined" ? null : window.localStorage.getItem(key);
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
  const session = useSWR<{ authenticated: boolean; shared?: boolean; google?: boolean }>("/api/session", fetcher, {
    revalidateOnFocus: false,
  });
  if (session.error) {
    return (
      <Centered
        title="Can't reach the zetteldraw server"
        body={session.error instanceof ApiError ? session.error.message : "Something went wrong."}
        action={["Try again", () => session.mutate()]}
      />
    );
  }
  if (!session.data) return <Centered title="Loading zetteldraw…" spinner />;
  if (session.data.shared && !session.data.authenticated) {
    return (
      <Centered
        title="The library is unavailable"
        body="The sync server rejected this site's device token (ZD_DEVICE_TOKEN)."
        action={["Try again", () => session.mutate()]}
      />
    );
  }
  if (!session.data.authenticated) {
    return (
      <SignIn
        googleClientId={googleClientId}
        onSignedIn={() => session.mutate({ authenticated: true, google: !!googleClientId }, { revalidate: false })}
      />
    );
  }
  return <Library canSignOut={!session.data.shared} onSignedOut={() => session.mutate({ authenticated: false }, { revalidate: false })} />;
}

function Library({ onSignedOut, canSignOut }: { onSignedOut: () => void; canSignOut: boolean }) {
  const mode = useSyncExternalStore(engine.watchEngine, engine.engineMode, () => "starting" as const);
  const status = useSyncExternalStore(engine.watchEngine, engine.engineStatus, () => null);
  const ink = useSyncExternalStore(engine.watchEngine, engine.heldPaper, () => null);
  useEffect(() => engine.startEngine(), []);
  const ready = mode === "editing" && status !== null;
  const loaded = ready && status.lastSyncedAt > 0;
  const writer = useSWR<WriterStatus>(ready ? "/web/writer" : null, engine.writerStatus, { refreshInterval: 30_000 });
  const cloud = writer.data?.state === "cloud_live";
  const otherBrowser = cloud && !!writer.data?.cloud_device_id && writer.data.cloud_device_id !== status?.deviceId;
  const writable = cloud && !!writer.data?.cloud_seat_held && writer.data.cloud_device_id === status?.deviceId;
  const [takeover, setTakeover] = useState(false);
  const resumed = useRef(false);

  const [notebooks, setNotebooks] = useState<Notebook[]>();
  const [openId, setOpenId] = usePersistent("zd.open", SCRATCHPAD);
  const [viewer, setViewer] = useState<string | null>(null);
  const [menu, setMenu] = useState<MenuMode | null>(null);
  const [createdId, setCreatedId] = useState<string | null>(null);
  const [columns, setColumns] = usePersistent("zd.columns", 8);
  const [narrow, setNarrow] = useState(false);
  const shownColumns = narrow ? Math.min(columns, 2) : columns;
  const dragId = useRef<string | null>(null);

  const reload = useCallback(() => engine.library().then(setNotebooks, (err) => toast.error(readable(err))), []);
  const open = useCallback(
    (id: string, page: string | null = null) => {
      setOpenId(id);
      setViewer(page);
    },
    [setOpenId],
  );
  useEffect(() => {
    if (loaded) void reload();
  }, [loaded, reload]);
  // Also after each boot: Hand off and Refresh copy restart the engine from a fresh restore.
  useEffect(() => {
    if (!loaded) return;
    engine.openNotebook(openId).catch((err) => {
      toast.error(readable(err));
      setOpenId(SCRATCHPAD);
    });
  }, [loaded, openId, setOpenId]);

  useEffect(() => {
    const id = status?.deviceId;
    if (!id) return;
    if (writable) sessionStorage.setItem(HELD, id);
    else if (otherBrowser) sessionStorage.removeItem(HELD);
  }, [writable, otherBrowser, status?.deviceId]);
  useEffect(() => {
    const id = status?.deviceId;
    const data = writer.data;
    if (!loaded || !id || !data || data.state !== "cloud_live" || status?.restoring || resumed.current) return;
    if (sessionStorage.getItem(HELD) !== id) return;
    if (data.cloud_device_id && data.cloud_device_id !== id) return;
    if (data.cloud_seat_held && data.cloud_device_id === id) return;
    resumed.current = true;
    void engine.resumeHere().then(() => writer.mutate(), (err) => toast.error(readable(err)));
  }, [loaded, status?.deviceId, status?.restoring, writer, writer.data]);
  useEffect(() => {
    const mq = window.matchMedia("(max-width: 639px)");
    const sync = () => setNarrow(mq.matches);
    sync();
    mq.addEventListener("change", sync);
    return () => mq.removeEventListener("change", sync);
  }, []);
  useEffect(() => {
    const onKey = (e: KeyboardEvent) => {
      if (viewer !== null || (e.target as HTMLElement | null)?.closest("input, textarea, [contenteditable=true], [role=dialog]")) return;
      if (e.key === "-" || e.key === "_") setColumns(Math.min(MAX_COLUMNS, columns + 1));
      if (e.key === "=" || e.key === "+") setColumns(Math.max(MIN_COLUMNS, columns - 1));
    };
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [columns, setColumns, viewer]);

  /** Every change is in browser storage and the sync outbox when the engine resolves. */
  async function write(run: () => Promise<unknown>, done?: string): Promise<boolean> {
    try {
      await run();
      if (done) toast(done);
      return true;
    } catch (err) {
      toast.error(readable(err));
      return false;
    }
  }
  const notebookWrite = (run: () => Promise<unknown>, done: string) => {
    setMenu(null);
    void write(async () => (await run(), await reload()), done);
  };
  const titleOf = (id: string) => notebooks?.find((n) => n.id === id)?.title ?? "that notebook";

  const deletePage = useCallback((pageId: string) => {
    void write(async () => {
      await engine.deletePage(pageId);
      toast("Page deleted", {
        duration: 5000,
        action: { label: "Undo", onClick: () => void write(engine.undoDelete) },
        onAutoClose: () => void engine.commitDelete().catch((err) => toast.error(readable(err))),
      });
    });
  }, []);
  const movePage = useCallback((pageId: string) => setMenu({ kind: "move", pageId }), []);
  const dragPage = useCallback(
    (overId: string) => {
      if (!overId || !dragId.current) {
        dragId.current = overId || null;
        return;
      }
      const moved = dragId.current;
      dragId.current = null;
      if (moved !== overId) void write(() => engine.placePage(moved, overId));
    },
    [],
  );
  const followLink = useCallback(
    (link: PageLink) => (link.other_notebook_id === openId ? setViewer(link.other_id) : open(link.other_notebook_id, link.other_id)),
    [open, openId],
  );

  if (mode === "elsewhere") {
    return (
      <Centered
        title="zetteldraw is open in another tab"
        body="One tab edits at a time so your notebooks stay consistent."
        action={["Use this tab instead", () => engine.startEngine(true)]}
      />
    );
  }
  if (mode === "failed") {
    return <Centered title="The notebook engine didn't start" body={readable(engine.engineFailure())} action={["Reload", () => location.reload()]} />;
  }

  const shown = ink && ink.notebookId === openId ? ink : null;
  const viewerIndex = shown && viewer ? shown.pageIds.indexOf(viewer) : -1;
  return (
    <div className="flex h-dvh flex-col overflow-hidden bg-background">
      <NotebookNav
        notebooks={notebooks}
        selectedId={openId}
        deviceId={status?.deviceId ?? null}
        onSignOut={canSignOut ? () => void api.signOut().finally(onSignedOut) : undefined}
        onMenu={() => setMenu({ kind: "browse" })}
      />
      <div className="flex min-h-0 flex-1 flex-col">
        <header className="flex h-11 shrink-0 items-center justify-end gap-2 border-b px-3 sm:gap-3 sm:px-4">
          <p className="mr-auto truncate text-xs text-muted-foreground" title={status?.syncError ?? undefined}>
            {statusLine(status, writer.data, writable)}
          </p>
          {loaded && cloud && !writable ? (
            <Button variant="outline" size="sm" onClick={() => setTakeover(true)}>
              Edit in this browser
            </Button>
          ) : null}
          {loaded && !writable ? (
            <Button variant="outline" size="sm" onClick={() => void write(engine.refreshCopy)}>
              Refresh copy
            </Button>
          ) : null}
          {writable && shown ? (
            <Button variant="outline" size="sm" onClick={() => void write(async () => setViewer((await engine.addPage()).pageIds.at(-1) ?? null))}>
              <Plus /> Page
            </Button>
          ) : null}
          <Button variant="ghost" size="icon-sm" aria-label="Sync now" className="text-muted-foreground" onClick={() => void write(engine.syncNow)}>
            <RefreshCw className={status?.syncing ? "animate-spin" : undefined} />
          </Button>
          <div className="flex w-36 items-center gap-2 sm:w-52" title="Page size (− / = keys)">
            <Grid2x2 className="size-4 shrink-0 text-muted-foreground" aria-hidden />
            <input
              aria-label="Columns"
              type="range"
              min={MIN_COLUMNS}
              max={MAX_COLUMNS}
              step={1}
              value={columns}
              onChange={(e) => setColumns(Number(e.target.value))}
              className="h-1 w-full cursor-pointer accent-foreground"
            />
            <Grid3x3 className="size-4 shrink-0 text-muted-foreground" aria-hidden />
            <span className="w-5 text-right text-xs tabular-nums text-muted-foreground">{columns}</span>
          </div>
        </header>

        <div className="flex-1 overflow-y-auto bg-muted/40 p-2 sm:p-3">
          {ready && !loaded ? (
            <FirstCopy status={status} />
          ) : !shown ? (
            <PageGridSkeleton columns={shownColumns} />
          ) : (
            <div className="grid" style={gridStyle(shownColumns)}>
              {shown.pageIds.map((pageId, i) => (
                <PageCard
                  key={pageId}
                  ink={shown}
                  pageId={pageId}
                  index={i}
                  compact={shownColumns >= 10}
                  onOpen={(index) => setViewer(shown.pageIds[index])}
                  onMove={writable ? movePage : undefined}
                  onDelete={writable ? deletePage : undefined}
                  onDragPage={writable ? dragPage : undefined}
                />
              ))}
            </div>
          )}
        </div>
      </div>

      <NotebookMenu
        key={menu?.kind ?? "closed"}
        mode={menu}
        notebooks={notebooks ?? []}
        selectedId={openId}
        highlightId={createdId}
        writable={writable}
        onClose={() => (setMenu(null), setCreatedId(null))}
        onMode={setMenu}
        onSelect={(id) => {
          setMenu(null);
          setCreatedId(null);
          open(id);
        }}
        onMove={(pageId, notebookId) => {
          setMenu(null);
          setCreatedId(null);
          void write(() => engine.movePage(pageId, notebookId), `Page moved to ${titleOf(notebookId)}`);
        }}
        onPlace={(notebookId, parentId, beforeId) =>
          notebookWrite(() => engine.placeNotebook(notebookId, parentId, beforeId), parentId ? "Notebook placed" : "Notebook moved to top level")
        }
        onCreate={(title, parentId, movePageId) =>
          void write(async () => {
            const id = await engine.createNotebook(title, parentId);
            await reload();
            setCreatedId(id);
            if (!movePageId) {
              setMenu(null);
              open(id);
            }
          }, `Created ${title.trim()}`)
        }
        onRename={(notebookId, title) => notebookWrite(() => engine.renameNotebook(notebookId, title), `Renamed to ${title.trim()}`)}
        onArchive={(notebookId, archived) =>
          notebookWrite(async () => {
            await engine.archiveNotebook(notebookId, archived);
            if (archived && notebookId === openId) open(SCRATCHPAD);
          }, archived ? "Notebook archived" : "Notebook unarchived")
        }
        onDelete={(notebookId) =>
          notebookWrite(async () => {
            await engine.deleteNotebook(notebookId);
            await engine.openNotebook(SCRATCHPAD);
            open(SCRATCHPAD);
          }, "Notebook deleted. Its pages are in Scratchpad.")
        }
      />

      <HandOffDialog open={takeover} onOpenChange={setTakeover} deviceId={status?.deviceId ?? null} />
      <PageViewer
        ink={shown}
        index={viewerIndex >= 0 ? viewerIndex : null}
        notebookTitle={titleOf(openId)}
        canDraw={writable}
        onStroke={(pageId, stroke) => void write(() => engine.appendStroke(pageId, stroke.xy, stroke.pressure))}
        onIndexChange={(i) => setViewer(i === null || !shown ? null : shown.pageIds[i])}
        onFollowLink={followLink}
      />
    </div>
  );
}

function statusLine(status: EngineStatus | null, writer: WriterStatus | undefined, writable: boolean): string {
  if (!status) return "Starting…";
  if (!writable) {
    if (writer?.state === "cloud_live") {
      if (!writer.cloud_device_id) return "Read-only copy. No browser is editing.";
      return writer.cloud_seat_held ? "Read-only copy. Another browser is the writer." : "Read-only copy. That browser stopped.";
    }
    return writer?.state === "live" ? `Read-only copy. ${writer.device_label || "Your Boox"} is the writer.` : "Read-only copy.";
  }
  if (status.syncError) return `Saved in this browser. Not synced: ${readable(status.syncError)}`;
  return status.outbox ? "Saved in this browser. Syncing…" : "Saved and synced";
}

function FirstCopy({ status }: { status: EngineStatus }) {
  return (
    <div className="mx-auto mt-16 max-w-sm text-center">
      {status.syncError ? <AlertCircle className="mx-auto mb-3 size-5 text-destructive" /> : <Loader2 className="mx-auto mb-3 size-5 animate-spin" />}
      <h2 className="font-medium">{status.syncError ? "Couldn't download your library" : "Downloading your library to this browser…"}</h2>
      <p className="mt-1 text-sm text-muted-foreground">
        {status.syncError ? readable(status.syncError) : "It stays here, so later visits open instantly and work offline."}
      </p>
      {status.syncError ? (
        <Button variant="outline" size="sm" className="mt-3" onClick={() => void engine.syncNow().catch(() => {})}>
          Try again
        </Button>
      ) : null}
    </div>
  );
}

function Centered({ title, body, spinner, action }: { title: string; body?: string; spinner?: boolean; action?: [string, () => void] }) {
  return (
    <main className="flex min-h-dvh items-center justify-center p-6">
      <div className="max-w-sm text-center">
        {spinner ? <Loader2 className="mx-auto mb-3 size-5 animate-spin" /> : <AlertCircle className="mx-auto mb-3 size-6 text-destructive" />}
        <h1 className="font-medium">{title}</h1>
        {body ? <p className="mt-1 text-sm text-muted-foreground">{body}</p> : null}
        {action ? (
          <Button variant="outline" className="mt-4" onClick={action[1]}>
            {action[0]}
          </Button>
        ) : null}
      </div>
    </main>
  );
}

package com.zetteldraw.web;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.Board;
import com.zetteldraw.penpoc.InkRenderer;
import com.zetteldraw.penpoc.WebPaint;
import com.zetteldraw.penpoc.data.BoardRepository;
import com.zetteldraw.penpoc.data.InkFileStore;
import com.zetteldraw.penpoc.data.InkMirror;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;
import com.zetteldraw.penpoc.sync.SyncClient;
import com.zetteldraw.penpoc.sync.SyncConfig;
import com.zetteldraw.penpoc.sync.SyncEngine;

import java.io.File;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import org.json.JSONArray;
import org.json.JSONObject;
import org.teavm.jso.JSExport;
import org.teavm.jso.core.JSPromise;
import org.teavm.jso.core.JSString;
import org.teavm.jso.typedarrays.Float32Array;
import org.teavm.jso.typedarrays.Int32Array;
import org.teavm.runtime.fs.VirtualFileSystemProvider;

/**
 * The web's only way into notebook state: Boox's RoomBoardRepository and
 * SyncEngine over browser storage. Every write returns after Boox flushed it
 * to the log and the outbox; open notebooks are a cache of those files and
 * {@link #fit} drops the least recently used ones past the byte budget.
 */
public final class Engine {
    private static final String SCRATCHPAD = "scratchpad";
    private static final Map<String, Boolean> resident = new LinkedHashMap<>(16, 0.75f, true);
    private static RoomBoardRepository repo;
    private static SyncEngine sync;
    private static InkFileStore ink;
    private static long budget;
    private static int pageHeight;
    private static String open;
    private static WebPaint paint;

    private Engine() {
    }

    public static void main(String[] args) {
    }

    @JSExport
    public static JSPromise<JSString> boot(String origin, String deviceId, double budgetBytes, int height) {
        return run(() -> {
            VirtualFileSystemProvider.setInstance(new OpfsFileSystem());
            URL.setURLStreamHandlerFactory(protocol -> new URLStreamHandler() {
                @Override
                protected URLConnection openConnection(URL url) {
                    return new XhrConnection(url);
                }
            });
            File root = new File("/zd");
            root.mkdirs();
            ink = new InkFileStore(new File(root, "ink"));
            repo = new RoomBoardRepository(new WebDatabase(new File(root, "rows.bin")), ink, InkMirror.NONE,
                    Runnable::run, Runnable::run, System::currentTimeMillis);
            // Google mode: the bearer is a placeholder; the session cookie authenticates.
            SyncConfig config = new SyncConfig(origin, "", "browser-session", "", "", true, deviceId);
            sync = new SyncEngine(repo, new SyncClient(config, ZettelDatabase.SCHEMA_VERSION), config,
                    System::currentTimeMillis);
            // A call can create only the files storage.ts opened before it, so one pass applies one pull page.
            sync.setPullPagesPerRun(1);
            budget = (long) budgetBytes;
            pageHeight = height;
            return status();
        });
    }

    @JSExport
    public static JSPromise<JSString> library() {
        return run(() -> {
            JSONArray rows = new JSONArray();
            rows.put(new JSONObject().put("id", SCRATCHPAD).put("title", "Scratchpad").put("kind", "scratchpad"));
            for (BoardRepository.NotebookInfo nb : repo.notebooks()) {
                rows.put(new JSONObject().put("id", nb.id()).put("title", nb.title()).put("kind", "notebook")
                        .put("parent_id", nb.parentId() == null ? JSONObject.NULL : nb.parentId())
                        .put("archived", nb.archived())
                        .put("ink_bytes", ink.logFile(NotebookPaper.sheetId(nb.id())).length()));
            }
            return status().put("notebooks", rows);
        });
    }

    @JSExport
    public static JSPromise<JSString> open(String notebookId) {
        return run(() -> {
            String nb = boox(notebookId);
            if (!repo.ensureSheet(nb, NotebookPaper.PAGE_WIDTH, pageHeight)) {
                throw new IllegalStateException("That notebook could not be opened from browser storage.");
            }
            if (repo.pages(nb).isEmpty()) {
                repo.ensureFirstPage(nb);
            }
            open = notebookId;
            return pages();
        });
    }

    @JSExport
    public static JSPromise<JSString> stroke(String pageId, String strokeId, Float32Array xy, Float32Array pressure) {
        return run(() -> {
            Board page = page(pageId);
            float[] at = xy.copyToJavaArray();
            float[] p = pressure.copyToJavaArray();
            ArrayList<TouchPoint> points = new ArrayList<>(p.length);
            long now = System.currentTimeMillis();
            for (int i = 0; i < p.length; i++) {
                points.add(new TouchPoint(at[i * 2], at[i * 2 + 1], p[i], p[i], 0, 0, now + i));
            }
            page.paper().appendStroke(InkRenderer.strokeFrom(strokeId, points));
            saved(repo.flushInk(page));
            return pages();
        });
    }

    @JSExport
    public static JSPromise<JSString> createPage() {
        return run(() -> {
            Board page = repo.createPage(boox(open));
            if (page == null) throw new IllegalStateException("Could not add a page.");
            saved(repo.flushInk(page));
            return pages();
        });
    }

    @JSExport
    public static JSPromise<JSString> movePage(String pageId, String destId) {
        return run(() -> {
            saved(repo.movePageToNotebook(pageId, boox(destId)));
            return pages();
        });
    }

    @JSExport
    public static JSPromise<JSString> placePage(String pageId, String beforeId) {
        return run(() -> {
            saved(repo.placePageBefore(pageId, beforeId, boox(open)));
            return pages();
        });
    }

    @JSExport
    public static JSPromise<JSString> deletePage(String pageId) {
        return run(() -> {
            saved(repo.deletePage(pageId));
            return pages();
        });
    }

    @JSExport
    public static JSPromise<JSString> undoDelete() {
        return run(() -> {
            saved(repo.undoPendingDelete());
            return pages();
        });
    }

    @JSExport
    public static JSPromise<JSString> commitDelete() {
        return run(() -> {
            repo.commitPendingDelete();
            return status();
        });
    }

    @JSExport
    public static JSPromise<JSString> createNotebook(String title, String parentId) {
        return run(() -> {
            BoardRepository.NotebookInfo created = repo.createNotebook(title, boox(parentId));
            if (created == null) throw new IllegalStateException("Give the notebook a name.");
            return status().put("id", created.id());
        });
    }

    @JSExport
    public static JSPromise<JSString> renameNotebook(String notebookId, String title) {
        return run(() -> {
            repo.renameNotebook(notebookId, title);
            return status();
        });
    }

    @JSExport
    public static JSPromise<JSString> archiveNotebook(String notebookId, boolean archived) {
        return run(() -> {
            repo.setNotebookArchived(notebookId, archived);
            return status();
        });
    }

    @JSExport
    public static JSPromise<JSString> deleteNotebook(String notebookId) {
        return run(() -> {
            repo.deleteNotebook(notebookId);
            if (!titleOf(notebookId).isEmpty()) throw new IllegalStateException("Not deleted: its pages could not be moved to Scratchpad.");
            resident.remove(notebookId);
            return status();
        });
    }

    @JSExport
    public static JSPromise<JSString> placeNotebook(String notebookId, String parentId, String beforeId) {
        return run(() -> {
            saved(repo.placeNotebook(notebookId, boox(parentId), beforeId));
            return status();
        });
    }

    /** One Boox sync pass: restore or claim, then push the outbox. */
    @JSExport
    public static JSPromise<JSString> sync() {
        return run(() -> {
            SyncEngine.Result result = sync.run();
            return status().put("more", result.more).put("blocked", result.blockedAsNonWriter)
                    .put("message", result.writerBlockMessage == null ? "" : result.writerBlockMessage);
        });
    }

    /** Drop every notebook but the open one from memory; the files stay. */
    @JSExport
    public static JSPromise<JSString> evict() {
        return run(() -> {
            long saved = budget;
            budget = 0;
            fit();
            budget = saved;
            return status();
        });
    }

    @JSExport public static Float32Array paintXY() { return Float32Array.copyFromJavaArray(paint.xy); }
    @JSExport public static Float32Array paintWidths() { return Float32Array.copyFromJavaArray(paint.widths); }
    @JSExport public static Int32Array paintCounts() { return Int32Array.copyFromJavaArray(paint.counts); }
    @JSExport public static Int32Array paintStrokeAt() { return Int32Array.copyFromJavaArray(paint.strokeAt); }

    private static JSONObject pages() throws Exception {
        String nb = boox(open);
        List<Board> pages = repo.pages(nb);
        resident.put(open, true);
        JSONArray ids = new JSONArray();
        JSONArray heights = new JSONArray();
        JSONArray origins = new JSONArray();
        JSONObject links = new JSONObject();
        NotebookPaper paper = pages.isEmpty() ? null : pages.get(0).paper();
        for (Board page : pages) {
            ids.put(page.id);
            heights.put(page.slicePx());
            origins.put(page.paperOrigin());
            JSONArray touching = links(page.id);
            if (touching.length() > 0) links.put(page.id, touching);
        }
        fit();
        paint = paper == null ? WebPaint.of(NotebookPaper.empty(pageHeight), List.of()) : WebPaint.of(paper, pages);
        return status().put("notebook", open).put("pageIds", ids).put("heights", heights).put("origins", origins)
                .put("links", links)
                .put("pageWidth", paper == null ? NotebookPaper.PAGE_WIDTH : paper.pageWidth)
                .put("sliceHeight", paper == null ? pageHeight : paper.sliceHeight);
    }

    /** Outgoing links first, then backlinks; a link to a missing page is not shown (as on Boox). */
    private static JSONArray links(String pageId) throws Exception {
        JSONArray out = new JSONArray();
        JSONArray in = new JSONArray();
        for (BoardRepository.PageLink link : repo.linksTouching(pageId)) {
            boolean outgoing = pageId.equals(link.sourceId());
            String other = outgoing ? link.targetId() : link.sourceId();
            BoardRepository.PagePlace place = repo.placeOf(other);
            if (place == null) continue;
            String title = place.notebookId() == null ? "Scratchpad" : titleOf(place.notebookId());
            (outgoing ? out : in).put(new JSONObject().put("id", link.id()).put("direction", outgoing ? "out" : "in")
                    .put("other_id", other).put("other_notebook_id", place.notebookId() == null ? SCRATCHPAD : place.notebookId())
                    .put("other_notebook_title", title).put("other_index", place.index() + 1).put("other_count", place.count()));
        }
        for (int i = 0; i < in.length(); i++) out.put(in.get(i));
        return out;
    }

    private static String titleOf(String notebookId) {
        for (BoardRepository.NotebookInfo nb : repo.notebooks()) {
            if (nb.id().equals(notebookId)) return nb.title();
        }
        return "";
    }

    /** Evicts least recently used notebooks, including any Boox opened on its own, past the byte budget. */
    private static void fit() {
        resident.get(open);
        for (BoardRepository.NotebookInfo nb : repo.notebooks()) {
            if (!resident.containsKey(nb.id()) && repo.isSheetReady(nb.id())) resident.put(nb.id(), true);
        }
        if (!resident.containsKey(SCRATCHPAD) && repo.isSheetReady(null)) resident.put(SCRATCHPAD, true);
        long total = 0;
        for (String id : resident.keySet()) total += ink.logFile(NotebookPaper.sheetId(boox(id))).length();
        for (Iterator<String> it = resident.keySet().iterator(); it.hasNext() && total > budget; ) {
            String id = it.next();
            if (id.equals(open) || !repo.evictSheet(boox(id))) continue;
            total -= ink.logFile(NotebookPaper.sheetId(boox(id))).length();
            it.remove();
        }
    }

    private static JSONObject status() throws Exception {
        return new JSONObject().put("ok", true).put("outbox", repo.outboxSize())
                .put("lastSyncedAt", repo.lastSyncedAt()).put("restoring", repo.isRestoring())
                .put("resident", new JSONArray(new ArrayList<>(resident.keySet())));
    }

    private static Board page(String pageId) {
        for (Board page : repo.pages(boox(open))) {
            if (page.id.equals(pageId) && page.paper() != null) return page;
        }
        throw new IllegalStateException("That page is not in the open notebook.");
    }

    private static void saved(boolean ok) {
        if (!ok) throw new IllegalStateException("Not saved: the notebook refused this change.");
    }

    private static String boox(String id) {
        return id == null || id.isEmpty() || id.equals(SCRATCHPAD) ? null : id;
    }

    /** Boox's repository may suspend (locks), which TeaVM only allows on a Java thread. */
    private static JSPromise<JSString> run(Callable<JSONObject> op) {
        return JSPromise.callAsync(() -> JSString.valueOf(runNow(op)));
    }

    private static String runNow(Callable<JSONObject> op) {
        try {
            return op.call().toString();
        } catch (Throwable t) {
            String message = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            return "{\"ok\":false,\"error\":" + JSONObject.quote(message) + "}";
        }
    }
}

package com.zetteldraw.penpoc;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;

import com.onyx.android.sdk.api.device.epd.UpdateMode;
import com.onyx.android.sdk.data.note.TouchPoint;
import com.onyx.android.sdk.pen.RawInputCallback;
import com.onyx.android.sdk.pen.TouchHelper;
import com.onyx.android.sdk.pen.data.TouchPointList;
import com.zetteldraw.penpoc.data.NotebookPaper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Live ink for a vertical stack of pages. One SurfaceView + TouchHelper
 * covers the drawing area; it paints whichever pages are scrolled into view.
 * Strokes are stored in page-local coordinates.
 *
 * <p>Geometry is an immutable {@link InkViewport}. {@link #shown} is what the
 * surface displays and the only thing pen points are converted with. A new
 * scroll or page list is {@link #requestViewport requested}: raw drawing
 * pauses first (unless every shown page keeps its place), then the change is
 * applied by a message posted to the back of the main queue. The Onyx SDK
 * posts each pen callback to that same queue, so every stroke drawn on the
 * old picture is converted with the old geometry before the new one takes
 * over, however late the main thread gets to it.
 *
 * <p>Glass (overlay → Ready handoff). The firmware overlay and SurfaceView
 * Ready bitmaps are two channels; this class alone decides which is
 * authoritative. Invariants that make partial stroke loss impossible:
 * <ul>
 *   <li><b>G1 — wipe frames are full-surface.</b> Raw-off clears the overlay
 *       for the whole panel. Any frame that replaces a wipe ({@code full=true})
 *       locks the whole surface ({@code area == null}). A dirty
 *       {@code lockCanvas} after a wipe can leave ink missing outside that
 *       rect (Boox: right half of strokes gone on Eraser select).</li>
 *   <li><b>G2 — one surface width.</b> {@link InkViewport.Layout#scale} and
 *       Ready bitmaps both use {@link #surfaceWidth()}; a height-only cache
 *       hit must not reuse a narrower bitmap (right side stays white after
 *       {@code drawColor}).</li>
 *   <li><b>G3 — paper is SoT.</b> Overlay pixels are ephemeral; Ready bitmaps
 *       are projections of {@link NotebookPaper}. Scroll / tool-switch only
 *       blit those projections — they never invent geometry.</li>
 * </ul>
 * Partial pen-up is refused while a full frame, hold, or remap owns the glass.
 * Live render waits {@link #RENDER_RESUME_MS} after a wipe frame when the pen
 * had been on.
 */
public final class PageInkView extends FrameLayout {
    interface Listener {
        void onPageChanged(Board page);

        /** A lasso closed; {@code selected == 0} means it caught nothing. */
        void onLassoSelected(int selected);

        /** The selection was dragged and its points rewritten ({@link #onPageChanged} already ran). */
        void onLassoMoved(Lasso.Move move);

        /** The selection went away without moving. */
        void onLassoCancelled();

        /** Undo / redo availability may have changed. */
        void onHistoryChanged();

        /**
         * The dashed selection box moved (drag). Reposition any UI anchored to
         * {@link #selectionBoundsOnSurface()}.
         */
        default void onSelectionBoundsChanged() {
        }
    }

    enum Tool { PEN, ERASER, LASSO }

    /** Why raw ink is held off; each reason is released on its own. */
    enum Hold { SCROLL, OVERLAY, LOADING, RESTORING }

    private static final int BITMAP_CACHE_SIZE = 3;
    /**
     * How long a repaint gets to land on glass before live ink paints over it
     * again (stock-app resume delay on colour devices; shorter ones drop the
     * first stroke). Only render waits: strokes drawn meanwhile are still read.
     */
    private static final long RENDER_RESUME_MS = 500;
    private static final long DRAG_FRAME_MS = 40;

    private final SurfaceView surfaceView;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final ArrayList<Rect> excludeRects = new ArrayList<>();
    /** Ready slice cache; package-visible for geometry tests (G2). */
    final LinkedHashMap<String, Bitmap> bitmaps = new LinkedHashMap<>(8, 0.75f, true);
    /** Page ids laid out into bitmaps since the last {@link #setPages}. */
    private final ArrayList<String> paintedPageIds = new ArrayList<>();
    private final InkHistory history = new InkHistory();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final SurfaceWorker worker;
    private Listener listener;
    /** The SurfaceView has a surface (between surfaceCreated and surfaceDestroyed). */
    private boolean surfaceReady;
    /** The window is on screen; nothing is painted or inked while it is not. */
    private boolean windowVisible;
    private long frameSeq;
    /** Id of the full repaint not yet on screen, or 0; the pen stays off until it is. */
    private long fullFrameId;
    private int fullFramesPainted;
    /** Pen width in page px: the one value both live Onyx ink and the committed stroke use. */
    private float penWidth = InkRenderer.BASE_WIDTH_PX;
    /**
     * Test: leave-scribble queued a full-surface HAND_WRITING Ready blit (G1).
     * Never a dirty {@code lockCanvas} — that clipped the right half on Boox.
     */
    boolean lastScribbleDropWasFullHandWriting;
    private static final long PEN_OFF_DEADLINE_MS = 1_000;
    private final Runnable applyDespiteStuckPen = this::applyDespiteStuckPen;
    /** What the surface shows; pen points convert through this. Written on the main thread only. */
    private volatile InkViewport shown = InkViewport.EMPTY;
    /** {@link #shown} when the current pen stroke went down; touched only on the SDK's callback thread. */
    private InkViewport penDownViewport;
    /** Next viewport, or null; {@link #applyViewport} installs it behind queued pen callbacks. */
    private InkViewport requested;
    private boolean applyPosted;
    private final Runnable applyViewport = this::applyViewport;
    /** Token for the in-flight Ready first-paint job, or null. */
    private Object renderToken;
    private InkViewport.Layout renderingLayout;
    /** What raw drawing was last asked to be. */
    private boolean rawOn;
    private boolean penEverOn;
    private boolean live;
    private final EnumSet<Hold> holds = EnumSet.noneOf(Hold.class);
    private boolean paused;
    /**
     * Selected tool (toolbar chrome + next stroke). Owned by {@link ToolController};
     * do not write from elsewhere. Updated the moment a tool is tapped.
     */
    private volatile Tool tool = Tool.PEN;
    /**
     * What TouchHelper is set to. May lag {@link #tool}: it is written only by
     * {@link #pushToolStyle}, and only while {@link #openStrokes} is empty, so no
     * stroke on the glass ever sees it change. Not a second "selected" flag for chrome.
     */
    private volatile Tool firmwareTool = Tool.PEN;
    /**
     * Strokes the SDK began whose point list has not arrived, oldest first, each
     * with the tool read once at its pen-down. The SDK delivers one list per
     * begin, in order, so the head classifies the next list. Nothing else decides
     * whether a list inks, erases or lassos.
     */
    private final ArrayDeque<OpenStroke> openStrokes = new ArrayDeque<>();
    private List<Rect> extraExcludeRects = new ArrayList<>();

    private final Paint boxPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Selection selection;
    /** A repaint is settling on glass; live ink stays off (see {@link #RENDER_RESUME_MS}). */
    private boolean resumePending;
    private long lastFrameAt;
    private final Runnable resumeRender = this::onResumeRender;
    private final Runnable dragFrame = this::drawDragFrame;
    /** Deep copies of strokes in paper coordinates for paste. */
    private ArrayList<InkRenderer.InkStroke> clipboard = new ArrayList<>();

    PageInkView(Context context) {
        super(context);
        paint.setStyle(Paint.Style.STROKE);
        paint.setColor(Color.BLACK);
        paint.setStrokeWidth(InkRenderer.BASE_WIDTH_PX);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        float density = context.getResources().getDisplayMetrics().density;
        boxPaint.setStyle(Paint.Style.STROKE);
        boxPaint.setColor(Color.BLACK);
        boxPaint.setStrokeWidth(Math.max(1f, 1.5f * density));
        boxPaint.setPathEffect(new DashPathEffect(new float[]{6f * density, 4f * density}, 0f));
        surfaceView = new SurfaceView(context);
        surfaceView.setOnTouchListener((View v, MotionEvent event) -> isStylus(event));
        addView(surfaceView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        surfaceView.getHolder().addCallback(surfaceCallback);
        worker = new SurfaceWorker(surfaceView, rawInputCallback, this::onFramePainted);
    }

    void setListener(Listener listener) {
        this.listener = listener;
    }

    static boolean isStylus(MotionEvent event) {
        int tool = event.getToolType(0);
        return tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER;
    }

    /** {@code pageHeights[i]} is the height of {@code next.get(i)}; {@code gap} separates pages. */
    void setPages(List<Board> next, int[] pageHeights, int gap) {
        setPages(next, pageHeights, gap, target().scrollY);
    }

    /**
     * Same as {@link #setPages(List, int[], int)}, and the first paint uses
     * {@code scrollY}. Pages above that offset are not laid out into bitmaps.
     */
    void setPages(List<Board> next, int[] pageHeights, int gap, int scrollY) {
        paintedPageIds.clear();
        if (selection != null) {
            scheduleResume();
            endSelection();
            if (listener != null) {
                listener.onLassoCancelled();
            }
        }
        requestViewport(new InkViewport(new InkViewport.Layout(
                next, pageHeights, gap, surfaceWidth(), pageWidthOf(next)), scrollY));
    }

    /**
     * A longer page list that does not move any page already shown (Create new
     * page appended a real slice). Keeps the pen live and skips the full-frame
     * flash that {@link #setPages} uses when geometry remaps.
     */
    void extendPages(List<Board> next, int[] pageHeights, int gap) {
        InkViewport view = new InkViewport(new InkViewport.Layout(
                next, pageHeights, gap, surfaceWidth(), pageWidthOf(next)), target().scrollY);
        if (shown.isEmpty() || !shown.mapsLike(view)) {
            setPages(next, pageHeights, gap, view.scrollY);
            return;
        }
        requestViewport(view);
    }

    /** Page ids rendered into bitmaps since the last {@link #setPages}. */
    List<String> paintedPageIds() {
        return new ArrayList<>(paintedPageIds);
    }

    void setContentScrollY(int y) {
        requestViewport(target().withScroll(y));
    }

    /** The viewport the surface is heading to: the pending one, else the shown one. */
    private InkViewport target() {
        return requested != null ? requested : shown;
    }

    /**
     * Schedules {@code next} behind every pen callback already queued. When
     * the change would move a shown page, raw drawing pauses now so no stroke
     * is drawn on a picture that no longer matches the geometry it will be
     * converted with.
     */
    private void requestViewport(InkViewport next) {
        requested = next;
        boolean inkWasLive = rawOn;
        if (shown.isEmpty() && !penEverOn) {
            // Nothing was ever on screen to draw on, so no stroke can be waiting for the old
            // geometry: show the first list now instead of waiting for the surface worker,
            // whose first pass creates the Onyx TouchHelper.
            main.removeCallbacks(applyViewport);
            main.post(applyViewport);
            applyPosted = true;
            return;
        }
        // mapsLike asks whether every page in the receiver still converts the
        // same way in the argument. An appended blank makes next longer, so
        // next.mapsLike(shown) is false even though shown.mapsLike(next) is
        // true — that must not take the pen down.
        if (!shown.isEmpty() && !shown.mapsLike(next)) {
            syncRaw();
            if (!applyPosted) {
                // Applied once the worker has really switched the pen off, so it lands behind every
                // stroke the SDK read before that; a stuck worker only delays it by the deadline.
                applyPosted = true;
                worker.whenPenOff(applyViewport);
                main.removeCallbacks(applyDespiteStuckPen);
                main.postDelayed(applyDespiteStuckPen, PEN_OFF_DEADLINE_MS);
            }
            return;
        }
        if (!applyPosted || inkWasLive) {
            // Re-post so the change also lands behind strokes the pen sent since the last post.
            main.removeCallbacks(applyViewport);
            main.post(applyViewport);
            applyPosted = true;
        }
    }

    /**
     * A new page list first renders its visible pages off the main thread;
     * {@link #requested} stays set meanwhile, so the pen stays paused and the
     * old picture stays up until the new one can be painted in one go.
     */
    private void applyDespiteStuckPen() {
        if (applyPosted && requested != null) {
            Log.w("zd-stall", "pen did not report off within " + PEN_OFF_DEADLINE_MS + " ms; applying the new viewport");
            applyViewport();
        }
    }

    private void applyViewport() {
        applyPosted = false;
        main.removeCallbacks(applyDespiteStuckPen);
        InkViewport next = requested;
        if (next == null) {
            return;
        }
        if (renderToken != null && renderingLayout == next.layout) {
            return;
        }
        // New layout (including cold open / after clearShown when shown is empty):
        // snapshot visible Ready slices on main, paint off-main, then install.
        // Empty shown mapsLike vacuously, so treat isEmpty as needing pre-render.
        if (next.layout != shown.layout && (shown.isEmpty() || !shown.mapsLike(next))) {
            List<RenderJob> jobs = missingBitmaps(next);
            if (!jobs.isEmpty()) {
                Object token = new Object();
                renderToken = token;
                renderingLayout = next.layout;
                int width = surfaceWidth();
                UiExecutors.renderer.execute(() -> {
                    long started = SystemClock.uptimeMillis();
                    for (RenderJob job : jobs) {
                        job.bitmap = renderPaperSnapshot(job.strokes, width, job.height, job.paperOrigin,
                                next.layout.scale);
                    }
                    LaunchLog.once("render", "first screen of pages rendered: " + jobs.size() + " pages in "
                            + (SystemClock.uptimeMillis() - started) + " ms");
                    main.post(() -> finishRender(token, jobs));
                });
                return;
            }
        }
        requested = null;
        install(next);
    }

    private void finishRender(Object token, List<RenderJob> jobs) {
        boolean current = token == renderToken;
        InkViewport next = requested;
        if (current) {
            renderToken = null;
        }
        // Paper jobs: accept when the layout token still matches.
        boolean usable = current && next != null && next.layout == renderingLayout;
        for (RenderJob job : jobs) {
            if (usable) {
                putBitmap(job.page.id, job.bitmap);
            } else {
                job.bitmap.recycle();
            }
        }
        if (usable) {
            renderingLayout = null;
            requested = null;
            install(next);
        } else if (current) {
            renderingLayout = null;
            if (next != null && !applyPosted) {
                applyPosted = true;
                main.post(applyViewport);
            }
        }
    }

    /**
     * Visible Ready slices of {@code next} with no cached bitmap. Snapshots
     * {@link NotebookPaper#touching} (+ paperOrigin) here on the main thread.
     */
    private List<RenderJob> missingBitmaps(InkViewport next) {
        ArrayList<RenderJob> jobs = new ArrayList<>();
        int width = surfaceWidth();
        if (width <= 0 || next.isEmpty()) {
            return jobs;
        }
        int last = next.lastVisible(surfaceView.getHeight());
        for (int index = next.firstVisible(); index <= last; index++) {
            Board page = next.page(index);
            if (page.paper() == null) {
                continue;
            }
            int height = next.surfaceHeight(index);
            Bitmap cached = bitmaps.get(page.id);
            if (cached != null && cached.getWidth() == width && cached.getHeight() == height) {
                continue;
            }
            jobs.add(new RenderJob(page,
                    new ArrayList<>(page.paper().touching(page.sliceIndex())),
                    page.paperOrigin(),
                    height));
            paintedPageIds.add(page.id);
        }
        return jobs;
    }

    private static final class RenderJob {
        final Board page;
        final List<InkRenderer.InkStroke> strokes;
        final float paperOrigin;
        final int height;
        Bitmap bitmap;

        RenderJob(Board page, List<InkRenderer.InkStroke> strokes, float paperOrigin, int height) {
            this.page = page;
            this.strokes = strokes;
            this.paperOrigin = paperOrigin;
            this.height = height;
        }
    }

    private void install(InkViewport next) {
        boolean newLayout = next.layout != shown.layout;
        // Existing pages still sit where they did (e.g. Create new page
        // appended). Keep the picture and the pen; a full frame would flash.
        boolean keepPicture = !shown.isEmpty() && shown.mapsLike(next);
        shown = next;
        if (newLayout) {
            int width = surfaceWidth();
            Iterator<Map.Entry<String, Bitmap>> it = bitmaps.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, Bitmap> entry = it.next();
                int index = shown.layout.indexOf(entry.getKey());
                Bitmap bitmap = entry.getValue();
                if (index < 0 || bitmap.getWidth() != width
                        || bitmap.getHeight() != shown.surfaceHeight(index)) {
                    // Not recycled: a queued frame may still draw it; the GC frees it.
                    it.remove();
                }
            }
            HashSet<String> ids = new HashSet<>();
            for (Board page : shown.layout.pages) {
                ids.add(page.id);
            }
            history.retainPages(ids);
            historyChanged();
        }
        if (keepPicture) {
            syncRaw();
            return;
        }
        redrawAll();
    }

    /** True while a requested viewport would convert pen points differently from the shown one. */
    private boolean geometryPending() {
        return requested != null && !shown.isEmpty() && !shown.mapsLike(requested);
    }

    void invalidatePage(String pageId) {
        bitmaps.remove(pageId);
    }

    /** Full repaint; the pen stays off until it is on screen. */
    void redrawAll() {
        requestFrame(true, null, null);
    }

    /** Rectangles the pen reader is told to leave alone, in this view's coordinates. */
    List<Rect> penExcludes() {
        ArrayList<Rect> copy = new ArrayList<>(excludeRects.size());
        for (Rect rect : excludeRects) {
            copy.add(new Rect(rect));
        }
        return copy;
    }

    void setExtraExcludeRects(List<Rect> rects) {
        extraExcludeRects = rects == null ? new ArrayList<>() : rects;
        updateExcludeRects();
    }

    /**
     * Records the selected tool and schedules the TouchHelper style write.
     * Call only from {@link ToolController} so underline chrome stays in lockstep.
     */
    void setTool(Tool next) {
        if (selection != null && next != Tool.LASSO) {
            cancelSelection();
        }
        boolean repeat = next == tool;
        tool = next;
        // onCreate selects Pen while that is already the tool, before the pen has ever
        // come on. That is not a user tap and must not take the pen down.
        if (repeat && !penEverOn) {
            return;
        }
        // Behind anything already queued, including a pen-down the SDK posted before this tap.
        // That stroke then starts as the old tool; the tap still updates the button immediately.
        main.post(() -> commitTool(next));
    }

    private void commitTool(Tool next) {
        if (next != tool) {
            return;
        }
        pushToolStyle();
    }

    /**
     * Firmware follows the button. Leave-scribble shows pre-stroke glass; Ready
     * ink is repainted in the same breath as a <b>full-surface</b> HAND_WRITING
     * blit (G1) — never a dirty {@code lockCanvas}, which clipped the right
     * half of strokes on Boox when the overlay wiped. Live ink waits
     * {@link #RENDER_RESUME_MS} (v186–v190). Eraser keeps render off.
     */
    private void pushToolStyle() {
        // Strokes still in flight keep the firmware they were drawn with; the last
        // list to arrive calls back here. Raw-off before then also drops lists on Boox.
        if (!openStrokes.isEmpty()) return;
        boolean droppingScribble = rawOn && renderOn() && tool != firmwareTool;
        firmwareTool = tool;
        if (droppingScribble && surfaceWidth() > 0) {
            scheduleResume();
            lastScribbleDropWasFullHandWriting = true;
            // full=true leaves scribble; HAND_WRITING waveform; area=null (G1).
            requestFrame(true, null, UpdateMode.HAND_WRITING_REPAINT_MODE);
        } else {
            syncRaw();
        }
    }

    /** Whether live ink paints: not for the eraser, a side-button erase, or while a repaint settles. */
    private boolean renderOn() {
        return firmwareTool != Tool.ERASER && openStrokes.stream().noneMatch(o -> o.tool == Tool.ERASER) && !resumePending;
    }

    Tool tool() {
        return tool;
    }

    boolean hasSelection() {
        return selection != null;
    }

    /** While a selection is up, every touch (pen or finger) drags or cancels it; nothing scrolls. */
    boolean capturesTouches() {
        return selection != null;
    }

    /**
     * Dashed selection box in surface / drawing-area coordinates, or null when
     * nothing is selected.
     */
    RectF selectionBoundsOnSurface() {
        Selection s = selection;
        return s == null ? null : new RectF(boxOnSurface(s));
    }

    boolean canUndo() {
        return history.canUndo();
    }

    boolean canRedo() {
        return history.canRedo();
    }

    /** Forget every edit, e.g. when another page list opens. */
    void clearHistory() {
        history.clear();
        historyChanged();
    }

    /** Reverts the newest stroke, erase or lasso edit. False when it changed nothing. */
    boolean undo() {
        if (selection != null) {
            cancelSelection();
        }
        return applyHistory(history.undo());
    }

    boolean redo() {
        if (selection != null) {
            cancelSelection();
        }
        return applyHistory(history.redo());
    }

    private boolean applyHistory(Set<Board> changed) {
        HashSet<NotebookPaper> papers = new HashSet<>();
        for (Board page : changed) {
            if (page.paper() != null) {
                papers.add(page.paper());
            } else {
                invalidatePage(page.id);
            }
        }
        // Paper edits are recorded against one page (usually the first) but move
        // ink on every slice the strokes touch — clear every page of that sheet.
        for (NotebookPaper paper : papers) {
            invalidatePaperRegion(paper, new RectF(-1e9f, -1e9f, 1e9f, 1e9f));
        }
        if (!changed.isEmpty()) {
            redrawAll();
        }
        historyChanged();
        for (Board page : changed) {
            notifyChanged(page);
        }
        return !changed.isEmpty();
    }

    private void historyChanged() {
        if (listener != null) {
            listener.onHistoryChanged();
        }
    }

    void setLive(boolean on) {
        if (live != on) {
            live = on;
            if (on) {
                requestFrame(true, null, null);
            }
        }
        syncRaw();
    }

    /** Set from {@link PenWidth} by CanvasActivity at startup and on a pick; applies to the next stroke. */
    void setPenWidth(float pagePx) {
        penWidth = pagePx;
        syncRaw();
    }

    /** Screen px per page px, for drawing a width the way ink shows it. */
    float inkScale() {
        return shown.layout.scale;
    }

    /** Stop raw ink until {@link #release} of the same reason. */
    void hold(Hold reason) {
        holds.add(reason);
        syncRaw();
    }

    void release(Hold reason) {
        holds.remove(reason);
        syncRaw();
    }

    /** The callbacks TouchHelper is given; tests drive them like the SDK does. */
    RawInputCallback rawInput() {
        return rawInputCallback;
    }

    /** Whether ink is allowed now (holds, lasso, pending geometry); the surface gate comes on top. */
    boolean inkEnabled() {
        return canInk();
    }

    /** Whether the pen is actually asked to be on: allowed, surface visible and its last full repaint up. */
    boolean penOn() {
        return rawOn;
    }

    int fullFramesPainted() {
        return fullFramesPainted;
    }

    void pauseLive() {
        paused = true;
        syncRaw();
    }

    void resumeLive() {
        paused = false;
        syncRaw();
    }

    void close() {
        main.removeCallbacks(resumeRender);
        removeCallbacks(dragFrame);
        main.removeCallbacks(applyViewport);
        main.removeCallbacks(applyDespiteStuckPen);
        applyPosted = false;
        renderToken = null;
        renderingLayout = null;
        endSelection();
        live = false;
        worker.close();
        bitmaps.clear();
    }

    private final SurfaceHolder.Callback surfaceCallback = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(SurfaceHolder holder) {
            onSurface(true);
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            // G2: width changed — drop Ready slices sized for the old surface.
            dropMismatchedBitmaps(width);
            updateExcludeRects();
            requestFrame(true, null, null);
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            onSurface(false);
        }
    };

    /** Package-private so tests can stand in for the SurfaceView callbacks. */
    void onSurface(boolean ready) {
        LaunchLog.once("surface", "drawing surface " + (ready ? "created" : "destroyed before it was created"));
        surfaceReady = ready;
        if (ready) {
            requestFrame(true, null, null);
        }
        syncRaw();
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        boolean visible = visibility == View.VISIBLE;
        if (visible == windowVisible) {
            return;
        }
        windowVisible = visible;
        if (visible) {
            requestFrame(true, null, null);
        }
        syncRaw();
    }

    private boolean surfaceVisible() {
        return surfaceReady && windowVisible;
    }

    /**
     * Queues a picture of the visible pages for the worker. Nothing is
     * queued while the surface is not visible; becoming visible repaints in
     * full. A full repaint holds the pen off until {@link #onFramePainted}.
     */
    private void requestFrame(boolean full, RectF dirty, UpdateMode mode) {
        if (!surfaceVisible() || surfaceWidth() <= 0) {
            return;
        }
        long id = ++frameSeq;
        if (full) {
            fullFrameId = id;
            syncRaw();
        }
        worker.paint(buildFrame(id, full, dirty, mode));
    }

    private void onFramePainted(long id, boolean full) {
        if (full) {
            if (!shown.isEmpty()) {
                LaunchLog.once("frame", "first full frame with pages painted: " + shown.layout.pages.size()
                        + " pages in the list");
            }
            fullFramesPainted++;
            if (id == fullFrameId) {
                fullFrameId = 0;
                if (penEverOn) {
                    scheduleResume();
                }
                syncRaw();
            }
        }
    }

    private SurfaceWorker.Frame buildFrame(long id, boolean full, RectF dirty, UpdateMode mode) {
        Rect area = null;
        // G1: a full (wipe-replacing) frame never partial-locks — dirty is only
        // for erase / pen-up while the overlay still covers the rest.
        if (!full && dirty != null && !dirty.isEmpty()) {
            area = new Rect();
            dirty.roundOut(area);
            int pad = (int) Math.ceil(penWidth * 2f);
            area.inset(-pad, -pad);
        }
        ArrayList<Bitmap> layers = new ArrayList<>();
        ArrayList<Float> lefts = new ArrayList<>();
        ArrayList<Float> tops = new ArrayList<>();
        RectF box = null;
        InkViewport view = shown;
        int last = view.lastVisible(surfaceView.getHeight());
        boolean paperSelection = selection != null;
        for (int index = view.firstVisible(); index <= last && !view.isEmpty(); index++) {
            Board page = view.page(index);
            // Paper ink is placed from paperOrigin so the selection sprite
            // (also placed by surfaceY) lines up with every slice base. Using
            // layout.tops here when paperOrigin drifted made seam-spanning
            // selections look offset / doubled above and below the mark.
            float top = view.surfaceY(page.paperOrigin());
            if (paperSelection) {
                Selection sel = selection;
                // Never fall back to bitmapFor while the selection is up: that
                // re-renders the dense page on the UI thread every drag frame and
                // draws the selected strokes twice (base + sprite).
                Bitmap base = sel.sliceBases == null ? null : sel.sliceBases.get(page.id);
                if (base != null) {
                    layers.add(base);
                    lefts.add(0f);
                    tops.add(top);
                }
                continue;
            }
            Bitmap bitmap = bitmapFor(page, view.surfaceHeight(index));
            if (bitmap != null) {
                layers.add(bitmap);
                lefts.add(0f);
                tops.add(top);
            }
        }
        if (paperSelection) {
            Selection sel = selection;
            layers.add(sel.sprite);
            lefts.add((sel.bounds.left + sel.dx) * view.layout.scale);
            tops.add(view.surfaceY(sel.bounds.top + sel.dy));
            box = boxOnSurface(sel);
        }
        float[] l = new float[layers.size()];
        float[] t = new float[layers.size()];
        for (int i = 0; i < l.length; i++) {
            l[i] = lefts.get(i);
            t[i] = tops.get(i);
        }
        return new SurfaceWorker.Frame(id, full, area, mode, layers, l, t, box, new Paint(boxPaint));
    }

    /** The single gate for raw drawing: every resume path asks this. */
    private boolean canInk() {
        return live && holds.isEmpty() && !paused && selection == null && !geometryPending() && !shown.isEmpty();
    }

    /** Hands the pen state the main thread wants to the worker; the worker skips calls that change nothing. */
    private void syncRaw() {
        boolean on = canInk() && surfaceVisible() && fullFrameId == 0;
        if (rawOn && !on) {
            if (!openStrokes.isEmpty()) {
                // Lists read before raw-off reach the main queue before this runs; any
                // stroke still open then was dropped by the SDK and will never arrive.
                ArrayList<OpenStroke> dropped = new ArrayList<>(openStrokes);
                worker.whenPenOff(() -> {
                    if (openStrokes.removeAll(dropped)) pushToolStyle();
                });
            }
            // Firmware overlay dies with raw-off. Queue Ready blit before pen can return.
            if (fullFrameId == 0 && surfaceVisible() && surfaceWidth() > 0) {
                rawOn = false;
                requestFrame(true, null, null);
                return;
            }
        }
        rawOn = on;
        if (on) {
            penEverOn = true;
            LaunchLog.once("pen", "pen on");
        }
        boolean lasso = firmwareTool == Tool.LASSO;
        boolean eraser = firmwareTool == Tool.ERASER;
        SurfaceWorker.Style style = new SurfaceWorker.Style(
                lasso ? TouchHelper.STROKE_STYLE_DASH : TouchHelper.STROKE_STYLE_FOUNTAIN,
                lasso ? Math.max(2f, InkRenderer.BASE_WIDTH_PX * 0.5f)
                        : penWidth * shown.layout.scale,
                Color.BLACK,
                !eraser, renderOn());
        worker.setPen(live && surfaceReady, on, canvasLimit(), excludeRects, style);
    }

    /**
     * On a stylus Boox the SDK already posts every callback to the main
     * thread; other renderers call from their reader thread. Either way all
     * ink state is touched on the main thread only, in callback order.
     */
    private void onMain(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
        } else {
            main.post(action);
        }
    }

    private final RawInputCallback rawInputCallback = new RawInputCallback() {
        @Override
        public void onBeginRawDrawing(boolean shortcutErase, TouchPoint point) {
            penDownViewport = shown;
            // Captured now, not when the point list arrives: a tool tap in between
            // must not reclassify this stroke. shortcutErase is the side button.
            Tool mode = shortcutErase ? Tool.ERASER : firmwareTool;
            onMain(() -> beginStroke(new OpenStroke(mode)));
        }

        @Override
        public void onEndRawDrawing(boolean shortcutErase, TouchPoint point) {
            // The side button may already be up, and the toolbar tool may already
            // have changed. Neither one rewrites the stroke that is in flight.
            penDownViewport = null;
        }

        @Override
        public void onRawDrawingTouchPointMoveReceived(TouchPoint point) {
        }

        @Override
        public void onRawDrawingTouchPointListReceived(TouchPointList touchPointList) {
            if (touchPointList == null) {
                return;
            }
            ArrayList<TouchPoint> points = InkRenderer.copyPoints(touchPointList.getPoints());
            InkViewport drawnOn = penDownViewport != null ? penDownViewport : shown;
            onMain(() -> commitPoints(points, drawnOn, false));
        }

        @Override
        public void onBeginRawErasing(boolean shortcutErase, TouchPoint point) {
            penDownViewport = shown;
            onMain(() -> beginStroke(new OpenStroke(Tool.ERASER)));
        }

        @Override
        public void onEndRawErasing(boolean shortcutErase, TouchPoint point) {
            penDownViewport = null;
        }

        @Override
        public void onRawErasingTouchPointMoveReceived(TouchPoint point) {
        }

        @Override
        public void onRawErasingTouchPointListReceived(TouchPointList touchPointList) {
            if (touchPointList == null) {
                return;
            }
            ArrayList<TouchPoint> points = InkRenderer.copyPoints(touchPointList.getPoints());
            InkViewport drawnOn = penDownViewport != null ? penDownViewport : shown;
            onMain(() -> commitPoints(points, drawnOn, true));
        }

        @Override
        public void onPenUpRefresh(RectF refreshRect) {
            main.post(() -> {
                if (!holds.isEmpty() || geometryPending() || fullFrameId != 0 || !rawOn) {
                    return;
                }
                requestFrame(false, refreshRect, UpdateMode.HAND_WRITING_REPAINT_MODE);
            });
        }
    };

    private void beginStroke(OpenStroke stroke) {
        openStrokes.add(stroke);
        // Side button while the pen is the firmware tool: render off until its list
        // arrives. Raw drawing stays on; enabling it would restore the default pen.
        if (stroke.tool == Tool.ERASER && firmwareTool != Tool.ERASER) {
            syncRaw();
        }
    }

    /**
     * One finished stroke. Its tool is the one captured at its own pen-down; a
     * list with no recorded begin can only add ink, never erase or select.
     */
    private void commitPoints(List<TouchPoint> points, InkViewport drawnOn, boolean eraseChannel) {
        OpenStroke stroke = openStrokes.poll();
        Tool mode = stroke != null ? stroke.tool : Tool.PEN;
        if (eraseChannel || mode == Tool.ERASER) {
            eraseStrokes(points, drawnOn);
        } else if (mode == Tool.LASSO) {
            finishLasso(points, drawnOn);
        } else {
            addStroke(points, drawnOn);
        }
        // The last open stroke landed: apply a tool tapped meanwhile, or render after the side button.
        if (openStrokes.isEmpty() && (tool != firmwareTool || mode == Tool.ERASER)) pushToolStyle();
    }

    /** One stroke between pen-down and its point list; compared by identity. */
    private static final class OpenStroke {
        final Tool tool;

        OpenStroke(Tool tool) {
            this.tool = tool;
        }
    }

    /** {@code points} are in surface coordinates, drawn on the viewport shown now. */
    void addStroke(List<TouchPoint> points) {
        addStroke(points, shown);
    }

    /**
     * {@code points} are in surface coordinates, as TouchHelper reports them,
     * drawn while {@code drawnOn} was on screen. The stroke is bound to the
     * page under its first point and converted to that page's coordinates
     * here, once; that page keeps it even if it is no longer shown.
     */
    void addStroke(List<TouchPoint> points, InkViewport drawnOn) {
        if (points == null || points.isEmpty() || !onPaper(drawnOn)) {
            return;
        }
        addPaperStroke(points, drawnOn);
    }

    /** {@code eraserPath} is in surface coordinates. */
    void eraseStrokes(List<TouchPoint> eraserPath) {
        eraseStrokes(eraserPath, shown);
    }

    void eraseStrokes(List<TouchPoint> eraserPath, InkViewport view) {
        if (eraserPath == null || eraserPath.isEmpty() || !onPaper(view)) {
            return;
        }
        erasePaper(eraserPath, view);
    }

    private void notifyChanged(Board page) {
        if (listener != null) {
            listener.onPageChanged(page);
        }
    }

    private Bitmap bitmapFor(Board page, int height) {
        int width = surfaceWidth();
        Bitmap bitmap = bitmaps.get(page.id);
        // G2: width and height must both match — a height-only hit after the
        // surface grew left the right side white on full wipe/scroll blits.
        if (bitmap != null && bitmap.getWidth() == width && bitmap.getHeight() == height) {
            return bitmap;
        }
        if (width <= 0 || page.paper() == null) {
            return null;
        }
        bitmap = renderSlice(page, width, height, null);
        putBitmap(page.id, bitmap);
        return bitmap;
    }

    /** Drop Ready slices whose width does not match the surface (G2). */
    private void dropMismatchedBitmaps(int width) {
        if (width <= 0) {
            bitmaps.clear();
            return;
        }
        Iterator<Map.Entry<String, Bitmap>> it = bitmaps.entrySet().iterator();
        while (it.hasNext()) {
            if (it.next().getValue().getWidth() != width) {
                // Evicted, not recycled: a queued frame may still draw it.
                it.remove();
            }
        }
    }

    /** Surface pixels across the ink view — same value Layout scale and bitmaps use (G2). */
    private int surfaceWidth() {
        int width = surfaceView.getWidth();
        return width > 0 ? width : getWidth();
    }

    /** Evicted bitmaps are not recycled: a queued frame may still draw them; the GC frees them. */
    private void putBitmap(String pageId, Bitmap bitmap) {
        bitmaps.remove(pageId);
        while (bitmaps.size() >= BITMAP_CACHE_SIZE) {
            Iterator<Map.Entry<String, Bitmap>> it = bitmaps.entrySet().iterator();
            it.next();
            it.remove();
        }
        bitmaps.put(pageId, bitmap);
    }

    // ---- Lasso ----

    /**
     * {@code outline} is in surface coordinates, as TouchHelper reports it. It
     * is bound to its page now; selecting runs a moment later, outside the pen
     * callback, and only if that page is still shown.
     */
    void finishLasso(List<TouchPoint> outline) {
        finishLasso(outline, shown);
    }

    void finishLasso(List<TouchPoint> outline, InkViewport drawnOn) {
        // What TouchHelper is drawing, not toolbar chrome: it cannot change while a stroke is open.
        if (firmwareTool != Tool.LASSO || selection != null || outline.size() < 3) {
            reportLasso(0);
            return;
        }
        if (!onPaper(drawnOn)) {
            reportLasso(0);
            return;
        }
        finishPaperLasso(outline, drawnOn);
    }

    private void runSelect(Runnable select) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            select.run();
        } else {
            main.post(select);
        }
    }

    private void reportLasso(int selected) {
        if (listener != null) {
            listener.onLassoSelected(selected);
        }
    }

    private boolean beginSelection(Board page, List<InkRenderer.InkStroke> picked) {
        if (surfaceView.getWidth() <= 0 || page.paper() == null) {
            return false;
        }
        cancelResume();
        Set<String> ids = Lasso.idsOf(picked);
        RectF bounds = Lasso.boundsOf(picked);
        Rect spriteRect = new Rect();
        bounds.roundOut(spriteRect);
        selection = new Selection(page, ids, new RectF(spriteRect), selectionSprite(picked, spriteRect));
        selection.sliceBases = new HashMap<>();
        // Visible slices only (plus any the selection bounds already meet). A
        // full-notebook rebuild was the dense-page freeze; edge scroll fills in
        // newly revealed pages via ensureSliceBases.
        ensureSliceBases(selection);
        requestFrame(true, null, UpdateMode.GC);
        return true;
    }

    /** Sprite bitmap of selected strokes in local spriteRect coords, at the surface's scale. */
    private Bitmap selectionSprite(List<InkRenderer.InkStroke> picked, Rect spriteRect) {
        float k = shown.layout.scale;
        Bitmap sprite = Bitmap.createBitmap(Math.max(1, (int) Math.ceil(spriteRect.width() * k)),
                Math.max(1, (int) Math.ceil(spriteRect.height() * k)), Bitmap.Config.ARGB_8888);
        Canvas spriteCanvas = new Canvas(sprite);
        spriteCanvas.scale(k, k);
        spriteCanvas.translate(-spriteRect.left, -spriteRect.top);
        InkRenderer.drawAll(spriteCanvas, paint, picked);
        return sprite;
    }

    /** Dashed box around the (possibly dragged) selection, in surface coordinates. */
    private RectF boxOnSurface(Selection s) {
        return boxOnSurface(s, s.dx, s.dy);
    }

    private RectF boxOnSurface(Selection s, float dx, float dy) {
        float k = shown.layout.scale;
        RectF box = new RectF((s.bounds.left + dx) * k, shown.surfaceY(s.bounds.top + dy),
                (s.bounds.right + dx) * k, shown.surfaceY(s.bounds.bottom + dy));
        float pad = 4f * getResources().getDisplayMetrics().density;
        box.inset(-pad, -pad);
        return box;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (selection == null) {
            return super.dispatchTouchEvent(event);
        }
        onSelectionTouch(event);
        return true;
    }

    private void onSelectionTouch(MotionEvent event) {
        Selection s = selection;
        float x = event.getX();
        float y = event.getY();
        int action = event.getActionMasked();
        if (action != MotionEvent.ACTION_DOWN && !s.sawDown) {
            // Tail of the lasso gesture itself, delivered after raw drawing let go.
            return;
        }
        switch (action) {
            case MotionEvent.ACTION_DOWN: {
                s.sawDown = true;
                RectF grab = boxOnSurface(s);
                float slop = 20f * getResources().getDisplayMetrics().density;
                grab.inset(-slop, -slop);
                s.dragging = grab.contains(x, y);
                s.downX = x;
                s.downY = y;
                s.scrollAtDown = shown.scrollY;
                s.drawnBox = boxOnSurface(s);
                break;
            }
            case MotionEvent.ACTION_MOVE:
                if (s.dragging) {
                    applySelectionDrag(s, x, y);
                }
                break;
            case MotionEvent.ACTION_UP:
                if (s.dragging) {
                    commitSelection();
                } else {
                    cancelSelection();
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                cancelSelection();
                break;
            default:
                break;
        }
    }

    /**
     * Finger delta in paper units. Paper selections stay inside the visible
     * viewport — cross-page transport is Copy / long-press Paste, not edge scroll.
     */
    private void applySelectionDrag(Selection s, float x, float y) {
        float k = shown.layout.scale;
        float rawDx = (x - s.downX) / k;
        float rawDy = (y - s.downY + (shown.scrollY - s.scrollAtDown)) / k;
        float[] offset = Lasso.clampIntoAllowingOverflow(s.bounds, rawDx, rawDy,
                0f, shown.paperY(0), surfaceView.getWidth() / k, shown.paperY(surfaceView.getHeight()));
        s.dx = offset[0];
        s.dy = offset[1];
        scheduleDragFrame();
        if (listener != null) {
            listener.onSelectionBoundsChanged();
        }
    }

    private void scheduleDragFrame() {
        removeCallbacks(dragFrame);
        long wait = DRAG_FRAME_MS - (SystemClock.uptimeMillis() - lastFrameAt);
        if (wait <= 0) {
            drawDragFrame();
        } else {
            postDelayed(dragFrame, wait);
        }
    }

    private void drawDragFrame() {
        Selection s = selection;
        if (s == null) {
            return;
        }
        lastFrameAt = SystemClock.uptimeMillis();
        RectF box = boxOnSurface(s);
        RectF dirty = new RectF(box);
        if (s.drawnBox != null) {
            dirty.union(s.drawnBox);
        }
        s.drawnBox = box;
        // Multi-slice selections need a full surface redraw so punched bases
        // stay aligned with the sprite (v43 seam/ghost).
        if (spansMultipleSlices(s)) {
            requestFrame(true, null, UpdateMode.ANIMATION_MONO);
        } else {
            requestFrame(false, dirty, UpdateMode.ANIMATION_MONO);
        }
    }

    /** True when the (possibly dragged) selection meets more than one page slice. */
    private boolean spansMultipleSlices(Selection s) {
        if (s == null || shown.isEmpty()) {
            return false;
        }
        RectF paper = new RectF(s.bounds);
        paper.offset(s.dx, s.dy);
        int hits = 0;
        for (int i = 0; i < shown.layout.size(); i++) {
            Board slice = shown.page(i);
            float top = slice.paperOrigin();
            float bottom = top + shown.layout.heights[i];
            if (paper.bottom >= top && paper.top < bottom) {
                hits++;
                if (hits > 1) {
                    return true;
                }
            }
        }
        return false;
    }

    private void commitSelection() {
        commitPaperSelection(selection);
    }

    /**
     * After a drag commit (or a zero-delta lift inside the box), fold dx/dy into
     * {@link Selection#bounds} and rebuild punched paper bases so the same
     * selection stays draggable. Does not clear the selection.
     */
    private void reseatSelection(Selection s, float dx, float dy) {
        if (dx != 0f || dy != 0f) {
            s.bounds.offset(dx, dy);
        }
        s.dx = 0f;
        s.dy = 0f;
        s.dragging = false;
        s.sawDown = true;
        s.drawnBox = boxOnSurface(s);
        if (s.sliceBases != null) {
            s.sliceBases.clear();
        } else {
            s.sliceBases = new HashMap<>();
        }
        ensureSliceBases(s);
        if (listener != null) {
            listener.onSelectionBoundsChanged();
        }
    }

    /** Everything the selection has painted: where it started, where it was last drawn, where it is now. */
    private RectF touchedArea(Selection s) {
        RectF area = boxOnSurface(s, 0f, 0f);
        area.union(boxOnSurface(s));
        if (s.drawnBox != null) {
            area.union(s.drawnBox);
        }
        return area;
    }

    private void cancelSelection() {
        if (selection == null) {
            return;
        }
        dismissSelectionForPaste();
        if (listener != null) {
            listener.onLassoCancelled();
        }
    }

    /** Ends the selection and repaints. Caller fires {@link Listener#onLassoCancelled}. */
    private void dismissSelectionForPaste() {
        Selection s = selection;
        if (s == null) {
            return;
        }
        removeCallbacks(dragFrame);
        boolean needFull = spansMultipleSlices(s);
        clearSelectionGc(needFull, touchedArea(s));
    }

    /** Drop the selection, GC-repaint, pen back on with live ink waiting for that repaint (leave-lasso spine). */
    private void clearSelectionGc(boolean needFull, RectF dirty) {
        scheduleResume();
        endSelection();
        requestGc(needFull, dirty);
        syncRaw();
    }

    private void requestGc(boolean needFull, RectF dirty) {
        if (needFull) {
            requestFrame(true, null, UpdateMode.GC);
        } else {
            requestFrame(false, dirty, UpdateMode.GC);
        }
    }

    /** Sprite and bases are not recycled: a queued frame may still draw them. The caller syncs the pen. */
    private void endSelection() {
        selection = null;
    }

    boolean hasClipboard() {
        return !clipboard.isEmpty();
    }

    /** Clears the in-app lasso clipboard (Notes “Clear clipboard”). */
    void clearClipboard() {
        clipboard = new ArrayList<>();
    }

    /** Deep-copies the current selection into the clipboard. False when nothing is selected. */
    boolean copySelection() {
        Selection s = selection;
        if (s == null) {
            return false;
        }
        ArrayList<InkRenderer.InkStroke> picked = selectedStrokes(s);
        if (picked.isEmpty()) {
            return false;
        }
        clipboard = new ArrayList<>(picked.size());
        for (InkRenderer.InkStroke stroke : picked) {
            clipboard.add(stroke.duplicated(0f, 0f));
        }
        return true;
    }

    /** Copies then deletes. */
    boolean cutSelection() {
        if (!copySelection()) {
            return false;
        }
        return deleteSelection();
    }

    /** Removes the selected strokes. */
    boolean deleteSelection() {
        Selection s = selection;
        if (s == null) {
            return false;
        }
        removeCallbacks(dragFrame);
        boolean needFull = spansMultipleSlices(s);
        RectF dirty = touchedArea(s);
        NotebookPaper paper = s.page.paper();
        ArrayList<InkRenderer.InkStroke> removed = selectedStrokes(s);
        if (paper == null || removed.isEmpty()) {
            clearSelectionGc(true, null);
            if (listener != null) {
                listener.onLassoCancelled();
            }
            return false;
        }
        paper.deleteIds(s.ids);
        invalidatePaperRegion(paper, new RectF(s.bounds));
        clearSelectionGc(needFull, dirty);
        history.record(InkHistory.Edit.of(InkHistory.Part.paperRemoved(s.page, removed)));
        historyChanged();
        notifyChanged(s.page);
        if (listener != null) {
            listener.onLassoCancelled();
        }
        return true;
    }

    /**
     * Pastes the clipboard as new strokes near the viewport center. Keeps
     * writing unblocked: selection is cleared first if one is up.
     */
    boolean pasteClipboard() {
        if (clipboard.isEmpty() || shown.isEmpty()) {
            return false;
        }
        float destCx = surfaceView.getWidth() * 0.5f;
        float destCy = surfaceView.getHeight() * 0.5f;
        return pasteClipboardAt(destCx, destCy);
    }

    /**
     * Pastes so the clipboard bounds are centered on {@code (surfaceX, surfaceY)}
     * in surface coordinates (converted to paper with the current scroll).
     */
    boolean pasteClipboardAt(float surfaceX, float surfaceY) {
        if (clipboard.isEmpty() || shown.isEmpty()) {
            return false;
        }
        if (selection != null) {
            cancelSelection();
        }
        if (!onPaper(shown)) {
            return false;
        }
        return pasteOnPaperAt(shown.paperX(surfaceX), shown.paperY(surfaceY));
    }

    private boolean pasteOnPaperAt(float paperX, float paperY) {
        Board page = shown.page(0);
        NotebookPaper paper = page.paper();
        if (paper == null) {
            return false;
        }
        RectF src = Lasso.boundsOf(clipboard);
        float dx = paperX - src.centerX();
        float dy = paperY - src.centerY();
        ArrayList<InkRenderer.InkStroke> placed = new ArrayList<>(clipboard.size());
        for (InkRenderer.InkStroke stroke : clipboard) {
            InkRenderer.InkStroke copy = stroke.duplicated(dx, dy);
            paper.appendStroke(copy);
            placed.add(copy);
        }
        RectF touched = new RectF(src);
        touched.offset(dx, dy);
        invalidatePaperRegion(paper, touched);
        history.record(InkHistory.Edit.of(InkHistory.Part.paperAdded(page, placed)));
        historyChanged();
        redrawAll();
        notifyChanged(page);
        return true;
    }

    private ArrayList<InkRenderer.InkStroke> selectedStrokes(Selection s) {
        ArrayList<InkRenderer.InkStroke> picked = new ArrayList<>();
        NotebookPaper paper = s.page.paper();
        if (paper == null) {
            return picked;
        }
        for (InkRenderer.InkStroke stroke : paper.strokes()) {
            if (s.ids.contains(stroke.id)) {
                picked.add(stroke);
            }
        }
        return picked;
    }

    /** Live ink paints again {@link #RENDER_RESUME_MS} after the repaint queued next. */
    private void scheduleResume() {
        main.removeCallbacks(resumeRender);
        resumePending = true;
        main.postDelayed(resumeRender, RENDER_RESUME_MS);
    }

    private void cancelResume() {
        main.removeCallbacks(resumeRender);
        resumePending = false;
    }

    private void onResumeRender() {
        resumePending = false;
        syncRaw();
    }

    private static boolean onPaper(InkViewport view) {
        return view != null && !view.isEmpty() && view.page(0).paper() != null;
    }

    private static int pageWidthOf(List<Board> pages) {
        return pages != null && !pages.isEmpty() && pages.get(0).paper() != null
                ? pages.get(0).paper().pageWidth : NotebookPaper.PAGE_WIDTH;
    }

    /** Surface points onto the notebook. With no gap, content y is paper y. */
    private static ArrayList<TouchPoint> toPaper(List<TouchPoint> surface, InkViewport view) {
        ArrayList<TouchPoint> copy = InkRenderer.copyPoints(surface);
        for (TouchPoint point : copy) {
            point.x = view.paperX(point.x);
            point.y = view.paperY(point.y);
        }
        return copy;
    }

    private void addPaperStroke(List<TouchPoint> points, InkViewport drawnOn) {
        int index = drawnOn.pageIndexAt(points.get(0).y);
        if (index < 0) {
            return;
        }
        Board page = drawnOn.page(index);
        NotebookPaper paper = page.paper();
        ArrayList<TouchPoint> paperPoints = toPaper(points, drawnOn);
        InkRenderer.InkStroke stroke = InkRenderer.strokeAtWidth(paperPoints, penWidth);
        paper.appendStroke(stroke);
        history.record(InkHistory.Edit.of(InkHistory.Part.paperAdded(page, stroke)));
        historyChanged();
        // Paint into cached slice bitmaps (same as non-paper). Do not drop every
        // visible slice — that forced a full-sheet rebuild on pen-up (~seconds on
        // a dense notebook) and made color ink look delayed when live overlay
        // was blank without Color CU.
        paintStrokeOntoPaperCaches(drawnOn, paper, stroke);
        notifyChanged(page);
    }

    private void erasePaper(List<TouchPoint> eraserPath, InkViewport view) {
        NotebookPaper paper = view.page(0).paper();
        int index = view.pageIndexAt(eraserPath.get(0).y);
        Board page = view.page(index < 0 ? 0 : index);
        List<TouchPoint> path = toPaper(eraserPath, view);
        ArrayList<InkRenderer.InkStroke> removed = new ArrayList<>();
        for (InkRenderer.InkStroke stroke : new ArrayList<>(paper.strokes())) {
            if (InkRenderer.hits(stroke, path)) {
                removed.add(stroke);
            }
        }
        if (removed.isEmpty()) {
            return;
        }
        ArrayList<String> ids = new ArrayList<>(removed.size());
        RectF touched = new RectF(removed.get(0).bounds);
        for (InkRenderer.InkStroke stroke : removed) {
            ids.add(stroke.id);
            touched.union(stroke.bounds);
        }
        paper.deleteIds(ids);
        history.record(InkHistory.Edit.of(InkHistory.Part.paperRemoved(page, removed)));
        historyChanged();
        invalidatePaperRegion(paper, touched);
        float k = view.layout.scale;
        requestFrame(false, new RectF(touched.left * k, view.surfaceY(touched.top),
                touched.right * k, view.surfaceY(touched.bottom)), UpdateMode.HAND_WRITING_REPAINT_MODE);
        notifyChanged(page);
    }

    private void finishPaperLasso(List<TouchPoint> outline, InkViewport drawnOn) {
        List<TouchPoint> paperOutline = toPaper(outline, drawnOn);
        NotebookPaper paper = drawnOn.page(0).paper();
        runSelect(() -> selectOnPaper(paper, paperOutline));
    }

    private void selectOnPaper(NotebookPaper paper, List<TouchPoint> outline) {
        if (selection != null || shown.isEmpty() || shown.page(0).paper() != paper) {
            reportLasso(0);
            return;
        }
        List<InkRenderer.InkStroke> picked = Lasso.select(paper.strokes(), outline);
        if (picked.isEmpty()) {
            reportLasso(0);
            return;
        }
        reportLasso(beginSelection(shown.page(0), picked) ? picked.size() : 0);
    }

    /**
     * Builds page bases for every on-screen slice (and any slice the selection
     * bounds touch) that is still missing. Selected strokes are punched out so
     * the sprite is the only copy while dragging across the dashed mark.
     */
    private void ensureSliceBases(Selection s) {
        if (s == null || s.sliceBases == null || shown.isEmpty()) {
            return;
        }
        int width = surfaceView.getWidth();
        if (width <= 0) {
            return;
        }
        int first = shown.firstVisible();
        int last = shown.lastVisible(surfaceView.getHeight());
        RectF moved = new RectF(s.bounds);
        moved.offset(s.dx, s.dy);
        for (int i = 0; i < shown.layout.size(); i++) {
            Board slice = shown.page(i);
            float top = slice.paperOrigin();
            float bottom = top + shown.layout.heights[i];
            boolean visible = i >= first && i <= last;
            boolean touched = moved.bottom >= top && moved.top < bottom
                    || s.bounds.bottom >= top && s.bounds.top < bottom;
            if (!visible && !touched) {
                continue;
            }
            if (s.sliceBases.containsKey(slice.id)) {
                continue;
            }
            s.sliceBases.put(slice.id, renderSlice(slice, width, shown.surfaceHeight(i), s.ids));
        }
    }


    private void commitPaperSelection(Selection s) {
        removeCallbacks(dragFrame);
        float dx = s.dx;
        float dy = s.dy;
        boolean needFull = spansMultipleSlices(s);
        RectF dirty = touchedArea(s);
        NotebookPaper paper = s.page.paper();
        Set<String> ids = s.ids;
        if (paper == null) {
            clearSelectionGc(true, null);
            if (listener != null) {
                listener.onLassoCancelled();
            }
            return;
        }
        if (dx == 0f && dy == 0f) {
            // Lift inside the box without moving: stay selected (Notes).
            reseatSelection(s, 0f, 0f);
            requestGc(needFull, dirty);
            return;
        }
        // Translate while the sprite is still up, then reseat the selection at
        // the drop point. Dropping the selection here used to force a re-lasso
        // for every reposition (Elton v75).
        paper.translate(ids, dx, dy);
        RectF touchedPaper = new RectF(s.bounds);
        touchedPaper.union(s.bounds.left + dx, s.bounds.top + dy, s.bounds.right + dx, s.bounds.bottom + dy);
        invalidatePaperRegion(paper, touchedPaper);
        reseatSelection(s, dx, dy);
        // Multi-slice commits (origin or destination) repaint the whole surface.
        requestGc(needFull || spansMultipleSlices(s), dirty);
        history.record(InkHistory.Edit.of(InkHistory.Part.paperShifted(s.page, ids, dx, dy)));
        historyChanged();
        notifyChanged(s.page);
        if (listener != null) {
            listener.onLassoMoved(new Lasso.Move(s.page, dx, dy));
        }
    }

    /**
     * Draw one new stroke into every on-screen slice cache it meets. Slices
     * without a cache are left alone; {@link #bitmapFor} rebuilds them on the
     * next frame.
     */
    private void paintStrokeOntoPaperCaches(InkViewport view, NotebookPaper paper,
            InkRenderer.InkStroke stroke) {
        if (view == null || paper == null || stroke == null) {
            return;
        }
        RectF bounds = stroke.bounds;
        for (int i = 0; i < view.layout.size(); i++) {
            Board each = view.page(i);
            if (each.paper() != paper) {
                continue;
            }
            float top = each.paperOrigin();
            float bottom = top + view.layout.heights[i];
            if (bounds.bottom < top || bounds.top >= bottom) {
                continue;
            }
            Bitmap cached = bitmaps.get(each.id);
            if (cached == null || cached.isRecycled()) {
                continue;
            }
            Canvas canvas = new Canvas(cached);
            canvas.save();
            canvas.clipRect(0, 0, cached.getWidth(), cached.getHeight());
            canvas.scale(view.layout.scale, view.layout.scale);
            canvas.translate(0f, -each.paperOrigin());
            InkRenderer.draw(canvas, paint, stroke);
            canvas.restore();
        }
    }

    /**
     * Drop cached bitmaps only for slices that meet {@code paperBounds}. A lasso
     * move used to clear every page in the notebook, forcing a full-sheet rebuild.
     */
    private void invalidatePaperRegion(NotebookPaper paper, RectF paperBounds) {
        if (paper == null || paperBounds == null) {
            return;
        }
        for (int i = 0; i < shown.layout.size(); i++) {
            Board each = shown.page(i);
            if (each.paper() != paper) {
                continue;
            }
            float top = each.paperOrigin();
            float bottom = top + shown.layout.heights[i];
            if (paperBounds.bottom >= top && paperBounds.top < bottom) {
                invalidatePage(each.id);
            }
        }
    }

    /** One slice of the paper, drawn in the slice's own bitmap. Main-thread / cache miss path. */
    private Bitmap renderSlice(Board page, int width, int height, Set<String> exclude) {
        paintedPageIds.add(page.id);
        if (page.paper() == null) {
            Bitmap blank = Bitmap.createBitmap(Math.max(1, width), Math.max(1, height), Bitmap.Config.ARGB_8888);
            blank.eraseColor(Color.WHITE);
            return blank;
        }
        ArrayList<InkRenderer.InkStroke> rest = new ArrayList<>();
        for (InkRenderer.InkStroke stroke : page.paper().touching(page.sliceIndex())) {
            if (exclude == null || !exclude.contains(stroke.id)) {
                rest.add(stroke);
            }
        }
        return renderPaperSnapshot(rest, width, height, page.paperOrigin(), shown.layout.scale);
    }

    /**
     * Any thread: draw a paper-slice snapshot, {@code paperOrigin} at the top and
     * {@code scale} surface pixels per paper pixel (same geometry as {@link #renderSlice}).
     * {@code strokes} must not change while this runs.
     */
    static Bitmap renderPaperSnapshot(List<InkRenderer.InkStroke> strokes, int width, int height,
            float paperOrigin, float scale) {
        Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        ink.setStyle(Paint.Style.STROKE);
        ink.setColor(Color.BLACK);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        Bitmap bitmap = Bitmap.createBitmap(Math.max(1, width), Math.max(1, height), Bitmap.Config.ARGB_8888);
        bitmap.eraseColor(Color.WHITE);
        Canvas canvas = new Canvas(bitmap);
        canvas.save();
        canvas.clipRect(0, 0, width, height);
        canvas.scale(scale, scale);
        canvas.translate(0f, -paperOrigin);
        InkRenderer.drawAll(canvas, ink, strokes);
        canvas.restore();
        return bitmap;
    }

    /**
     * Off the UI thread: one Ready slice at page width × height (downscaled when
     * over {@link InkViewport#MAX_SHARE_PIXELS}) → {@code cacheDir/share/page-*.png}.
     * Read-only on {@code strokes}; does not touch paper / sync.
     */
    static File writeSharePng(File cacheDir, String pageId, List<InkRenderer.InkStroke> strokes,
            int pageWidth, int pageHeight, float paperOrigin) throws IOException {
        float scale = InkViewport.shareScale(pageWidth, pageHeight);
        // Floor so width×height stays ≤ MAX_SHARE_PIXELS (round can push over).
        int width = Math.max(1, (int) (pageWidth * scale));
        int height = Math.max(1, (int) (pageHeight * scale));
        Bitmap bitmap = renderPaperSnapshot(strokes, width, height, paperOrigin, scale);
        try {
            File dir = new File(cacheDir, "share");
            if (!dir.isDirectory() && !dir.mkdirs()) {
                throw new IOException("share cache");
            }
            File file = new File(dir, "page-" + pageId + ".png");
            try (FileOutputStream out = new FileOutputStream(file)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw new IOException("png");
                }
            }
            return file;
        } finally {
            bitmap.recycle();
        }
    }

    private static final class Selection {
        final Board page;
        final Set<String> ids;
        /** Sprite position in paper coordinates before the drag. */
        final RectF bounds;
        final Bitmap sprite;
        float dx;
        float dy;
        Map<String, Bitmap> sliceBases;
        boolean sawDown;
        boolean dragging;
        float downX;
        float downY;
        /** {@link InkViewport#scrollY} at ACTION_DOWN. */
        int scrollAtDown;
        RectF drawnBox;

        Selection(Board page, Set<String> ids, RectF bounds, Bitmap sprite) {
            this.page = page;
            this.ids = ids;
            this.bounds = bounds;
            this.sprite = sprite;
        }
    }

    private void updateExcludeRects() {
        excludeRects.clear();
        excludeRects.addAll(extraExcludeRects);
        syncRaw();
    }

    private Rect canvasLimit() {
        Rect limit = new Rect();
        surfaceView.getLocalVisibleRect(limit);
        if (limit.isEmpty()) {
            limit.set(0, 0, Math.max(surfaceView.getWidth(), 1), Math.max(surfaceView.getHeight(), 1));
        }
        return limit;
    }
}

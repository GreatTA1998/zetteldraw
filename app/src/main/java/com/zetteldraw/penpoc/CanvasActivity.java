package com.zetteldraw.penpoc;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.DashPathEffect;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.InsetDrawable;
import android.graphics.drawable.LayerDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.format.DateUtils;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

import androidx.core.content.FileProvider;

import com.zetteldraw.penpoc.data.BoardRepository;
import com.zetteldraw.penpoc.data.InkCompaction;
import com.zetteldraw.penpoc.data.NotebookPaper;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
import com.zetteldraw.penpoc.data.SyncStore;
import com.zetteldraw.penpoc.data.ZettelData;
import com.zetteldraw.penpoc.data.db.ZettelDatabase;
import com.zetteldraw.penpoc.nav.CollectionNav;
import com.zetteldraw.penpoc.nav.CollectionOpen;
import com.zetteldraw.penpoc.sync.CloudBackup;
import com.zetteldraw.penpoc.sync.GoogleAuth;
import com.zetteldraw.penpoc.sync.PrepareGate;
import com.zetteldraw.penpoc.sync.PrepareOutcome;
import com.zetteldraw.penpoc.sync.SyncClient;
import com.zetteldraw.penpoc.sync.SyncConfig;
import com.zetteldraw.penpoc.sync.SyncEngine;
import com.zetteldraw.penpoc.sync.SyncScheduler;
import com.zetteldraw.penpoc.sync.SyncUserCopy;
import com.zetteldraw.penpoc.pagerecord.PageRecordController;
import com.zetteldraw.penpoc.pagerecord.PageRecordSession;
import com.zetteldraw.penpoc.pagerecord.PageRecordState;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One compact top bar: Scratchpad icon | notebook chip | undo/redo |
 * pen/eraser/lasso | settings. Chip and Scratchpad: select when inactive,
 * else toggle the shared hierarchy menu (anchor unchanged). Underline is
 * Scratchpad XOR chip. No strip, child bars, or bar +. Long-press the chip
 * for Rename / Place / Delete. Link / Reorder keep the bottom Confirm/Cancel
 * snackbar. Each collection is a continuous vertical scroll of its pages.
 */
public final class CanvasActivity extends Activity {
    private static final long SCROLL_SETTLE_MS = 160;
    private static final int REQ_RECORD_AUDIO = 4401;
    private static final String SCRATCHPAD = "scratchpad";
    private static final String PREFS = "canvas";
    /** Most recently opened normal notebook — chip label while on Scratchpad. */
    private static final String PREF_LAST_NOTEBOOK = "lastNotebookId";
    /** Re-open Settings after {@link #recreate()} when UI size changes. */
    private static final String PREF_REOPEN_SETTINGS = "reopenSettings";
    /** Pending Record start after mic permission dialog. */
    private PageSlot pendingRecordSlot;
    /**
     * Scroll intent lives in {@link CollectionNav} (Y only — not page count).
     * Length SoT is Ready ink-log via the repository. Remember via
     * {@link #effectiveScrollY()}, never a ScrollView that has not yet applied
     * {@link #pendingScrollY}. See docs/ink-sot-rewrite.md.
     */
    private BoardRepository repository;
    private CollectionNav collectionNav;
    private String collectionId = SCRATCHPAD;
    /** Last opened notebook; null until one is chosen or when none exist. */
    private String notebookId;

    private FrameLayout root;
    private FrameLayout drawingArea;
    /** In-window menu or form (Move, notebook menu, name, delete confirm). */
    private FrameLayout overlay;
    /** Blocks double-tap Prepare transfer / Compact &amp; back-up while a pass is already running. */
    private final AtomicBoolean prepareTransferInFlight = new AtomicBoolean(false);
    private final AtomicBoolean cloudRestoreInFlight = new AtomicBoolean(false);
    private final AtomicBoolean compactInFlight = new AtomicBoolean(false);
    /** Blocks overlapping page-share renders. */
    private final AtomicBoolean shareInFlight = new AtomicBoolean(false);
    /** Page-video export; isolated from ink/sync. */
    private final AtomicBoolean pageRecordInFlight = new AtomicBoolean(false);
    private final PageRecordController pageRecord = new PageRecordController();
    /** Bumped each time Settings opens so a stale Prepare callback cannot mutate old views. */
    private int settingsGeneration;
    private LinearLayout topBar;
    /**
     * Bottom strip for Link / Reorder Confirm/Cancel. Floated on {@link #root},
     * not folded into the compact top nav. Move and Place under use the shared
     * notebook hierarchy menu instead.
     */
    private LinearLayout modeBar;
    private TextView modeText;
    private Button modeConfirm;
    /**
     * Post-delete undo chip (Material-style). Separate from Link/Reorder
     * {@link #modeBar} Confirm/Cancel — real delete holds one Undo payload.
     */
    private LinearLayout deleteUndoBar;
    private TextView deleteUndoText;
    private Button deleteUndoButton;
    /** Timeout / dismiss commits the deferred tear (does not undo). */
    private final Runnable clearDeleteUndo = this::commitDeleteUndo;
    /** Soft Ready-size tip reuses {@link #deleteUndoBar} (text only, no Undo). */
    private final SoftLimitGate softLimitGate = new SoftLimitGate();
    private boolean softLimitShowing;
    private final Runnable clearSoftLimit = this::hideSoftLimitChip;
    /**
     * Notes-like floating pill above the lasso selection (Cut / Copy / Delete,
     * optional Paste). Parent is {@link #root} (same overlay layer as
     * {@link #modeBar}) so it paints above the Onyx SurfaceView.
     */
    private LinearLayout lassoMenu;
    private Button lassoCutButton;
    private Button lassoCopyButton;
    private Button lassoDeleteButton;
    private Button lassoPasteButton;
    /** Page the Link control was pressed on. Null when linking is closed. */
    private String linkSourceId;
    /** "notebook k" captured from the slot on screen. Not looked up again. */
    private String linkSourceRef;
    /** Page the Reorder control was pressed on. Null when reorder is closed. */
    private String reorderSourceId;
    private String reorderSourceRef;
    /** Notebook id of the reorder source ({@code null} = Scratchpad). */
    private String reorderSourceNotebookId;
    private PageInkView inkView;
    private PageScroller scroller;
    private LinearLayout pageColumn;
    private TextView sotBanner;
    /** Full-width control under the last real page (or alone when empty). */
    private Button createPageButton;
    private ImageButton scratchpadTab;
    /** Real notebook name (MRU on Scratchpad); tap toggles hierarchy switcher. */
    private Button activeNotebookButton;
    private ImageButton penButton;
    private ImageButton eraserButton;
    private ImageButton lassoButton;
    private ToolController tools;
    private ImageButton settingsButton;
    private ImageButton undoButton;
    private ImageButton redoButton;
    private final ArrayList<PageSlot> slots = new ArrayList<>();
    /** Top of each slot in scroller pixels, plus the column bottom. */
    private int[] slotTops = new int[0];
    /** Scroller pixels per page pixel for the slots on screen ({@link InkViewport#scaleFor}). */
    private float pageScale = 1f;
    /** Open notebook page width; {@link Integer#MAX_VALUE} until a sheet is shown. */
    private int pageWidthCap = Integer.MAX_VALUE;
    /** Uncapped content width — creating-device page width for new sheets. */
    private int hostWidth;

    /** The drawing area minus the gap; 0 until the first layout. Pages are as tall as their notebook's slices. */
    private volatile int pageHeight;
    /** Last root window height — layout resize gate only (not ink migration). */
    private volatile int legacyPageHeight;
    private int pageGap;
    private boolean scrolling;
    private boolean pagesLoaded;
    private int pendingScrollY = -1;
    /** Not-Ready / empty / failed open retries on this interval until shown or superseded. */
    private static final long LOAD_RETRY_MS = 1_000;
    private static final String TAG = "zd-canvas";
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable remoteChanged = this::onRemoteChange;
    /** The page list on screen, for re-laying it out when the page height changes. */
    private List<Board> currentPages;
    private Integer pendingKeepScroll;
    private List<BoardRepository.NotebookInfo> shownNotebooks;
    /** Switcher Archive filter; cleared when the overlay dismisses. */
    private boolean archiveView;
    /** Selected notebook and its ancestors, root first. Empty on the Scratchpad. */
    private final ArrayList<String> trail = new ArrayList<>();
    /** Bumped by every page-list load; a background load whose number is stale is dropped. */
    private int loadGeneration;
    private int shownGeneration;
    private boolean firstListShown;
    private final Runnable scrollSettled = this::onScrollSettled;

    @Override
    protected void attachBaseContext(Context newBase) {
        // Normal+bold-off = identity. Else font>density and optional bold (see UiScale).
        // Ink page gap uses system density (see onCreate) so page-space geometry stays put.
        super.attachBaseContext(UiScale.wrap(newBase));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LaunchLog.mark("screen created" + (savedInstanceState != null ? " (restored)" : ""));
        // Debug smoke: synthetic strokes → page-record/ MP4s (never writes .zdl).
        if (BuildConfig.DEBUG && getIntent().getBooleanExtra("zd_page_record_smoke", false)) {
            UiExecutors.renderer.execute(() -> {
                String result = com.zetteldraw.penpoc.pagerecord.PageRecordSmoke.run(this);
                Log.i(TAG, "page-record smoke: " + result);
                main.post(() -> showFeedback("page-record smoke: " + result, 8_000));
            });
        }
        UiClick.warm(this);
        repository = ZettelData.repository(this);
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        collectionNav = new CollectionNav(prefs);
        // Unscaled system density: page gap is ink-adjacent layout, not chrome.
        pageGap = Math.round(24 * Resources.getSystem().getDisplayMetrics().density);
        // Restored after inkView is created below.

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.WHITE);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        // Margin beside the page on screens wider than it.
        column.setBackgroundColor(Color.rgb(0xE6, 0xE6, 0xE6));
        root.addView(column, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT));

        topBar = buildTopBar();
        topBar.setBackgroundColor(Color.WHITE);
        topBar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateExcludeRects());
        column.addView(topBar, matchWrap());
        sotBanner = new TextView(this);
        sotBanner.setTextColor(Color.BLACK);
        sotBanner.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        sotBanner.setPadding(dp(12), dp(6), dp(12), dp(6));
        sotBanner.setBackgroundColor(Color.rgb(0xEE, 0xEE, 0xEE));
        sotBanner.setVisibility(View.GONE);
        column.addView(sotBanner, matchWrap());
        column.addView(rule(), ruleLp());

        drawingArea = new FrameLayout(this) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                hostWidth = MeasureSpec.getSize(widthSpec);
                int width = Math.min(hostWidth, pageWidthCap);
                super.onMeasure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), heightSpec);
            }
        };
        LinearLayout.LayoutParams areaLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        areaLp.gravity = Gravity.CENTER_HORIZONTAL;
        column.addView(drawingArea, areaLp);

        // Floating mode chip overlays the window; it is not inserted into the top column.
        modeBar = buildModeBar();
        FrameLayout.LayoutParams modeLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        modeLp.gravity = Gravity.BOTTOM;
        modeLp.leftMargin = dp(10);
        modeLp.rightMargin = dp(10);
        modeLp.bottomMargin = dp(12);
        root.addView(modeBar, modeLp);
        deleteUndoBar = buildDeleteUndoBar();
        FrameLayout.LayoutParams undoLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        undoLp.gravity = Gravity.BOTTOM | Gravity.START;
        undoLp.leftMargin = dp(10);
        undoLp.bottomMargin = dp(12);
        root.addView(deleteUndoBar, undoLp);
        lassoMenu = buildLassoMenu();
        FrameLayout.LayoutParams lassoLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lassoLp.gravity = Gravity.TOP | Gravity.START;
        root.addView(lassoMenu, lassoLp);

        inkView = new PageInkView(this);
        tools = new ToolController(inkView, new ToolController.Host() {
            @Override
            public void styleToolButton(ImageButton button, boolean selected) {
                styleTool(button, selected);
            }

            @Override
            public void onAfterToolChanged(PageInkView.Tool tool) {
                afterToolChanged(tool);
            }
        });
        inkView.setListener(new PageInkView.Listener() {
            @Override
            public void onPageChanged(Board page) {
                if (nonWriterFrozen()) {
                    return;
                }
                // New ink ends the delete Undo window: Undo would otherwise
                // restore the pre-tear sheet and drop this edit.
                commitDeleteUndo();
                repository.saveInk(page);
                PageSlot slot = slotFor(page.id);
                // Wipe/delete/trim can change Ready slice count; reload when lists disagree.
                if (slot != null && !loading()
                        && pagesIn(collectionId).size() != slots.size()) {
                    reloadPages(effectiveScrollY());
                }
            }

            @Override
            public void onLassoSelected(int selected) {
                if (selected == 0) {
                    hideLassoMenu();
                } else {
                    showLassoMenu();
                }
            }

            @Override
            public void onLassoMoved(Lasso.Move move) {
                // Selection stays active after a move (Notes): keep the floating
                // menu and drag handles until tap-outside / dismiss / tool change.
                // Stay on Lasso — do not force Pen (v59).
                if (inkView != null && inkView.hasSelection()) {
                    positionLassoMenu();
                } else {
                    hideLassoMenu();
                }
            }

            @Override
            public void onLassoCancelled() {
                hideLassoMenu();
            }

            @Override
            public void onHistoryChanged() {
                runOnUiThread(CanvasActivity.this::syncHistory);
            }

            @Override
            public void onSelectionBoundsChanged() {
                positionLassoMenu();
            }
        });
        drawingArea.addView(inkView, matchMatch());

        scroller = new PageScroller(this);
        scroller.setStylusTarget(inkView);
        scroller.setListener(this::onScrolled);
        scroller.setPasteLongPressListener(this::onPasteLongPress);
        pageColumn = new LinearLayout(this);
        pageColumn.setOrientation(LinearLayout.VERTICAL);
        createPageButton = new Button(this, null, android.R.attr.borderlessButtonStyle);
        // Same full-width block; visible mark is "+" (label kept for a11y).
        createPageButton.setText(R.string.create_new_page_mark);
        createPageButton.setContentDescription(getString(R.string.create_new_page));
        createPageButton.setAllCaps(false);
        createPageButton.setTextColor(Color.BLACK);
        createPageButton.setTextSize(TypedValue.COMPLEX_UNIT_SP, 28);
        createPageButton.setGravity(Gravity.CENTER);
        createPageButton.setMinHeight(dp(56));
        createPageButton.setPadding(dp(12), dp(14), dp(12), dp(14));
        // No top stroke — clashes with the dashed page separator above the button.
        createPageButton.setBackground(createNewPageButtonBackground());
        // Same onTap path as page chrome: ambient DOWN + click; TouchHelper hole below.
        onTap(createPageButton, v -> onCreateNewPage());
        createPageButton.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateExcludeRects());
        pageColumn.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if (pendingScrollY < 0) {
                updateExcludeRects();
                return;
            }
            int target = pendingScrollY;
            // Keep pending until scrollTo runs so leave/reflow still see the
            // intended Y (ScrollView may read 0 until then).
            scroller.post(() -> {
                if (pendingScrollY != target) {
                    return; // superseded by a newer layoutPages target
                }
                scroller.scrollTo(0, toScroll(target));
                pendingScrollY = -1;
                inkView.setContentScrollY(scroller.getScrollY());
                refreshModeBar();
                updateExcludeRects();
            });
        });
        scroller.addView(pageColumn, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));
        drawingArea.addView(scroller, matchMatch());

        drawingArea.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> onDrawingAreaLaidOut());

        // API 35 enforces edge-to-edge. The theme opts out so the fullscreen window stays
        // the pre-35 size. If that opt-out is ignored, pad the root by the system bars so
        // the notebook chrome is not covered and page height still matches the visible area.
        if (Build.VERSION.SDK_INT >= 35) {
            root.setOnApplyWindowInsetsListener((v, insets) -> {
                Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return WindowInsets.CONSUMED;
            });
        }

        setContentView(root);
        repository.addRemoteChangeListener(remoteChanged);
        tools.bind(penButton, eraserButton, lassoButton, topBar);
        tools.setTool(PageInkView.Tool.PEN);
        syncHistory();
        // (1) App shell only. Default selection = Scratchpad chrome; no open yet.
        // (2) First real page height → openScratchpad — exact same path as tapping it.
        //     Restore freeze: loading shell instead (no blank canvas / pen).
        styleTabs();
        inkView.setLive(true);
        maybeEnterRestoreFreeze();
        if (prefs.getBoolean(PREF_REOPEN_SETTINGS, false)) {
            prefs.edit().putBoolean(PREF_REOPEN_SETTINGS, false).apply();
            root.post(this::showSettings);
        }
    }

    /**
     * Page height follows the drawing area: recomputed on every size change,
     * not fixed by the first layout. Sizes too small to hold a page are ignored.
     * First real size opens the default selection via the shared tap path.
     */
    private void onDrawingAreaLaidOut() {
        int area = drawingArea.getHeight();
        int window = root.getHeight();
        if (area <= pageGap * 2 || window <= 0) {
            return;
        }
        int next = Math.min(window, area - pageGap);
        // The mode strip floats on root; it does not shrink the drawing area.
        if (next == pageHeight && window == legacyPageHeight
                && InkViewport.scaleFor(drawingArea.getWidth(), openPageWidth()) == pageScale) {
            return;
        }
        boolean first = pageHeight == 0;
        pageHeight = next;
        legacyPageHeight = window;
        main.post(() -> {
            if (isDestroyed()) {
                return;
            }
            if (first) {
                if (restoreFrozen()) {
                    enterRestoreShell(getString(R.string.settings_restore_frozen));
                    resumeCloudRestoreIfNeeded();
                } else if (loading()) {
                    // Rare: user tapped a tab before height; finish that shared open.
                    startLoad(collectionId, pendingKeepScroll, false);
                } else {
                    // Boot default: exact same select/open as tapping Scratchpad.
                    openScratchpad(null);
                }
            } else if (currentPages != null && !loading() && !restoreFrozen()) {
                // Hold place across a size change; pending target wins over ScrollView lag.
                startLoad(collectionId, effectiveScrollY(), false);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        inkView.resumeLive();
        refreshWriterLease();
        applySotChrome();
    }

    @Override
    protected void onPause() {
        rememberOpenScroll();
        commitDeleteUndo();
        inkView.pauseLive();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        commitDeleteUndo();
        repository.removeRemoteChangeListener(remoteChanged);
        scroller.removeCallbacks(scrollSettled);
        inkView.close();
        super.onDestroy();
    }

    /**
     * Top bar. {@link UiScale.Size#NORMAL}: chip + tools as siblings (no
     * navbar status text). Large/Larger flex the chip and scroll the tool
     * strip so every control stays reachable.
     */
    private LinearLayout buildTopBar() {
        LinearLayout bar = row(Gravity.CENTER_VERTICAL);
        scratchpadTab = iconButton(R.drawable.ic_scratchpad, R.string.scratchpad);
        onTap(scratchpadTab, v -> {
            if (SCRATCHPAD.equals(collectionId)) {
                showHierarchySwitcherMenu();
            } else {
                openScratchpad(null);
            }
        });
        bar.addView(scratchpadTab, iconLp(0));
        bar.addView(rule(), barDividerLp());

        activeNotebookButton = tinyButton("", 16);
        activeNotebookButton.setContentDescription(getString(R.string.switch_notebook));
        activeNotebookButton.setAllCaps(false);
        activeNotebookButton.setSingleLine(true);
        activeNotebookButton.setEllipsize(TextUtils.TruncateAt.END);
        activeNotebookButton.setMaxWidth(dp(220));
        activeNotebookButton.setMinHeight(dp(48));
        activeNotebookButton.setMinimumHeight(dp(48));
        activeNotebookButton.setPadding(dp(10), 0, dp(10), 0);
        activeNotebookButton.setStateListAnimator(null);
        onTap(activeNotebookButton, v -> showNotebookSwitcher());
        activeNotebookButton.setOnLongClickListener(v -> {
            String open = notebookKey(collectionId);
            if (open != null) {
                showNotebookMenu(open);
                return true;
            }
            return false;
        });

        undoButton = iconButton(R.drawable.ic_undo, R.string.undo);
        redoButton = iconButton(R.drawable.ic_redo, R.string.redo);
        penButton = iconButton(R.drawable.ic_tool_pen, R.string.pen);
        eraserButton = iconButton(R.drawable.ic_tool_eraser, R.string.eraser);
        lassoButton = iconButton(R.drawable.ic_tool_lasso, R.string.lasso);
        onTap(undoButton, v -> inkView.undo());
        onTap(redoButton, v -> inkView.redo());
        onTap(penButton, v -> {
            dismissOverlay();
            if (tools.tool() == PageInkView.Tool.PEN) {
                tools.reassert();
            } else {
                tools.setTool(PageInkView.Tool.PEN);
            }
        });
        onTap(eraserButton, v -> {
            dismissOverlay();
            tools.setTool(PageInkView.Tool.ERASER);
        });
        onTap(lassoButton, v -> {
            dismissOverlay();
            tools.setTool(PageInkView.Tool.LASSO);
        });
        settingsButton = iconButton(R.drawable.ic_settings, R.string.settings);
        onTap(settingsButton, v -> toggleSettings());

        boolean classic = UiScale.load(this) == UiScale.Size.NORMAL;
        LinearLayout strip = classic ? bar : row(Gravity.CENTER_VERTICAL);
        // Chip fills the gap where the old navbar hint lived.
        bar.addView(activeNotebookButton, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        strip.addView(undoButton, iconLp(0));
        strip.addView(redoButton, iconLp(4));
        strip.addView(rule(), barDividerLp());
        strip.addView(penButton, iconLp(0));
        strip.addView(eraserButton, iconLp(6));
        strip.addView(lassoButton, iconLp(6));
        strip.addView(rule(), barDividerLp());
        strip.addView(settingsButton, iconLp(0));
        if (!classic) {
            HorizontalScrollView toolsScroll = new HorizontalScrollView(this);
            toolsScroll.setHorizontalScrollBarEnabled(false);
            toolsScroll.setFillViewport(true);
            toolsScroll.addView(strip, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT));
            LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f);
            scrollLp.gravity = Gravity.CENTER_VERTICAL;
            bar.addView(toolsScroll, scrollLp);
        }
        rebuildNotebookTabs(null);
        return bar;
    }

    private LinearLayout.LayoutParams barDividerLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(1), dp(32));
        lp.leftMargin = dp(8);
        lp.rightMargin = dp(8);
        return lp;
    }

    private ImageButton iconButton(int icon, int label) {
        ImageButton button = new ImageButton(this);
        button.setImageResource(icon);
        button.setContentDescription(getString(label));
        button.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        button.setPadding(dp(10), dp(10), dp(10), dp(10));
        button.setMinimumWidth(dp(48));
        button.setMinimumHeight(dp(48));
        styleTool(button, false);
        return button;
    }

    private LinearLayout.LayoutParams iconLp(int leftMarginDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(48), dp(48));
        lp.leftMargin = dp(leftMarginDp);
        return lp;
    }

    /**
     * Borderless icon; the active one gets a 2 dp black underline.
     * Always assign a drawable (never null) so e-ink clears the previous
     * underline when selection moves.
     */
    private void styleTool(ImageButton button, boolean selected) {
        button.setBackground(new Underline(dp(2), dp(10), selected));
        button.setImageTintList(ColorStateList.valueOf(Color.BLACK));
        button.setSelected(selected);
    }

    private void syncHistory() {
        syncAction(undoButton, inkView.canUndo());
        syncAction(redoButton, inkView.canRedo());
    }

    private static void syncAction(ImageButton button, boolean enabled) {
        button.setEnabled(enabled);
        button.setAlpha(enabled ? 1f : 0.3f);
    }

    /**
     * Transient feedback on the bottom-left chip (same style as soft Ready tip).
     * Never puts status text in the top navbar.
     */
    private void showFeedback(String text) {
        showFeedback(text, 4000);
    }

    private void showFeedback(String text, int durationMs) {
        deleteUndoBar.removeCallbacks(clearDeleteUndo);
        deleteUndoBar.removeCallbacks(clearSoftLimit);
        softLimitShowing = true;
        deleteUndoText.setText(text);
        deleteUndoText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        deleteUndoText.setMaxWidth(dp(280));
        deleteUndoButton.setVisibility(View.GONE);
        deleteUndoBar.setVisibility(View.VISIBLE);
        deleteUndoBar.postDelayed(clearSoftLimit, durationMs);
        updateExcludeRects();
    }

    /** {@code notebooks} null: not loaded yet — chip uses MRU / first seed when styled. */
    private void rebuildNotebookTabs(List<BoardRepository.NotebookInfo> notebooks) {
        if (notebooks != null && sameNotebooks(notebooks)) {
            styleTabs();
            return;
        }
        shownNotebooks = notebooks == null ? null : new ArrayList<>(notebooks);
        pruneTrail();
        if (shownNotebooks != null && !SCRATCHPAD.equals(collectionId)) {
            BoardRepository.NotebookInfo open = notebookById(collectionId);
            if (open != null && (trail.isEmpty() || !trail.get(trail.size() - 1).equals(collectionId))) {
                openNotebook(collectionId, null);
                return;
            }
        }
        styleTabs();
    }

    private boolean sameNotebooks(List<BoardRepository.NotebookInfo> notebooks) {
        if (shownNotebooks == null || shownNotebooks.size() != notebooks.size()) {
            return false;
        }
        for (int i = 0; i < notebooks.size(); i++) {
            BoardRepository.NotebookInfo a = shownNotebooks.get(i);
            BoardRepository.NotebookInfo b = notebooks.get(i);
            if (!a.id().equals(b.id()) || !a.title().equals(b.title())
                    || !Objects.equals(a.parentId(), b.parentId()) || a.archived() != b.archived()) {
                return false;
            }
        }
        return true;
    }

    /** Drops the trail at the first notebook that is gone or no longer under the one above it. */
    private void pruneTrail() {
        if (shownNotebooks == null) {
            return;
        }
        int keep = 0;
        String parent = null;
        while (keep < trail.size()) {
            BoardRepository.NotebookInfo info = notebookById(trail.get(keep));
            if (info == null || !Objects.equals(info.parentId(), parent)) {
                break;
            }
            parent = info.id();
            keep++;
        }
        if (keep < trail.size()) {
            trail.subList(keep, trail.size()).clear();
        }
    }

    /**
     * Children by shown parent, read once from the flat list. The repository
     * already resolved every parent to a live one or to top level, so this is
     * a forest holding each live notebook exactly once.
     */
    private HashMap<String, ArrayList<BoardRepository.NotebookInfo>> notebookTree() {
        HashMap<String, ArrayList<BoardRepository.NotebookInfo>> kids = new HashMap<>();
        for (BoardRepository.NotebookInfo each : shownNotebooks == null ? List.<BoardRepository.NotebookInfo>of() : shownNotebooks) {
            kids.computeIfAbsent(each.parentId(), k -> new ArrayList<>()).add(each);
        }
        return kids;
    }

    /** Default or Archive forest; orphan under a parent outside the view → root. */
    private HashMap<String, ArrayList<BoardRepository.NotebookInfo>> hierarchyTree(boolean archived) {
        List<BoardRepository.NotebookInfo> all = repository.notebooks();
        HashSet<String> ids = new HashSet<>();
        for (BoardRepository.NotebookInfo n : all) {
            if (n.archived() == archived) {
                ids.add(n.id());
            }
        }
        HashMap<String, ArrayList<BoardRepository.NotebookInfo>> kids = new HashMap<>();
        for (BoardRepository.NotebookInfo n : all) {
            if (n.archived() == archived) {
                String parent = n.parentId() != null && ids.contains(n.parentId()) ? n.parentId() : null;
                kids.computeIfAbsent(parent, k -> new ArrayList<>()).add(n);
            }
        }
        return kids;
    }

    private BoardRepository.NotebookInfo notebookById(String id) {
        return notebookByIdIn(shownNotebooks, id);
    }

    /** Chip: select when inactive; else toggle hierarchy menu. */
    private void showNotebookSwitcher() {
        String chipId = chipNotebookId();
        String open = notebookKey(collectionId);
        if (overlay == null && chipId != null && !chipId.equals(open)) {
            openNotebook(chipId, null);
            return;
        }
        showHierarchySwitcherMenu();
    }

    /** Shared hierarchy toggle for chip / Scratchpad re-tap (anchor fixed). */
    private void showHierarchySwitcherMenu() {
        if (overlay != null) {
            dismissOverlay();
            return;
        }
        if (shownNotebooks == null) {
            shownNotebooks = repository.notebooks();
        }
        showNotebookHierarchyMenu(null, true, null,
                id -> { if (id == null) openScratchpad(null); else openNotebook(id, null); });
    }

    /**
     * Once per sync pass: notebooks and the open list are reloaded off the
     * main thread, keeping the scroll; the pen is not held for it.
     */
    private void onRemoteChange() {
        if (isDestroyed()) {
            return;
        }
        // A pull replaces a notebook's log whole. Local undo must not splice it.
        inkView.clearHistory();
        Integer keep = loading() ? pendingKeepScroll : Integer.valueOf(effectiveScrollY());
        startLoad(collectionId, keep, false);
    }

    /** Reopens the last notebook, else the first live (non-archived); Scratchpad when none. */
    private void openNotebooks(List<BoardRepository.NotebookInfo> notebooks) {
        String target = notebookId != null && notebookByIdIn(notebooks, notebookId) != null
                ? notebookId
                : null;
        if (target == null) {
            for (BoardRepository.NotebookInfo each : notebooks) {
                if (!each.archived()) {
                    target = each.id();
                    break;
                }
            }
        }
        if (target == null) {
            notebookId = null;
            openScratchpad(null);
        } else {
            openNotebook(target, null);
        }
    }

    /**
     * After the open notebook vanishes (delete / pull): trail parent, else first
     * remaining / Scratchpad. {@code notebooks} null → refresh from repository.
     */
    private void reopenAfterNotebookGone(List<BoardRepository.NotebookInfo> notebooks) {
        if (!trail.isEmpty()) {
            openNotebook(trail.get(trail.size() - 1), null);
        } else {
            openNotebooks(notebooks != null ? notebooks : repository.notebooks());
        }
    }

    /**
     * Select + open Scratchpad. Cold boot after shell and the Scratchpad tab
     * both call this — one function, no parallel cold-start open helper.
     */
    private void openScratchpad(Integer keepScroll) {
        if (restoreFrozen()) {
            return;
        }
        trail.clear();
        styleTabs();
        openCollection(SCRATCHPAD, keepScroll);
    }

    private void openNotebook(String id, Integer keepScroll) {
        if (restoreFrozen()) {
            return;
        }
        ArrayList<String> next = new ArrayList<>();
        HashSet<String> seen = new HashSet<>();
        boolean refreshed = false;
        String cursor = id;
        while (cursor != null && seen.add(cursor)) {
            BoardRepository.NotebookInfo info = notebookById(cursor);
            if (info == null && !refreshed) {
                shownNotebooks = repository.notebooks();
                refreshed = true;
                info = notebookById(cursor);
            }
            if (info == null) {
                break;
            }
            next.add(0, info.id());
            cursor = info.parentId();
        }
        if (next.isEmpty()) {
            openNotebooks(repository.notebooks());
            return;
        }
        trail.clear();
        trail.addAll(next);
        notebookId = id;
        rememberLastNotebook(id);
        styleTabs();
        openCollection(id, keepScroll);
    }

    private void rememberLastNotebook(String id) {
        if (id == null) {
            return;
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(PREF_LAST_NOTEBOOK, id)
                .apply();
    }

    /** Chip title target: open notebook, else MRU, else first live notebook. */
    private String chipNotebookId() {
        String open = notebookKey(collectionId);
        if (open != null && notebookById(open) != null) {
            return open;
        }
        String last = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString(PREF_LAST_NOTEBOOK, null);
        if (last != null && notebookById(last) != null) {
            return last;
        }
        if (shownNotebooks != null) {
            for (BoardRepository.NotebookInfo each : shownNotebooks) {
                if (each != null && each.id() != null && !each.archived()) {
                    return each.id();
                }
            }
        }
        for (BoardRepository.NotebookInfo each : repository.notebooks()) {
            if (!each.archived()) {
                return each.id();
            }
        }
        return null;
    }

    private String titleOf(String id) {
        BoardRepository.NotebookInfo info = notebookById(id);
        if (info == null) {
            info = notebookByIdIn(repository.notebooks(), id);
        }
        return info == null ? "" : info.title();
    }

    private void openCollection(String id, Integer keepScroll) {
        dismissOverlay();
        String previous = collectionId;
        boolean switched = !id.equals(previous);
        if (switched) {
            inkView.clearHistory();
        }
        // Persist the collection we leave using the intended Y (pending apply wins).
        // Only when that collection was Ready and shown — never from a partial load.
        rememberOpenScroll();
        pagesLoaded = true;
        collectionId = id;
        styleTabs();
        // Snappy path: Ready sheet → same showReady spine as async load.
        String notebook = notebookKey(id);
        if (pageHeight > 0 && repository.isSheetReady(notebook)) {
            List<Board> ready = repository.pages(notebook);
            if (ready != null) {
                ++loadGeneration;
                // Same tab chrome as async finishLoad (boot snappy must not skip this).
                rebuildNotebookTabs(repository.notebooks());
                showReady(id, ready, keepScroll);
                return;
            }
        }
        // Not Ready: no page chrome / viewport until ink is Ready (shared open
        // path — cold start and every notebook tap). Nav tabs stay; blank pages
        // that tempt drawing are never shown. Keep pages during Link/Reorder so
        // the mode bar target ref survives until Ready returns.
        if (linkSourceId == null && reorderSourceId == null) {
            clearShownPages();
            showOpenLoadingShell();
        }
        startLoad(id, keepScroll, true);
    }

    /**
     * Open failed (incl. OutOfMemoryError): stay alive with tabs + empty chrome
     * and say so; never touch the notebook's ink.
     */
    private void escapeOpenFailure(Throwable cause) {
        Log.e(TAG, "open failed; staying on empty chrome", cause);
        LaunchLog.mark("open escape for " + label(collectionId) + ": " + cause);
        try {
            if (repository instanceof RoomBoardRepository) {
                ((RoomBoardRepository) repository).invalidateOpenSheet(notebookKey(collectionId));
            }
        } catch (RuntimeException ignored) {
        }
        ++loadGeneration;
        shownGeneration = loadGeneration;
        clearShownPages();
        inkView.release(PageInkView.Hold.LOADING);
        try {
            rebuildNotebookTabs(repository.notebooks());
        } catch (RuntimeException e) {
            Log.e(TAG, "notebooks() after open escape failed", e);
        }
        firstListShown = true;
        Toast.makeText(this, cause instanceof OutOfMemoryError
                        ? "Not enough memory to open this notebook — its ink is untouched"
                        : "Could not open this notebook — its ink is untouched; Settings → Launch log has details",
                Toast.LENGTH_LONG).show();
    }

    /** Drops painted slots so a pending load cannot be mistaken for the open notebook. */
    private void clearShownPages() {
        currentPages = null;
        pageColumn.removeAllViews();
        slots.clear();
        slotTops = new int[]{0};
        pendingScrollY = 0;
        inkView.setPages(java.util.Collections.emptyList(), new int[0], pageGap, 0);
        refreshModeBar();
        updateExcludeRects();
    }

    /** Ready-list scroll gate for leave-collection and process pause. */
    private void rememberOpenScroll() {
        if (!pagesLoaded || loading() || collectionId == null || !collectionShownReady()) {
            return;
        }
        int y = effectiveScrollY();
        String anchor = collectionNav.anchorPageId(currentPages, y, pageLayout());
        int count = currentPages == null ? 0 : currentPages.size();
        collectionNav.rememberScroll(collectionId, y, count, anchor);
    }

    /** True when the on-screen list came from a Ready sheet. */
    private boolean collectionShownReady() {
        return currentPages != null && !currentPages.isEmpty()
                && repository.isSheetReady(notebookKey(collectionId));
    }

    private CollectionNav.PageLayout pageLayout() {
        return new CollectionNav.PageLayout() {
            @Override
            public int heightOf(Board page) {
                return page.slicePx;
            }

            @Override
            public int gap(List<Board> pages) {
                return layoutGap(pages);
            }

            @Override
            public int lastInkOffset(List<Board> pages) {
                return CanvasActivity.this.lastInkOffset(pages);
            }
        };
    }

    /**
     * Intended vertical scroll for the open collection. While {@link #pendingScrollY}
     * is set, the ScrollView may still read {@code 0}; callers that remember or
     * hold place across a reload must use this, not {@code scroller.getScrollY()}.
     */
    private int effectiveScrollY() {
        return pendingScrollY >= 0 ? pendingScrollY : Math.round(scroller.getScrollY() / pageScale);
    }

    /** Scroller pixels for a content y. Content y, like every scroll target here, is in page pixels. */
    private int toScroll(int contentY) {
        return Math.round(contentY * pageScale);
    }

    private int createPageWidth() {
        return hostWidth > 0 ? hostWidth : Math.max(1, drawingArea.getWidth());
    }

    private int openPageWidth() {
        return pageWidthCap == Integer.MAX_VALUE ? createPageWidth() : pageWidthCap;
    }

    private static int pageWidthOf(List<Board> pages) {
        return pages != null && !pages.isEmpty() && pages.get(0).paper != null
                ? pages.get(0).paper.pageWidth : NotebookPaper.PAGE_WIDTH;
    }

    /**
     * Shared open/load spine for every collection (Scratchpad tap, notebook tap,
     * boot-after-shell). Ensure Ready off the main thread, then {@link #showReady}.
     * When {@code pageHeight} is still 0, records intent only — first layout
     * resumes via the same {@link #openScratchpad} / {@link #openNotebook} path.
     * {@code keepScroll} null means restore a remembered scroll, else first-open
     * last page / last inked.
     */
    private void startLoad(String id, Integer keepScroll, boolean holdPen) {
        pendingKeepScroll = keepScroll;
        if (holdPen) {
            inkView.hold(PageInkView.Hold.LOADING);
        }
        // No ensure / pages until height is known.
        if (pageHeight <= 0) {
            ++loadGeneration;
            return;
        }
        int generation = ++loadGeneration;
        requestReadyPages(generation, id, keepScroll, false);
    }

    /**
     * One ensure→pages→paint pass on the shared open spine (Scratchpad and every
     * notebook). No page chrome until Ready (ensureSheet is full-replay only).
     * Retry only when not shown and ensure is idle — never parallel full replays.
     * Caller guarantees {@code pageHeight > 0}.
     */
    private void requestReadyPages(int generation, String id, Integer keepScroll, boolean retry) {
        scheduleLoadRetry(generation, id, keepScroll);
        String notebook = notebookKey(id);
        String name = label(id);
        Executor executor = retry ? UiExecutors.retryLoader : UiExecutors.loader;
        boolean first = !firstListShown;
        boolean scratch = notebook == null;
        try {
            executor.execute(() -> {
                List<BoardRepository.NotebookInfo> notebooks;
                List<Board> pages;
                boolean ready;
                long started = SystemClock.uptimeMillis();
                try {
                    notebooks = repository.notebooks();
                    // Tabs don't wait for the page list.
                    main.post(() -> {
                        if (generation == loadGeneration && !isDestroyed()) {
                            rebuildNotebookTabs(notebooks);
                        }
                    });
                    // ensureSheet is Ready-only — no structure-before-strokes dual
                    // (v153 draw-on-blank race deleted at the API, not just UI null).
                    ready = repository.ensureSheet(notebook, createPageWidth(), pageHeight);
                    if (!ready) {
                        // Deleted notebook: ensureSheet fails; still post so UI can leave it.
                        if (notebook != null && notebookByIdIn(notebooks, notebook) == null) {
                            main.post(() -> finishLoad(new Loaded(
                                    generation, id, keepScroll, notebooks,
                                    java.util.Collections.emptyList())));
                            return;
                        }
                        Throwable why = repository instanceof RoomBoardRepository
                                ? ((RoomBoardRepository) repository).openFailure() : null;
                        main.post(() -> {
                            if (generation == loadGeneration && !isDestroyed()) {
                                escapeOpenFailure(why != null ? why
                                        : new IllegalStateException("ensureSheet returned false for " + name));
                            }
                        });
                        return;
                    }
                    // Scratchpad: one Create (+) blank on fresh/empty Ready (not soft trailing).
                    if (scratch) repository.ensureFirstPage(null);
                    pages = repository.pages(notebook);
                    if (first) {
                        LaunchLog.mark("page list " + name + " read: " + pages.size() + " pages, "
                                + notebooks.size() + " notebooks in "
                                + (SystemClock.uptimeMillis() - started) + " ms");
                    }
                } catch (Throwable e) {
                    // Incl. OutOfMemoryError — do not die; empty chrome, files intact.
                    Log.e(TAG, "page list load failed", e);
                    LaunchLog.mark("page list load failed: " + e);
                    main.post(() -> {
                        if (generation == loadGeneration && !isDestroyed()) {
                            escapeOpenFailure(e);
                        }
                    });
                    return;
                }
                main.post(() -> finishLoad(new Loaded(generation, id, keepScroll, notebooks, pages)));
            });
        } catch (RuntimeException e) {
            // Armed retry still owns recovery — do not bump loadGeneration here.
            Log.e(TAG, "page list load could not start", e);
            LaunchLog.mark("page list load could not start: " + e);
        }
    }

    /**
     * Nav-only open shell while ensure runs: no page slots, empty ink viewport.
     * Cleared by {@link #layoutPages} when Ready arrives.
     */
    private void showOpenLoadingShell() {
        if (pageColumn.getChildCount() > 0) {
            return;
        }
        TextView loading = new TextView(this);
        loading.setText(R.string.open_loading);
        loading.setTextSize(16f);
        loading.setGravity(Gravity.CENTER);
        loading.setPadding(dp(24), dp(48), dp(24), dp(48));
        pageColumn.addView(loading, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LaunchLog.mark("open loading shell " + label(collectionId));
    }

    private void scheduleLoadRetry(int generation, String id, Integer keepScroll) {
        main.postDelayed(() -> {
            if (generation != loadGeneration || shownGeneration == generation || isDestroyed()) {
                return;
            }
            // Dense ensure often takes >1s — join the same flight; do not start another.
            if (repository.isSheetEnsuring(notebookKey(id))) {
                scheduleLoadRetry(generation, id, keepScroll);
                return;
            }
            LaunchLog.mark("page list " + label(id) + " not shown after " + LOAD_RETRY_MS
                    + " ms; loading again");
            requestReadyPages(generation, id, keepScroll, true);
        }, LOAD_RETRY_MS);
    }

    /** Launch-log name: Scratchpad as-is, else quoted title via {@link #titleOf}. */
    private String label(String id) {
        if (SCRATCHPAD.equals(id)) {
            return SCRATCHPAD;
        }
        String title = titleOf(id);
        return title.isEmpty() ? id : "'" + title + "'";
    }

    private void finishLoad(Loaded loaded) {
        if (loaded.generation() != loadGeneration || shownGeneration == loaded.generation() || isDestroyed()) {
            return;
        }
        try {
            rebuildNotebookTabs(loaded.notebooks());
            if (!SCRATCHPAD.equals(loaded.id()) && notebookById(loaded.id()) == null) {
                // The notebook went away (deleted elsewhere).
                reopenAfterNotebookGone(loaded.notebooks());
                return;
            }
            // Empty Ready list is valid — Create new page button only.
            // Ready first-paint runs off main via PageInkView / UiExecutors.renderer.
            showReady(loaded.id(), loaded.pages(), loaded.keepScroll());
            if (!firstListShown) {
                firstListShown = true;
                LaunchLog.mark("first page list on screen: " + label(loaded.id()) + ", " + loaded.pages().size()
                        + " pages, " + loaded.notebooks().size() + " notebook tabs");
            }
            NotebookPaper shown = loaded.pages().isEmpty() ? null : loaded.pages().get(0).paper;
            if (shown != null && shown.healedOnOpen) {
                shown.healedOnOpen = false;
                Toast.makeText(this, "Repaired damaged page(s) — Launch log has details",
                        Toast.LENGTH_LONG).show();
            }
        } catch (Throwable e) {
            // Incl. OOM on layout/Bitmap — say so; the ink on disk is fine.
            escapeOpenFailure(e);
        }
    }

    /**
     * Paint a Ready page list via {@link CollectionOpen} (scroll bind only).
     * Length SoT remains the repository / ink sheet.
     */
    private void showReady(String id, List<Board> pages, Integer keepScroll) {
        CollectionOpen.Bind bind = CollectionOpen.bindScroll(
                collectionNav, id, pages, keepScroll, SCRATCHPAD.equals(id), pageLayout());
        if (bind == null) {
            return;
        }
        showPages(bind.pages(), bind.scrollY());
        styleTabs();
    }

    private static BoardRepository.NotebookInfo notebookByIdIn(
            List<BoardRepository.NotebookInfo> notebooks, String id) {
        if (notebooks == null || id == null) {
            return null;
        }
        for (BoardRepository.NotebookInfo each : notebooks) {
            if (each.id().equals(id)) {
                return each;
            }
        }
        return null;
    }

    /** One finished background load (ensureSheet succeeded or notebook gone). */
    private record Loaded(
            int generation,
            String id,
            Integer keepScroll,
            List<BoardRepository.NotebookInfo> notebooks,
            List<Board> pages) {
    }

    private boolean loading() {
        return loadGeneration != shownGeneration;
    }

    private void reloadPages(int targetScrollY) {
        List<Board> pages = pagesIn(collectionId);
        // Sheet vanished mid-session — re-ensure. Empty Ready list is fine.
        if (pages.isEmpty() && !repository.isSheetReady(notebookKey(collectionId))) {
            startLoad(collectionId, targetScrollY, false);
            return;
        }
        ++loadGeneration;
        // Same Ready paint + scroll spine as snappy open / async load.
        showReady(collectionId, pages, targetScrollY);
    }

    private void showPages(List<Board> pages, int targetScrollY) {
        shownGeneration = loadGeneration;
        inkView.release(PageInkView.Hold.LOADING);
        layoutPages(pages, targetScrollY);
    }

    /** Explicit Create new page — appends a real Ready slice. */
    private void onCreateNewPage() {
        if (editsBlocked() || pageHeight <= 0) {
            return;
        }
        commitDeleteUndo();
        String notebook = notebookKey(collectionId);
        boolean softTip = softLimitGate.noteCreate(notebook, repository.readyLogBytes(notebook));
        Board created = repository.createPage(notebook);
        if (created == null) {
            showFeedback(getString(R.string.create_page_failed));
            return;
        }
        List<Board> pages = pagesIn(collectionId);
        ++loadGeneration;
        showReady(collectionId, pages, scrollAfterCreate(pages));
        if (softTip) {
            showBottomChip(true);
        }
    }

    /**
     * Scroll the new page toward the viewport top, clamped so the next + stays
     * below the fold (no accidental chain-create).
     */
    private int scrollAfterCreate(List<Board> pages) {
        if (pages == null || pages.isEmpty()) {
            return 0;
        }
        CollectionNav.PageLayout layout = pageLayout();
        int pageTop = CollectionNav.scrollYBefore(pages, pages.size() - 1, layout);
        int plusTop = CollectionNav.scrollYBefore(pages, pages.size(), layout);
        return CollectionNav.createPageScrollY(pageTop, plusTop, contentViewportHeight());
    }

    /** Visible scroller height in content (page-pixel) units. */
    private int contentViewportHeight() {
        int px = scroller.getHeight();
        if (px <= 0 && drawingArea != null) {
            px = drawingArea.getHeight();
        }
        if (px <= 0) {
            return Math.max(0, pageHeight);
        }
        return pageScale > 0f ? Math.round(px / pageScale) : px;
    }

    /**
     * White fill with left/right/bottom hairlines only — no top edge so it does
     * not double the dashed page separator above the control.
     */
    private Drawable createNewPageButtonBackground() {
        int stroke = dp(1);
        GradientDrawable fill = new GradientDrawable();
        fill.setColor(Color.WHITE);
        ColorDrawable left = new ColorDrawable(Color.BLACK);
        ColorDrawable right = new ColorDrawable(Color.BLACK);
        ColorDrawable bottom = new ColorDrawable(Color.BLACK);
        LayerDrawable layers = new LayerDrawable(new Drawable[]{fill, left, right, bottom});
        layers.setLayerWidth(1, stroke);
        layers.setLayerGravity(1, Gravity.LEFT | Gravity.FILL_VERTICAL);
        layers.setLayerWidth(2, stroke);
        layers.setLayerGravity(2, Gravity.RIGHT | Gravity.FILL_VERTICAL);
        layers.setLayerHeight(3, stroke);
        layers.setLayerGravity(3, Gravity.BOTTOM | Gravity.FILL_HORIZONTAL);
        return layers;
    }

    /** Builds the page slots and ink layout for {@code pages}; needs a page height. */
    private void layoutPages(List<Board> pages, int targetScrollY) {
        currentPages = pages;
        pageColumn.removeAllViews();
        slots.clear();
        int[] heights = new int[pages.size()];
        slotTops = new int[pages.size() + 1];
        int gap = layoutGap(pages);
        int paperWidth = pageWidthOf(pages);
        if (paperWidth != pageWidthCap) {
            pageWidthCap = paperWidth;
            drawingArea.requestLayout();
        }
        pageScale = InkViewport.scaleFor(drawingArea.getWidth(), paperWidth);
        int content = 0;
        for (int i = 0; i < pages.size(); i++) {
            heights[i] = pages.get(i).slicePx;
            // Each top is rounded from the page-space offset, so slots never drift from the ink.
            slotTops[i] = toScroll(content);
            content += heights[i] + gap;
            int span = toScroll(content) - slotTops[i];
            PageSlot slot = new PageSlot(this, pages.get(i), i + 1, pages.size());
            slots.add(slot);
            pageColumn.addView(slot, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, span));
        }
        slotTops[pages.size()] = toScroll(content);
        // Full-width Create new page (+) control under the last real page.
        LinearLayout.LayoutParams createLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        if (createPageButton.getParent() instanceof ViewGroup) {
            ((ViewGroup) createPageButton.getParent()).removeView(createPageButton);
        }
        pageColumn.addView(createPageButton, createLp);
        createPageButton.setEnabled(!editsBlocked());
        createPageButton.setVisibility(restoreFrozen() || nonWriterFrozen() ? View.GONE : View.VISIBLE);
        inkView.setPages(pages, heights, gap, toScroll(targetScrollY));
        pendingScrollY = Math.max(0, targetScrollY);
        pageColumn.requestLayout();
        refreshModeBar();
    }

    /**
     * Scroll offset of the last slice that already has ink. Each slice keeps
     * its own height, so a tall page from before v10 and a short page after it
     * do not share one stride.
     */
    private int lastInkOffset(List<Board> pages) {
        if (pages.isEmpty() || pages.get(0).paper == null) {
            return 0;
        }
        int index = pages.get(0).paper.lastInkedSlice();
        if (index < 0) {
            return 0;
        }
        if (index >= pages.size()) {
            index = pages.size() - 1;
        }
        while (index > 0 && pages.get(index).isBlank()) {
            index--;
        }
        return CollectionNav.scrollYBefore(pages, index, pageLayout());
    }

    /**
     * Floating bottom chip for Link and Reorder. Not parented into
     * the notebook tab bars; a hole in the Onyx reader when visible (bounds follow margins).
     */
    private LinearLayout buildModeBar() {
        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.VERTICAL);
        stack.setBackground(inkBox(6, 1));
        stack.setVisibility(View.GONE);
        stack.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateExcludeRects());
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(8), dp(8), dp(8), dp(8));
        modeText = new TextView(this);
        modeText.setTextColor(Color.BLACK);
        modeText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        modeText.setSingleLine(false);
        row.addView(modeText, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        modeConfirm = tinyButton(getString(R.string.confirm), 15);
        styleButton(modeConfirm, true);
        modeConfirm.setVisibility(View.GONE);
        onTap(modeConfirm, v -> confirmMode());
        Button cancel = tinyButton(getString(R.string.cancel), 15);
        onTap(cancel, v -> cancelMode());
        LinearLayout.LayoutParams confirmLp = wrap();
        confirmLp.leftMargin = dp(8);
        row.addView(modeConfirm, confirmLp);
        LinearLayout.LayoutParams cancelLp = wrap();
        cancelLp.leftMargin = dp(8);
        row.addView(cancel, cancelLp);
        stack.addView(row, matchWrap());
        return stack;
    }

    /** Bottom-left pill: delete message+Undo, or soft Ready tip (text only). + stays reachable. */
    private LinearLayout buildDeleteUndoBar() {
        LinearLayout stack = new LinearLayout(this);
        stack.setOrientation(LinearLayout.HORIZONTAL);
        stack.setGravity(Gravity.CENTER_VERTICAL);
        stack.setBackground(inkBox(6, 1));
        stack.setVisibility(View.GONE);
        stack.setPadding(dp(8), dp(8), dp(8), dp(8));
        stack.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateExcludeRects());
        deleteUndoText = new TextView(this);
        deleteUndoText.setTextColor(Color.BLACK);
        deleteUndoText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        deleteUndoText.setText(R.string.page_deleted);
        onTap(deleteUndoText, v -> {
            if (softLimitShowing) {
                hideSoftLimitChip();
            } else {
                commitDeleteUndo();
            }
        });
        stack.addView(deleteUndoText, wrap());
        deleteUndoButton = tinyButton(getString(R.string.undo), 15);
        styleButton(deleteUndoButton, true);
        onTap(deleteUndoButton, v -> undoPendingDelete());
        LinearLayout.LayoutParams undoLp = wrap();
        undoLp.leftMargin = dp(8);
        stack.addView(deleteUndoButton, undoLp);
        return stack;
    }

    /** Soft tip or delete-undo — same bottom-left chip. Soft hides Undo. */
    private void showBottomChip(boolean soft) {
        if (soft) {
            showFeedback(getString(R.string.soft_limit_tip), 7000);
            return;
        }
        deleteUndoBar.removeCallbacks(clearDeleteUndo);
        deleteUndoBar.removeCallbacks(clearSoftLimit);
        softLimitShowing = false;
        deleteUndoText.setText(R.string.page_deleted);
        deleteUndoText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        deleteUndoText.setMaxWidth(Integer.MAX_VALUE);
        deleteUndoButton.setVisibility(View.VISIBLE);
        deleteUndoBar.setVisibility(View.VISIBLE);
        deleteUndoBar.postDelayed(clearDeleteUndo, 5000);
        updateExcludeRects();
    }

    private void hideSoftLimitChip() {
        if (softLimitShowing) {
            // Restore complete/fail reused this chip — reset chrome for soft/undo.
            deleteUndoBar.setBackground(inkBox(6, 1));
            deleteUndoText.setTextColor(Color.BLACK);
            deleteUndoButton.setText(R.string.undo);
            onTap(deleteUndoButton, v -> undoPendingDelete());
            onTap(deleteUndoText, v -> {
                if (softLimitShowing) {
                    hideSoftLimitChip();
                } else {
                    commitDeleteUndo();
                }
            });
            hideDeleteUndoBar();
        }
    }

    private LinearLayout buildLassoMenu() {
        LinearLayout pill = new LinearLayout(this);
        pill.setOrientation(LinearLayout.HORIZONTAL);
        pill.setGravity(Gravity.CENTER_VERTICAL);
        // Compact Notes-like capsule (not the wide bottom snackbar chip).
        pill.setBackground(inkBox(22, 1));
        pill.setVisibility(View.GONE);
        pill.setElevation(0f);
        pill.setPadding(dp(2), dp(1), dp(2), dp(1));
        // Exclude-only: re-anchoring here chased layout while the GC circle settled.
        pill.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateExcludeRects());
        lassoCutButton = menuChip(getString(R.string.cut));
        lassoCopyButton = menuChip(getString(R.string.copy));
        lassoDeleteButton = menuChip(getString(R.string.delete));
        lassoPasteButton = menuChip(getString(R.string.paste));
        onTap(lassoCutButton, v -> inkView.cutSelection());
        onTap(lassoCopyButton, v -> {
            if (inkView.copySelection()) {
                syncLassoMenuActions();
            }
        });
        onTap(lassoDeleteButton, v -> inkView.deleteSelection());
        onTap(lassoPasteButton, v -> {
            if (inkView.pasteClipboard()) {
                hideLassoMenu();
                syncLassoMenuActions();
            }
        });
        pill.addView(lassoCutButton, wrap());
        pill.addView(lassoCopyButton, wrap());
        pill.addView(lassoDeleteButton, wrap());
        pill.addView(lassoPasteButton, wrap());
        return pill;
    }

    private Button menuChip(String label) {
        Button button = tinyButton(label, 13);
        button.setMinimumHeight(dp(36));
        button.setMinimumWidth(dp(36));
        button.setPadding(dp(8), 0, dp(8), 0);
        return button;
    }

    private void showLassoMenu() {
        if (modeBar.getVisibility() == View.VISIBLE) {
            return;
        }
        syncLassoMenuActions();
        // Anchor before the first paint — post() left the pill at (0,0) while GC ran.
        positionLassoMenu();
        lassoMenu.setVisibility(View.VISIBLE);
        lassoMenu.bringToFront();
        updateExcludeRects();
    }

    private void hideLassoMenu() {
        if (lassoMenu.getVisibility() != View.VISIBLE) {
            return;
        }
        lassoMenu.setVisibility(View.GONE);
        updateExcludeRects();
    }

    private void syncLassoMenuActions() {
        boolean paste = inkView != null && inkView.hasClipboard();
        // Optional on the pill — primary paste path is long-press on a page.
        lassoPasteButton.setVisibility(paste ? View.VISIBLE : View.GONE);
        lassoPasteButton.setEnabled(paste);
    }

    /**
     * Long-press on empty paper while the lasso clipboard is full: Paste at
     * that surface point (paper coords) or Clear clipboard.
     */
    private void onPasteLongPress(float surfaceX, float surfaceY) {
        if (inkView == null || !inkView.hasClipboard() || inkView.hasSelection()) {
            return;
        }
        if (modeBar.getVisibility() == View.VISIBLE || overlay != null) {
            return;
        }
        LinearLayout menu = panel();
        menu.setMinimumWidth(dp(180));
        addPanelButton(menu, getString(R.string.paste), () -> {
            if (inkView.pasteClipboardAt(surfaceX, surfaceY)) {
                syncLassoMenuActions();
            }
        });
        addPanelButton(menu, getString(R.string.clear_clipboard), () -> {
            inkView.clearClipboard();
            syncLassoMenuActions();
        });
        showOverlay(menu, pasteMenuLp(surfaceX, surfaceY, menu), drawingArea);
    }

    /** Anchor the paste menu near the long-press in {@link #drawingArea}. */
    private FrameLayout.LayoutParams pasteMenuLp(float surfaceX, float surfaceY, View content) {
        content.measure(
                View.MeasureSpec.makeMeasureSpec(drawingArea.getWidth(), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(drawingArea.getHeight(), View.MeasureSpec.AT_MOST));
        int w = content.getMeasuredWidth();
        int h = content.getMeasuredHeight();
        int left = Math.round(surfaceX - w / 2f);
        int top = Math.round(surfaceY - dp(8));
        left = Math.max(dp(8), Math.min(left, drawingArea.getWidth() - w - dp(8)));
        top = Math.max(dp(8), Math.min(top, drawingArea.getHeight() - h - dp(8)));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = left;
        lp.topMargin = top;
        return lp;
    }

    /**
     * Anchor the floating pill just above the dashed selection bounds, in
     * {@link #root} coordinates. Uses {@link #drawingArea} layout (not screen
     * coords) so a transient (0,0) location cannot park the pill at the corner.
     */
    private void positionLassoMenu() {
        if (inkView == null || root == null || drawingArea == null || !inkView.hasSelection()) {
            return;
        }
        android.graphics.RectF box = inkView.selectionBoundsOnSurface();
        if (box == null) {
            return;
        }
        int rootW = root.getWidth();
        if (rootW <= 0 || drawingArea.getHeight() <= 0) {
            return;
        }
        // Column fills root; drawingArea top/left are the ink origin in root space.
        int originX = drawingArea.getLeft();
        int originY = drawingArea.getTop();

        lassoMenu.measure(
                View.MeasureSpec.makeMeasureSpec(rootW, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.AT_MOST));
        int w = Math.max(lassoMenu.getMeasuredWidth(), lassoMenu.getWidth());
        int h = Math.max(lassoMenu.getMeasuredHeight(), lassoMenu.getHeight());
        if (w <= 0 || h <= 0) {
            return;
        }
        int gap = dp(8);
        int left = originX + Math.round(box.centerX() - w / 2f);
        int top = originY + Math.round(box.top - h - gap);
        // Prefer above the box; if that would cover the top chrome, sit just below.
        int minTop = originY + dp(4);
        if (top < minTop) {
            top = originY + Math.round(box.bottom + gap);
        }
        left = Math.max(dp(4), Math.min(left, rootW - w - dp(4)));
        // Clamp to the ink band so the pill never parks as a fake bottom snackbar
        // under the drawing area (the v50 failure mode when Y was out of range).
        int maxTop = originY + Math.max(dp(4), drawingArea.getHeight() - h - dp(4));
        top = Math.max(minTop, Math.min(top, maxTop));

        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) lassoMenu.getLayoutParams();
        if (lp.gravity == (Gravity.TOP | Gravity.START)
                && lp.leftMargin == left
                && lp.topMargin == top
                && lp.width == FrameLayout.LayoutParams.WRAP_CONTENT
                && lp.height == FrameLayout.LayoutParams.WRAP_CONTENT) {
            return;
        }
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.width = FrameLayout.LayoutParams.WRAP_CONTENT;
        lp.height = FrameLayout.LayoutParams.WRAP_CONTENT;
        lp.leftMargin = left;
        lp.topMargin = top;
        lp.rightMargin = 0;
        lp.bottomMargin = 0;
        lassoMenu.setLayoutParams(lp);
    }

    /** Link or Reorder: one clear + source capture + chrome. */
    private void startMode(PageSlot slot, boolean reorder) {
        if (editsBlocked()) {
            return;
        }
        clearModeSources();
        if (reorder) {
            reorderSourceId = slot.page.id;
            reorderSourceRef = refOnScreen(slot);
            reorderSourceNotebookId = notebookKey(collectionId);
        } else {
            linkSourceId = slot.page.id;
            linkSourceRef = refOnScreen(slot);
        }
        beginModeChrome();
    }

    private void beginModeChrome() {
        commitDeleteUndo();
        hideLassoMenu();
        modeBar.setVisibility(View.VISIBLE);
        refreshModeBar();
        updateExcludeRects();
    }

    /** Drop Link/Reorder source state — one clear before start or cancel. */
    private void clearModeSources() {
        linkSourceId = null;
        linkSourceRef = null;
        reorderSourceId = null;
        reorderSourceRef = null;
        reorderSourceNotebookId = null;
    }

    private void cancelMode() {
        clearModeSources();
        endModeChrome();
    }

    private void confirmMode() {
        if (linkSourceId != null) {
            confirmLinking();
        } else if (reorderSourceId != null) {
            confirmReorder();
        }
    }

    private boolean modeActive() {
        return linkSourceId != null || reorderSourceId != null;
    }

    private void endModeChrome() {
        if (!modeActive()) {
            modeBar.setVisibility(View.GONE);
            modeConfirm.setVisibility(View.GONE);
        } else {
            refreshModeBar();
        }
        updateExcludeRects();
    }

    private void confirmLinking() {
        if (editsBlocked()) {
            return;
        }
        PageSlot front = frontSlot();
        if (linkSourceId == null || front == null || front.page.id.equals(linkSourceId)) {
            refreshModeBar();
            return;
        }
        repository.createLink(linkSourceId, front.page.id);
        int scroll = effectiveScrollY();
        cancelMode();
        reloadPages(scroll);
    }

    private void confirmReorder() {
        PageSlot target = reorderTargetSlot();
        boolean append = reorderAppendTarget();
        // Blocked while loading: slots can still show the previous notebook.
        if (reorderSourceId == null || reorderConfirmBlocked(target, append)) {
            refreshModeBar();
            return;
        }
        String sourceId = reorderSourceId;
        // Destination is the open collection (snackbar name), not the target
        // page's sheet — that page can be a stale slot from the parent notebook.
        String destNotebookId = notebookKey(collectionId);
        // Flush any pending pen-up before the tear. Cross-notebook place holds
        // sheet flushes so these writer tasks cannot persist a source tear
        // before the destination rewrite (see RoomBoardRepository holdFlush).
        if (target != null) {
            repository.saveInk(target.page);
        }
        PageSlot onScreen = slotFor(sourceId);
        Board source = onScreen == null ? null : onScreen.page;
        if (source == null) {
            source = livePageIn(reorderSourceNotebookId, sourceId);
        }
        if (source != null) {
            repository.saveInk(source);
        }
        String beforeId = append ? null : target.page.id;
        if (!repository.placePageBefore(sourceId, beforeId, destNotebookId)) {
            LaunchLog.mark("place-before Confirm refused; leave Reorder mode open");
            refreshModeBar();
            return;
        }
        cancelMode();
        openAfterReorder(sourceId, destNotebookId);
    }

    /**
     * Midline is past the last real page (over the Create new page control) →
     * Reorder Confirm appends instead of placing before a page.
     */
    private boolean reorderAppendTarget() {
        if (slots.isEmpty() || slotTops.length != slots.size() + 1) {
            return slots.isEmpty();
        }
        int viewport = scroller.getHeight();
        if (viewport <= 0 && drawingArea != null) {
            viewport = drawingArea.getHeight();
        }
        int mid = scroller.getScrollY() + Math.max(viewport, 1) / 2;
        return mid >= slotTops[slots.size()];
    }

    private void openAfterReorder(String pageId, String notebookId) {
        List<Board> pages = repository.pages(notebookId);
        for (int i = 0; i < pages.size(); i++) {
            if (pages.get(i).id.equals(pageId)) {
                openNotebookOrScratch(notebookId, CollectionNav.scrollYBefore(pages, i, pageLayout()));
                return;
            }
        }
        openNotebookOrScratch(notebookId, effectiveScrollY());
    }

    /** Scratchpad when {@code notebookId == null}; else that notebook. */
    private void openNotebookOrScratch(String notebookId, Integer keepScroll) {
        if (notebookId == null) {
            openScratchpad(keepScroll);
        } else {
            openNotebook(notebookId, keepScroll);
        }
    }

    /** UI collection id → Room notebook id ({@code null} = Scratchpad). */
    private static String notebookKey(String collectionOrId) {
        return SCRATCHPAD.equals(collectionOrId) ? null : collectionOrId;
    }

    private boolean sameNotebookForReorder(PageSlot target) {
        return java.util.Objects.equals(notebookKey(collectionId), reorderSourceNotebookId);
    }

    /** Slot index of the Reorder source, or −1. */
    private int reorderSourceIndex() {
        for (int i = 0; i < slots.size(); i++) {
            if (slots.get(i).page.id.equals(reorderSourceId)) {
                return i;
            }
        }
        return -1;
    }

    /** The page at the top of the viewport. Used by Link. */
    private PageSlot frontSlot() {
        return slotAt(scroller.getScrollY());
    }

    /**
     * Reorder target: the page that owns the vertical center of the drawing
     * viewport, even when only partially visible.
     */
    private PageSlot reorderTargetSlot() {
        int viewport = scroller.getHeight();
        if (viewport <= 0 && drawingArea != null) {
            viewport = drawingArea.getHeight();
        }
        return slotAt(scroller.getScrollY() + Math.max(viewport, 1) / 2);
    }

    /** Slot at scroller offset {@code y}, or null when the list is empty. */
    private PageSlot slotAt(int y) {
        int index = indexAt(y);
        return index < 0 ? null : slots.get(index);
    }

    /** Slot at scroller offset {@code y}, from the tops recorded when the list was shown. */
    private int indexAt(int y) {
        int n = slots.size();
        if (n == 0) {
            return -1;
        }
        if (y <= 0) {
            return 0;
        }
        if (slotTops.length != n + 1) {
            return 0;
        }
        int lo = 0;
        int hi = n - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (slotTops[mid] <= y) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }

    private void refreshModeBar() {
        if (modeBar.getVisibility() != View.VISIBLE) {
            return;
        }
        if (linkSourceId != null && linkSourceRef != null) {
            PageSlot front = frontSlot();
            if (front == null || front.page.id.equals(linkSourceId)) {
                modeText.setText(getString(R.string.linking_from, linkSourceRef));
                setModeConfirmEnabled(false);
            } else {
                modeText.setText(getString(R.string.link_from_to, linkSourceRef, refOnScreen(front)));
                setModeConfirmEnabled(true);
            }
            return;
        }
        if (reorderSourceId != null && reorderSourceRef != null) {
            PageSlot target = reorderTargetSlot();
            boolean append = reorderAppendTarget();
            if (reorderConfirmBlocked(target, append)) {
                modeText.setText(getString(R.string.reordering, reorderSourceRef));
                setModeConfirmEnabled(false);
            } else if (append) {
                modeText.setText(getString(R.string.place_in, reorderSourceRef, nameOnScreen()));
                setModeConfirmEnabled(true);
            } else {
                modeText.setText(getString(R.string.place_before, reorderSourceRef, refOnScreen(target)));
                setModeConfirmEnabled(true);
            }
        }
    }

    /**
     * Same gate for mode-bar Confirm and {@link #confirmReorder}: loading, no
     * target (unless append), self, or same-notebook noop.
     */
    private boolean reorderConfirmBlocked(PageSlot target, boolean append) {
        if (editsBlocked()) {
            return true;
        }
        if (append) {
            int sourceIndex = reorderSourceIndex();
            if (!java.util.Objects.equals(notebookKey(collectionId), reorderSourceNotebookId)) {
                return false;
            }
            return sourceIndex >= 0 && sourceIndex == slots.size() - 1;
        }
        if (target == null || target.page.id.equals(reorderSourceId)) {
            return true;
        }
        if (!sameNotebookForReorder(target)) {
            return false;
        }
        int sourceIndex = reorderSourceIndex();
        if (sourceIndex < 0) {
            return false;
        }
        int targetIndex = slots.indexOf(target);
        return targetIndex > 0 && sourceIndex == targetIndex - 1;
    }

    /** Confirm stays visible while the mode chip is up; greyed when the action is a no-op. */
    private void setModeConfirmEnabled(boolean enabled) {
        modeConfirm.setVisibility(View.VISIBLE);
        modeConfirm.setEnabled(enabled);
        modeConfirm.setAlpha(enabled ? 1f : 0.3f);
    }

    /**
     * Notebook name and current page index for Link / Reorder snackbars.
     * Totals stay on the top-left chrome only ({@code k/n}); snackbars omit
     * {@code /n} so two page numbers are easier to compare.
     */
    private String refOnScreen(PageSlot slot) {
        return nameOnScreen() + " " + slot.index;
    }

    private String nameOnScreen() {
        if (SCRATCHPAD.equals(collectionId)) {
            return getString(R.string.scratchpad);
        }
        if (shownNotebooks != null) {
            for (BoardRepository.NotebookInfo each : shownNotebooks) {
                if (each.id().equals(collectionId)) {
                    return each.title();
                }
            }
        }
        return "";
    }

    /**
     * Notebook name and k/n, read now. A rename or a deleted page above the
     * target changes the text the next time the page is shown.
     */
    private String pageRef(String pageId) {
        BoardRepository.PagePlace place = repository.placeOf(pageId);
        if (place == null) {
            return null;
        }
        String name = place.notebookId() == null
                ? getString(R.string.scratchpad)
                : titleOf(place.notebookId());
        if (name == null || name.isEmpty()) {
            return null;
        }
        return name + " " + (place.index() + 1) + "/" + place.count();
    }

    /** Opens that page the way tapping its notebook and scrolling there would. */
    private void openLinkedPage(String pageId) {
        BoardRepository.PagePlace place = repository.placeOf(pageId);
        if (place == null) {
            return;
        }
        List<Board> pages = repository.pages(place.notebookId());
        openNotebookOrScratch(place.notebookId(),
                CollectionNav.scrollYBefore(pages, place.index(), pageLayout()));
    }

    private List<Board> pagesIn(String id) {
        return repository.pages(notebookKey(id));
    }

    private void onScrolled(int scrollY) {
        if (inkView.hasSelection()) {
            // Selection captures touches; do not remount the viewport or pause
            // the (already paused) pen with Hold.SCROLL.
            refreshModeBar();
            return;
        }
        if (!scrolling) {
            scrolling = true;
            inkView.hold(PageInkView.Hold.SCROLL);
        }
        inkView.setContentScrollY(scrollY);
        refreshModeBar();
        scroller.removeCallbacks(scrollSettled);
        scroller.postDelayed(scrollSettled, SCROLL_SETTLE_MS);
    }

    private void onScrollSettled() {
        if (inkView.hasSelection()) {
            scrolling = false;
            updateExcludeRects();
            return;
        }
        scrolling = false;
        inkView.setContentScrollY(scroller.getScrollY());
        updateExcludeRects();
        inkView.release(PageInkView.Hold.SCROLL);
    }

    /** Above the page's bottom-right controls, right-aligned with them; below if there is no room above. */
    private FrameLayout.LayoutParams pageAnchoredLp(View anchor, View content) {
        content.measure(View.MeasureSpec.makeMeasureSpec(drawingArea.getWidth(), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(drawingArea.getHeight(), View.MeasureSpec.AT_MOST));
        int[] area = new int[2];
        int[] button = new int[2];
        drawingArea.getLocationOnScreen(area);
        anchor.getLocationOnScreen(button);
        int buttonTop = button[1] - area[1];
        int buttonBottom = buttonTop + anchor.getHeight();
        int top = buttonTop - dp(6) - content.getMeasuredHeight();
        if (top < 0) {
            top = Math.min(buttonBottom + dp(6),
                    Math.max(0, drawingArea.getHeight() - content.getMeasuredHeight()));
        }
        top = Math.max(0, top);
        int right = drawingArea.getWidth() - (button[0] - area[0] + anchor.getWidth());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.topMargin = top;
        lp.rightMargin = Math.max(dp(8), right);
        return lp;
    }

    /** Wipe (confirm) and Delete (real tear + undo chip, no confirm). */
    private void showPageMenu(PageSlot slot) {
        LinearLayout menu = panel();
        menu.setMinimumWidth(dp(200));
        addPanelButton(menu, getString(R.string.wipe), () -> confirmWipe(slot));
        addPanelButton(menu, getString(R.string.delete_page), () -> deletePage(slot));
        showOverlay(menu, pageAnchoredLp(slot.moreButton, menu), drawingArea);
    }

    private void togglePageRecord(PageSlot slot) {
        if (PageRecordSession.isRecording()) {
            stopPageRecord(slot);
        } else {
            requestMicThenRecord(slot);
        }
    }

    private void requestMicThenRecord(PageSlot slot) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            startPageRecord();
            return;
        }
        pendingRecordSlot = slot;
        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD_AUDIO);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        if (requestCode != REQ_RECORD_AUDIO) {
            super.onRequestPermissionsResult(requestCode, permissions, grantResults);
            return;
        }
        pendingRecordSlot = null;
        // Granted or denied: start either way. Deny → silent video (no fake tones).
        startPageRecord();
    }

    private void startPageRecord() {
        PageRecordSession session = PageRecordSession.start(this);
        syncRecordChrome();
        if (session.phase == PageRecordSession.Phase.FAILED) {
            showFeedback(getString(R.string.page_record_failed,
                    session.message == null ? "" : session.message));
            return;
        }
        showFeedback(session.micUsed
                ? getString(R.string.page_record_recording_mic)
                : getString(R.string.page_record_recording_silent), 120_000);
    }

    private void stopPageRecord(PageSlot slot) {
        PageRecordSession session = PageRecordSession.stop();
        syncRecordChrome();
        if (session.phase != PageRecordSession.Phase.STOPPED) {
            showFeedback(getString(R.string.page_record_failed,
                    session.message == null ? "stop" : session.message));
            return;
        }
        showFeedback(getString(R.string.page_record_stopped));
        exportPageVideo(slot, false);
    }

    /** Record / Stop label on every page chrome word. */
    private void syncRecordChrome() {
        boolean recording = PageRecordSession.isRecording();
        String label = getString(recording ? R.string.page_record_stop : R.string.page_record_start);
        for (PageSlot slot : slots) {
            slot.recordButton.setText(label);
            inkLabel(slot.recordButton, recording);
        }
        updateExcludeRects();
    }

    /**
     * Stroke-replay MP4 (or silent animation). Snapshots strokes read-only;
     * encode under files/page-record/. Never mutates ink/sync.
     */
    private void exportPageVideo(PageSlot slot, boolean animation) {
        Board page = slot.page;
        if (page.paper == null) {
            showFeedback(getString(R.string.page_record_not_ready));
            return;
        }
        if (!pageRecordInFlight.compareAndSet(false, true)) {
            return;
        }
        ArrayList<InkRenderer.InkStroke> strokes = new ArrayList<>(page.paper.touching(page.sliceIndex));
        float origin = page.paper.origin(page.sliceIndex);
        int width = page.paper.pageWidth;
        int height = Math.max(1, page.slicePx);
        showFeedback(getString(animation
                ? R.string.page_record_anim_working : R.string.page_record_working), 60_000);
        UiExecutors.renderer.execute(() -> {
            PageRecordState result = animation
                    ? pageRecord.exportAnimation(this, strokes, width, height, origin)
                    : pageRecord.exportPage(this, strokes, width, height, origin);
            main.post(() -> {
                pageRecordInFlight.set(false);
                if (result.phase != PageRecordState.Phase.DONE || result.outputMp4 == null) {
                    showFeedback(getString(R.string.page_record_failed,
                            result.message == null ? "" : result.message));
                    return;
                }
                String note = animation
                        ? getString(R.string.page_record_anim_done)
                        : (result.micAudio
                                ? getString(R.string.page_record_done)
                                : getString(R.string.page_record_done_silent));
                showFeedback(note);
                showPageVideoPreview(result.outputMp4, slot, !animation);
            });
        });
    }

    /** In-app play/pause/seek before Share / Delete / Re-record. */
    private void showPageVideoPreview(File mp4, PageSlot slot, boolean allowRerecord) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundColor(Color.WHITE);
        int pad = dp(12);
        box.setPadding(pad, pad, pad, pad);
        box.setClickable(true);

        VideoView video = new VideoView(this);
        Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".share", mp4);
        video.setVideoURI(uri);
        LinearLayout.LayoutParams videoLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(220));
        box.addView(video, videoLp);

        SeekBar seek = new SeekBar(this);
        box.addView(seek, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER_VERTICAL);
        Button play = tinyButton(getString(R.string.page_record_preview_play), 14);
        chromeWord(play);
        controls.addView(play, wrap());
        box.addView(controls, wrap());

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        Button share = tinyButton(getString(R.string.page_record_preview_share), 14);
        Button delete = tinyButton(getString(R.string.page_record_preview_delete), 14);
        Button close = tinyButton(getString(R.string.page_record_preview_close), 14);
        chromeWord(share);
        chromeWord(delete);
        chromeWord(close);
        actions.addView(share, wrap());
        LinearLayout.LayoutParams gap = wrap();
        gap.leftMargin = dp(14);
        actions.addView(delete, gap);
        if (allowRerecord) {
            Button rerecord = tinyButton(getString(R.string.page_record_preview_rerecord), 14);
            chromeWord(rerecord);
            LinearLayout.LayoutParams rLp = wrap();
            rLp.leftMargin = dp(14);
            actions.addView(rerecord, rLp);
            onTap(rerecord, v -> {
                dismissOverlay();
                // noinspection ResultOfMethodCallIgnored
                mp4.delete();
                requestMicThenRecord(slot);
            });
        }
        LinearLayout.LayoutParams cLp = wrap();
        cLp.leftMargin = dp(14);
        actions.addView(close, cLp);
        LinearLayout.LayoutParams actionsLp = wrap();
        actionsLp.topMargin = dp(10);
        box.addView(actions, actionsLp);

        final boolean[] scrubbing = {false};
        final Runnable tick = new Runnable() {
            @Override
            public void run() {
                if (overlay == null || scrubbing[0]) {
                    return;
                }
                int dur = Math.max(1, video.getDuration());
                seek.setMax(dur);
                seek.setProgress(Math.max(0, video.getCurrentPosition()));
                if (video.isPlaying()) {
                    main.postDelayed(this, 200);
                }
            }
        };
        video.setOnPreparedListener(mp -> {
            seek.setMax(Math.max(1, mp.getDuration()));
            mp.setLooping(false);
            video.start();
            play.setText(R.string.page_record_preview_pause);
            main.post(tick);
        });
        video.setOnCompletionListener(mp -> play.setText(R.string.page_record_preview_play));
        onTap(play, v -> {
            if (video.isPlaying()) {
                video.pause();
                play.setText(R.string.page_record_preview_play);
            } else {
                video.start();
                play.setText(R.string.page_record_preview_pause);
                main.post(tick);
            }
        });
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (fromUser) {
                    video.seekTo(progress);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
                scrubbing[0] = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                scrubbing[0] = false;
                video.seekTo(seekBar.getProgress());
                main.post(tick);
            }
        });
        onTap(share, v -> shareMp4(mp4));
        onTap(delete, v -> {
            dismissOverlay();
            // noinspection ResultOfMethodCallIgnored
            mp4.delete();
        });
        onTap(close, v -> dismissOverlay());

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                Math.min(root.getWidth() - dp(24), dp(360)),
                FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER;
        showOverlay(box, lp, root);
        // Keep VideoView playing: don't dismiss on scrim until Close/Delete.
        if (overlay != null) {
            overlay.setOnClickListener(null);
            overlay.setClickable(true);
        }
    }

    private void shareMp4(File mp4) {
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".share", mp4);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("video/mp4");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, getString(R.string.page_record_export)));
        } catch (Exception e) {
            Log.w("zd-page-record", "share mp4 failed", e);
            showFeedback(getString(R.string.page_record_failed, e.getMessage()));
        }
    }

    /**
     * Share one Ready page as PNG via the system sheet. Snapshot strokes on the
     * main thread; render + FileProvider write off it. Never mutates ink/sync.
     */
    private void sharePage(PageSlot slot) {
        Board page = slot.page;
        if (page.paper == null) {
            showFeedback(getString(R.string.share_not_ready));
            return;
        }
        if (!shareInFlight.compareAndSet(false, true)) {
            return;
        }
        ArrayList<InkRenderer.InkStroke> strokes = new ArrayList<>(page.paper.touching(page.sliceIndex));
        float origin = page.paper.origin(page.sliceIndex);
        int width = page.paper.pageWidth;
        int height = Math.max(1, page.slicePx);
        String pageId = page.id;
        File cache = getCacheDir();
        UiExecutors.renderer.execute(() -> {
            File png;
            try {
                png = PageInkView.writeSharePng(cache, pageId, strokes, width, height, origin);
            } catch (Exception e) {
                Log.w("zd-share", "share failed", e);
                png = null;
            }
            File out = png;
            main.post(() -> {
                shareInFlight.set(false);
                if (out == null) {
                    showFeedback(getString(R.string.share_failed));
                    return;
                }
                Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".share", out);
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("image/png");
                send.putExtra(Intent.EXTRA_STREAM, uri);
                send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivity(Intent.createChooser(send, getString(R.string.share_page)));
            });
        });
    }

    private void confirmWipe(PageSlot slot) {
        if (editsBlocked()) {
            return;
        }
        LinearLayout box = panel();
        box.addView(panelText(getString(R.string.wipe_page_title), 15));
        box.addView(panelText(getString(R.string.wipe_page_body), 13));
        addCancelConfirmRow(box, getString(R.string.wipe), () -> wipe(slot), true);
        showOverlay(box, pageAnchoredLp(slot.moreButton, box), drawingArea);
    }

    /**
     * Real delete (no confirm): one in-memory tear on the open sheet, then the
     * ~5s Undo chip. Timeout / dismiss / next delete / next ink edit commits.
     * Never verify with {@code placeOf} here — it replays every notebook on
     * the main thread (the v171–v188 delete freeze).
     */
    private void deletePage(PageSlot slot) {
        if (editsBlocked()) {
            return;
        }
        String pageId = slot.page.id;
        int index = slots.indexOf(slot);
        dismissOverlay();
        cancelMode();
        if (!repository.deletePage(pageId)) {
            showFeedback(getString(R.string.delete_failed));
            return;
        }
        inkView.invalidatePage(pageId);
        List<Board> pages = pagesIn(collectionId);
        ++loadGeneration;
        int target = index < 0 || pages.isEmpty()
                ? effectiveScrollY()
                : CollectionNav.scrollYBefore(pages, Math.min(index, pages.size() - 1), pageLayout());
        showReady(collectionId, pages, target);
        showBottomChip(false);
    }

    /** Hide the chip without committing — only after a successful Undo. */
    private void hideDeleteUndoBar() {
        deleteUndoBar.removeCallbacks(clearDeleteUndo);
        deleteUndoBar.removeCallbacks(clearSoftLimit);
        softLimitShowing = false;
        if (deleteUndoBar.getVisibility() != View.GONE) {
            deleteUndoBar.setVisibility(View.GONE);
            updateExcludeRects();
        }
    }

    private void commitDeleteUndo() {
        hideDeleteUndoBar();
        repository.commitPendingDelete();
    }

    private void undoPendingDelete() {
        hideDeleteUndoBar();
        if (!repository.undoPendingDelete()) {
            showFeedback(getString(R.string.delete_failed));
            return;
        }
        reloadPages(effectiveScrollY());
    }

    /** Rename / Place / Archive / Delete — anchored on the active-notebook chip. */
    private void showNotebookMenu(String id) {
        BoardRepository.NotebookInfo info = notebookById(id);
        if (info == null) {
            info = notebookByIdIn(repository.notebooks(), id);
        }
        if (info == null) {
            return;
        }
        boolean archived = info.archived();
        View anchor = activeNotebookButton;
        LinearLayout menu = panel();
        menu.setMinimumWidth(Math.max(dp(200), anchor.getWidth()));
        addPanelButton(menu, getString(R.string.rename), () -> showNameForm(id, anchor, null, null));
        if (!archived) {
            addPanelButton(menu, getString(R.string.place_under), () -> showPlaceUnderMenu(id));
            addPanelButton(menu, getString(R.string.make_top_level), () -> placeNotebook(id, null, null));
        }
        addPanelButton(menu, getString(archived ? R.string.unarchive : R.string.archive),
                () -> setNotebookArchived(id, !archived));
        addPanelButton(menu, getString(R.string.delete), () -> confirmDelete(id, anchor));
        showOverlay(menu, anchoredLp(anchor, menu), root);
    }

    /** Archive flag only — parent pointer stays; default hierarchy hides the row. */
    private void setNotebookArchived(String id, boolean archived) {
        if (editsBlocked()) {
            return;
        }
        dismissOverlay();
        repository.setNotebookArchived(id, archived);
        rebuildNotebookTabs(repository.notebooks());
        if (archived && id.equals(notebookKey(collectionId))) {
            // Drop MRU so openNotebooks does not reopen the just-archived row.
            if (id.equals(notebookId)) {
                notebookId = null;
            }
            reopenAfterNotebookGone(repository.notebooks());
        }
    }

    /**
     * In-window Move destination picker (not snackbar+nav). Appends the page
     * as newest in the chosen notebook. Uses the shared hierarchy menu.
     */
    private void showMoveMenu(PageSlot slot) {
        if (editsBlocked()) {
            return;
        }
        // Reseat by id — Ready list is SoT; missing id means the slot is stale.
        Board live = livePageIn(notebookKey(collectionId), slot.page.id);
        if (live == null) {
            showFeedback(getString(R.string.move_failed));
            reloadPages(effectiveScrollY());
            return;
        }
        cancelMode();
        commitDeleteUndo();
        hideLassoMenu();
        showNotebookHierarchyMenu(null, true, slot, notebookId -> movePageToNotebook(live.id, notebookId));
    }

    /**
     * Place under parent picker — same hierarchy menu as Move, with self and
     * descendants omitted.
     */
    private void showPlaceUnderMenu(String notebookId) {
        if (editsBlocked() || notebookId == null || notebookById(notebookId) == null) {
            return;
        }
        showNotebookHierarchyMenu(subtreeIds(notebookId), false, null,
                parentId -> placeNotebook(notebookId, parentId, null));
    }

    /**
     * The one tree write from the UI: Make top-level, Place under… and the
     * menu drag all land here. The repository call is a single row write, so a
     * refusal leaves every notebook where it was; the tabs reread the truth.
     */
    private void placeNotebook(String notebookId, String parentId, String beforeId) {
        if (editsBlocked()) {
            return;
        }
        if (!repository.placeNotebook(notebookId, parentId, beforeId)) {
            showFeedback(getString(R.string.place_failed));
        }
        rebuildNotebookTabs(repository.notebooks());
    }

    /**
     * Shared indented notebook hierarchy for the chip switcher, Move destination
     * and Place-under parent. Panel spans nearly the full drawing-area width;
     * rows pack into ~180dp columns when the tree is taller than one screen so
     * large libraries need far less vertical scrolling (v145; lost in v148 tip
     * rollback). Hold a row to drag: {@link NotebookDrag}. Icon foot: Scratchpad+Archive.
     */
    private void showNotebookHierarchyMenu(
            HashSet<String> skipIds,
            boolean includeNewNotebook,
            PageSlot moveAfter,
            NotebookPick onPick) {
        boolean archived = includeNewNotebook && archiveView; // before dismissOverlay clear
        if (!includeNewNotebook) {
            archiveView = false;
        }
        // Always lay out in the drawing band so height is the ink area, not the
        // full window (top bars must not shrink it).
        LinearLayout list = hierarchyPanel();
        int margin = dp(8);
        int hostW = drawingArea.getWidth() > 0 ? drawingArea.getWidth() : root.getWidth();
        int hostH = drawingArea.getHeight() > 0 ? drawingArea.getHeight() : root.getHeight();
        int panelW = Math.max(dp(280), hostW - 2 * margin);
        int iconRowH = includeNewNotebook ? dp(48) : 0;
        int maxH = Math.max(dp(280),
                hostH - margin - list.getPaddingTop() - list.getPaddingBottom() - iconRowH);
        int innerW = Math.max(dp(200), panelW - list.getPaddingLeft() - list.getPaddingRight());

        ArrayList<HierarchyRow> rows = new ArrayList<>();
        collectNotebookHierarchy(rows, hierarchyTree(archived), null, 0, skipIds, onPick);
        if (rows.isEmpty()) {
            rows.add(new HierarchyRow(getString(R.string.no_place_target), 0, null, null, null));
        }
        if (includeNewNotebook && !archived) {
            String parent = moveAfter == null ? notebookKey(collectionId) : null;
            String createParent = parent;
            rows.add(new HierarchyRow(getString(R.string.new_notebook_item), 0,
                    () -> showNameForm(null, null, createParent, moveAfter), null, null));
        }
        NotebookDrag drag = archived ? null : new NotebookDrag(list,
                () -> showNotebookHierarchyMenu(skipIds, includeNewNotebook, moveAfter, onPick));

        int colMin = dp(180);
        int rowH = dp(48);
        int rowsFit = Math.max(1, maxH / rowH);
        int byWidth = Math.max(1, innerW / colMin);
        int byHeight = Math.max(1, (rows.size() + rowsFit - 1) / rowsFit);
        int cols = rows.size() <= rowsFit ? 1 : Math.min(byWidth, byHeight);
        int perCol = (rows.size() + cols - 1) / cols;
        int colW = Math.max(colMin, innerW / cols);

        LinearLayout columns = new LinearLayout(this);
        columns.setOrientation(LinearLayout.HORIZONTAL);
        for (int c = 0; c < cols; c++) {
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            int start = c * perCol;
            int end = Math.min(rows.size(), start + perCol);
            for (int i = start; i < end; i++) {
                HierarchyRow row = rows.get(i);
                if (row.action() == null) {
                    col.addView(panelText(row.label(), 14));
                } else {
                    Button item = addPanelButton(col, row.label(), row.depth(), row.action());
                    if (drag != null && row.id() != null) {
                        drag.add(item, row);
                    }
                }
            }
            columns.addView(col, new LinearLayout.LayoutParams(colW, LinearLayout.LayoutParams.WRAP_CONTENT));
        }

        View body = columns;
        int contentW = colW * cols;
        if (contentW > innerW) {
            HorizontalScrollView hScroll = new HorizontalScrollView(this);
            hScroll.setHorizontalScrollBarEnabled(false);
            hScroll.addView(columns, new FrameLayout.LayoutParams(contentW, FrameLayout.LayoutParams.WRAP_CONTENT));
            body = hScroll;
        }
        columns.measure(
                View.MeasureSpec.makeMeasureSpec(contentW, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int treeH = columns.getMeasuredHeight();
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(false);
        scroll.addView(body, matchWrap());
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                treeH > maxH ? maxH : LinearLayout.LayoutParams.WRAP_CONTENT);
        list.addView(scroll, scrollLp);
        if (includeNewNotebook) {
            list.addView(hierarchyIconRow(skipIds, moveAfter, onPick, archived));
        }
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(panelW, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        showOverlay(list, lp, drawingArea);
        archiveView = archived;
    }

    private LinearLayout hierarchyIconRow(
            HashSet<String> skipIds, PageSlot moveAfter, NotebookPick onPick, boolean archived) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        ImageButton scratch = iconButton(R.drawable.ic_scratchpad, R.string.scratchpad);
        onTap(scratch, v -> { dismissOverlay(); onPick.onPick(null); });
        ImageButton archive = iconButton(
                R.drawable.ic_archive, archived ? R.string.notebooks : R.string.archive);
        styleTool(archive, archived);
        onTap(archive, v -> {
            archiveView = !archived;
            showNotebookHierarchyMenu(skipIds, true, moveAfter, onPick);
        });
        row.addView(scratch, iconLp(0));
        row.addView(archive, iconLp(4));
        LinearLayout.LayoutParams lp = wrap();
        lp.topMargin = dp(4);
        row.setLayoutParams(lp);
        return row;
    }

    private void collectNotebookHierarchy(
            ArrayList<HierarchyRow> rows,
            HashMap<String, ArrayList<BoardRepository.NotebookInfo>> tree,
            String parentId,
            int depth,
            HashSet<String> skipIds,
            NotebookPick onPick) {
        for (BoardRepository.NotebookInfo each : tree.getOrDefault(parentId, new ArrayList<>())) {
            if (skipIds != null && skipIds.contains(each.id())) continue;
            String id = each.id();
            rows.add(new HierarchyRow(each.title(), depth, () -> onPick.onPick(id), id, parentId));
            collectNotebookHierarchy(rows, tree, id, depth + 1, skipIds, onPick);
        }
    }

    /** {@code id} is null for "+ New notebook" and the empty hint; {@code parentId} is the parent as shown. */
    private record HierarchyRow(String label, int depth, Runnable action, String id, String parentId) {
    }

    /**
     * Hold a notebook row, drag, release. Upper half of a row = before it as a
     * sibling; lower half = into it as its last child; empty panel space =
     * top-level, last. While a row is held the pointer only moves {@link #slot},
     * and both the mark on screen and the one {@link #placeNotebook} call on
     * release are read from that slot alone. Every end of a hold — drop, drop
     * nowhere, cancel — ends the hold first and then rebuilds the menu once.
     */
    private final class NotebookDrag implements View.OnTouchListener {
        private final ArrayList<Button> items = new ArrayList<>();
        private final View panel;
        private final Runnable reshow;
        private final int[] at = new int[2];
        /** The held row; null when nothing is held. */
        private Button held;
        /** The held notebook and everything under it: never a target. */
        private HashSet<String> subtree;
        /** Where a release now would file the held notebook; null = nowhere. */
        private Slot slot;

        /** Into {@code row} as its last child, or before it; {@code row} null is the root (top-level, last). */
        private record Slot(Button row, boolean into) {
            String parentId() {
                return row == null ? null : into ? rowOf(row).id() : rowOf(row).parentId();
            }

            String beforeId() {
                return into ? null : rowOf(row).id();
            }
        }

        NotebookDrag(View panel, Runnable reshow) {
            this.panel = panel;
            this.reshow = reshow;
        }

        /** A notebook row: holdable, and a drop target. */
        void add(Button item, HierarchyRow row) {
            item.setTag(row);
            item.setOnLongClickListener(v -> hold(item));
            item.setOnTouchListener(this);
            items.add(item);
        }

        private boolean hold(Button item) {
            held = item;
            subtree = subtreeIds(rowOf(item).id());
            // The finger's events belong to this listener from here on; neither
            // the button's pressed look nor the ScrollView may act on them.
            item.setPressed(false);
            item.getParent().requestDisallowInterceptTouchEvent(true);
            item.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
            for (Button each : items) {
                if (each != item && subtree.contains(rowOf(each).id())) {
                    each.setAlpha(0.4f);
                }
            }
            return true;
        }

        @Override
        public boolean onTouch(View v, MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                UiClick.play(v.getContext());
            }
            if (held == null) {
                return false;
            }
            if (action == MotionEvent.ACTION_MOVE) {
                moveTo(slotAt(event.getRawX(), event.getRawY()));
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                release(action == MotionEvent.ACTION_UP);
            }
            return true;
        }

        /** The slot under a screen point: half a row, the panel's empty space, or nowhere. */
        private Slot slotAt(float x, float y) {
            if (!contains(panel, x, y)) {
                return null;
            }
            for (Button each : items) {
                if (contains(each, x, y)) {
                    return subtree.contains(rowOf(each).id()) ? null : new Slot(each, y >= at[1] + each.getHeight() / 2f);
                }
            }
            return new Slot(null, true);
        }

        private void moveTo(Slot next) {
            if (Objects.equals(next, slot)) {
                return;
            }
            if (slot != null) {
                markedRow(slot).setBackground(null);
            }
            slot = next;
            if (slot != null) {
                Button row = markedRow(slot);
                row.setBackground(slot.row() == null ? new Underline(dp(2), dp(8), true)
                        : slot.into() ? outline()
                        : new InsetDrawable(new ColorDrawable(Color.BLACK), dp(8), 0, dp(8), row.getHeight() - dp(2)));
            }
        }

        /** The row that carries the slot's mark: its own, or the last row for the root. */
        private Button markedRow(Slot slot) {
            return slot.row() != null ? slot.row() : items.get(items.size() - 1);
        }

        /**
         * Ends the hold before anything else: the rebuild removes this panel in
         * the middle of the touch dispatch, and the framework answers that with
         * one more CANCEL to this row, which must find nothing held.
         */
        private void release(boolean place) {
            Button row = held;
            held = null;
            if (place && slot != null) {
                placeNotebook(rowOf(row).id(), slot.parentId(), slot.beforeId());
            }
            reshow.run();
        }

        private static HierarchyRow rowOf(Button item) {
            return (HierarchyRow) item.getTag();
        }

        /** Screen hit test; leaves the view's screen origin in {@link #at}. */
        private boolean contains(View view, float x, float y) {
            view.getLocationOnScreen(at);
            return x >= at[0] && x < at[0] + view.getWidth() && y >= at[1] && y < at[1] + view.getHeight();
        }

        private Drawable outline() {
            return inkBox(4, 1);
        }
    }

    private void movePageToNotebook(String pageId, String targetNotebookId) {
        if (pageId == null) {
            return;
        }
        Board live = livePageIn(notebookKey(collectionId), pageId);
        boolean ok = live != null;
        if (ok) {
            repository.saveInk(live);
            ok = repository.movePageToNotebook(pageId, targetNotebookId);
        }
        if (!ok) {
            LaunchLog.mark("Move refused "
                    + (targetNotebookId == null ? "scratchpad" : targetNotebookId));
            showFeedback(getString(R.string.move_failed));
        }
        reloadPages(effectiveScrollY());
    }

    private Board livePageIn(String notebookKey, String pageId) {
        if (pageId == null) {
            return null;
        }
        for (Board page : repository.pages(notebookKey)) {
            if (pageId.equals(page.id)) {
                return page;
            }
        }
        return null;
    }

    private interface NotebookPick { // null = Scratchpad
        void onPick(String notebookId);
    }

    /** Roomier than {@link #panel()} for deep Move / Place-under trees. */
    private LinearLayout hierarchyPanel() {
        LinearLayout list = panel();
        list.setMinimumWidth(dp(280));
        list.setPadding(dp(10), dp(8), dp(10), dp(8));
        return list;
    }

    /** {@code id} and everything shown under it. */
    private HashSet<String> subtreeIds(String id) {
        HashMap<String, ArrayList<BoardRepository.NotebookInfo>> tree = notebookTree();
        ArrayList<String> queue = new ArrayList<>();
        queue.add(id);
        for (int i = 0; i < queue.size(); i++) {
            for (BoardRepository.NotebookInfo each : tree.getOrDefault(queue.get(i), new ArrayList<>())) {
                queue.add(each.id());
            }
        }
        return new HashSet<>(queue);
    }

    /**
     * Create / rename. When {@code moveAfter} is set (Move → + New notebook),
     * the page is filed into the created notebook instead of opening it empty.
     * {@code parentId} null = top-level; omit {@code moveAfter} for create/rename only.
     */
    private void showNameForm(String id, View anchor, String parentId, PageSlot moveAfter) {
        if (editsBlocked()) {
            return;
        }
        LinearLayout form = panel();
        form.addView(panelText(getString(id == null ? R.string.new_notebook : R.string.rename_notebook), 15));
        EditText name = new EditText(this);
        name.setSingleLine(true);
        name.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setImeOptions(EditorInfo.IME_ACTION_DONE);
        name.setHint(R.string.notebook_name_hint);
        name.setTextColor(Color.BLACK);
        name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        name.setMinWidth(dp(260));
        if (id != null) {
            name.setText(titleOf(id));
            name.setSelectAllOnFocus(true);
        }
        form.addView(name, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        Runnable submit = () -> {
            String text = name.getText().toString();
            if (text.trim().isEmpty()) {
                return;
            }
            if (editsBlocked()) {
                return;
            }
            dismissOverlay();
            if (id != null) {
                repository.renameNotebook(id, text);
                rebuildNotebookTabs(repository.notebooks());
                styleTabs();
                return;
            }
            BoardRepository.NotebookInfo created = repository.createNotebook(text, parentId);
            rebuildNotebookTabs(repository.notebooks());
            if (created == null) {
                styleTabs();
            } else if (moveAfter != null && moveAfter.page != null) {
                // Moved page is the first real page — do not seed a blank ahead of it.
                movePageToNotebook(moveAfter.page.id, created.id());
            } else {
                if (pageHeight > 0
                        && repository.ensureSheet(created.id(), createPageWidth(), pageHeight)) {
                    repository.ensureFirstPage(created.id()); // Create (+) path; not soft trailing
                }
                openNotebook(created.id(), null);
            }
        };
        name.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit.run();
                return true;
            }
            return false;
        });
        // Empty name must leave the form open — confirm does not dismiss first.
        addCancelConfirmRow(form, getString(id == null ? R.string.create : R.string.save),
                submit, false);

        if (anchor != null) {
            showOverlay(form, anchoredLp(anchor, form), root);
        } else {
            showOverlay(form, centeredLp(), drawingArea);
        }
        focusEdit(name);
    }

    private void confirmDelete(String id, View anchor) {
        if (editsBlocked()) {
            return;
        }
        // pages() is Ready-only; ensure so the count is real.
        repository.ensureSheet(id, createPageWidth(), pageHeight > 0 ? pageHeight : 800);
        int pages = repository.pages(id).size();
        LinearLayout box = panel();
        box.addView(panelText(getString(R.string.delete_notebook_title, titleOf(id)), 15));
        box.addView(panelText(pages == 0
                ? getString(R.string.delete_notebook_empty)
                : getResources().getQuantityString(R.plurals.delete_notebook_pages, pages, pages), 13));
        if (subtreeIds(id).size() > 1) {
            box.addView(panelText(getString(R.string.delete_notebook_children), 13));
        }
        addCancelConfirmRow(box, getString(R.string.delete), () -> {
            repository.deleteNotebook(id);
            collectionNav.clear(id);
            int cut = trail.indexOf(id);
            if (cut >= 0) {
                trail.subList(cut, trail.size()).clear();
            }
            boolean opened = id.equals(collectionId);
            rebuildNotebookTabs(repository.notebooks());
            if (opened) {
                reopenAfterNotebookGone(null);
            }
        }, true);
        showOverlay(box, anchoredLp(anchor, box), root);
    }

    /**
     * Cancel + primary action row. When {@code dismissFirst}, overlay closes before
     * {@code onConfirm} (wipe/delete). When false, caller validates then dismisses
     * (name form keeps the form open on empty input).
     */
    private void addCancelConfirmRow(LinearLayout box, String confirmLabel, Runnable onConfirm,
                                     boolean dismissFirst) {
        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.END);
        Button cancel = tinyButton(getString(R.string.cancel), 15);
        cancel.setMinimumHeight(dp(48));
        onTap(cancel, v -> dismissOverlay());
        Button confirm = tinyButton(confirmLabel, 15);
        confirm.setMinimumHeight(dp(48));
        styleButton(confirm, true);
        onTap(confirm, v -> {
            if (dismissFirst) {
                dismissOverlay();
            }
            if (onConfirm != null) {
                onConfirm.run();
            }
        });
        actions.addView(cancel, wrap());
        LinearLayout.LayoutParams lp = wrap();
        lp.leftMargin = dp(8);
        actions.addView(confirm, lp);
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actionsLp.topMargin = dp(8);
        box.addView(actions, actionsLp);
    }

    /** End-aligned Close row for the launch-log panel (Settings has no Close — gear toggles). */
    private void addCloseActionsRow(LinearLayout box, int topMarginPx) {
        Button close = tinyButton(getString(R.string.close), 15);
        styleButton(close, true);
        onTap(close, v -> dismissOverlay());
        LinearLayout actions = new LinearLayout(this);
        actions.setGravity(Gravity.END);
        actions.addView(close, wrap());
        LinearLayout.LayoutParams actionsLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        actionsLp.topMargin = topMarginPx;
        box.addView(actions, actionsLp);
    }

    /** Gear toggles Settings (second tap / any open overlay dismisses). Scrim tap also closes. */
    private void toggleSettings() {
        if (overlay != null) {
            dismissOverlay();
            return;
        }
        showSettings();
    }

    private void showSettings() {
        settingsGeneration++;
        SyncConfig config = SyncConfig.load(this);
        if (config.hasGoogleAccount() && !config.syncOn()) {
            SyncConfig.setSyncOn(this, true);
            config = SyncConfig.load(this);
        }
        LinearLayout box = panel();
        box.setPadding(dp(10), dp(12), dp(10), dp(12));

        String identity = config.hasGoogleAccount()
                ? (config.googleEmail().isEmpty() ? config.googleSub() : config.googleEmail())
                : getString(R.string.settings_not_signed_in);
        box.addView(panelText(identity, 13));

        addSettingsAction(box, buildUiSizeSection(), dp(8));

        Button sendDiag = tinyButton(getString(R.string.settings_send_diagnostics), 13);
        styleButton(sendDiag, false);
        onTap(sendDiag, v -> {
            com.zetteldraw.penpoc.sync.DiagnosticsUploader.sendNow(this);
            showFeedback(getString(R.string.settings_send_diagnostics));
        });
        addSettingsAction(box, sendDiag, dp(8));
        long diagAt = com.zetteldraw.penpoc.sync.DiagnosticsPrefs.lastUploadAt(this);
        String diagLast = diagAt <= 0
                ? getString(R.string.settings_diagnostics_never)
                : getString(R.string.settings_diagnostics_last,
                        new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                                .format(new java.util.Date(diagAt)));
        addSettingsAction(box, panelText(diagLast, 11), dp(2));

        TextView statusLine = panelText("", 13);
        statusLine.setVisibility(View.GONE);

        Button compact = tinyButton(getString(R.string.settings_compact_backup), 16);
        styleButton(compact, true);
        compact.setBackground(inkBox(6, 2, 0xFF707070)); // mid grey; #3A3A3A≈black on Kaleido
        compact.setTextColor(0xFFF4F4F0);
        compact.setPadding(dp(12), dp(12), dp(12), dp(12));
        TextView lastBackup = panelText(lastBackupLabel(), 12);
        lastBackup.setTextColor(0xFF666666);
        onTap(compact, v -> startCompactBackup(compact, statusLine, lastBackup));
        addSettingsAction(box, compact, dp(10));
        addSettingsAction(box, lastBackup, dp(6));
        addSettingsAction(box, statusLine, dp(6));

        com.zetteldraw.penpoc.data.SyncStore syncStore = ZettelData.repository(this);
        PrepareGate.heal(syncStore, SyncConfig.lastRestoreAt(this), System.currentTimeMillis());
        long lastOk = syncStore.lastSyncedAt();
        long lastRestoreAt = SyncConfig.lastRestoreAt(this);
        if (lastRestoreAt > 0) {
            String when = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                    .format(new java.util.Date(lastRestoreAt));
            addSettingsAction(box, panelText(getString(R.string.settings_last_restore,
                    when,
                    SyncConfig.lastRestoreNotebooks(this),
                    SyncConfig.lastRestorePages(this)), 11), dp(4));
        } else if (config.hasGoogleAccount()) {
            addSettingsAction(box, panelText(getString(R.string.settings_last_restore_never), 11), dp(4));
        }
        if (config.hasGoogleAccount() && !SyncConfig.sessionExpired(this)
                && SyncConfig.liveWriter(this) && SyncConfig.writerBlockMessage(this).isEmpty()) {
            String since = SyncConfig.sotSince(this) <= 0L ? "--:--"
                    : new java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                    .format(new java.util.Date(SyncConfig.sotSince(this)));
            addSettingsAction(box, panelText(getString(R.string.sot_this_device, since), 11), dp(4));
        }
        String writerBlock = SyncConfig.writerBlockMessage(this);
        boolean sessionExpired = SyncConfig.sessionExpired(this);
        String prepareBlockReason = sessionExpired
                ? getString(R.string.settings_sign_in_expired)
                : !config.hasGoogleAccount()
                ? getString(R.string.settings_prepare_need_sign_in)
                : !config.enabled() ? getString(R.string.settings_prepare_need_sync)
                : !writerBlock.isEmpty() || !SyncConfig.liveWriter(this)
                ? getString(R.string.settings_prepare_need_live)
                : !PrepareGate.restoreComplete(restoreFrozen(), lastOk,
                        syncStore.pullCursor(), lastRestoreAt)
                ? getString(R.string.settings_prepare_need_restore)
                : getString(R.string.settings_prepare_hint_ready);
        boolean canPrepare = getString(R.string.settings_prepare_hint_ready).equals(prepareBlockReason);

        if (sessionExpired) {
            statusLine.setVisibility(View.VISIBLE);
            statusLine.setText(R.string.settings_sign_in_expired);
        } else {
            // Same status line as Prepare progress; quiet like last back-up.
            String prepareLine = PrepareOutcome.line(this,
                    ZettelData.repository(this).maxOutboxQueuedAt(),
                    writerBlock.isEmpty());
            if (prepareLine != null) {
                statusLine.setVisibility(View.VISIBLE);
                statusLine.setTextColor(0xFF666666);
                statusLine.setText(prepareLine);
            }
        }

        LinearLayout footer = new LinearLayout(this);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER_VERTICAL);

        Button accountBtn;
        if (!config.hasGoogleAccount() || sessionExpired) {
            accountBtn = settingsFooterLink(footer, getString(R.string.settings_sign_in_google), 0);
            onTap(accountBtn, v -> beginGoogleSignIn(accountBtn, statusLine, null));
        } else {
            accountBtn = settingsFooterLink(footer, getString(R.string.settings_sign_out), 0);
            onTap(accountBtn, v -> {
                SyncConfig.signOut(this);
                PrepareOutcome.clear(this);
                dismissOverlay();
                showFeedback(getString(R.string.settings_not_signed_in));
            });
        }
        int gap = dp(8);
        Button prepare = settingsFooterLink(footer, getString(R.string.settings_prepare_transfer), gap);
        prepare.setEnabled(canPrepare);
        prepare.setAlpha(canPrepare ? 1f : 0.35f);
        if (canPrepare) {
            onTap(prepare, v -> startPrepareTransfer(prepare, statusLine));
        }
        // Empty/unseeded signed-in device: explicit Retry restore (no Sync now on Play).
        boolean needsRestore = config.hasGoogleAccount() && !sessionExpired
                && !PrepareGate.restoreComplete(restoreFrozen(), lastOk,
                        syncStore.pullCursor(), lastRestoreAt);
        if (needsRestore) {
            Button retryRestore = settingsFooterLink(footer, getString(R.string.settings_retry_restore), gap);
            onTap(retryRestore, v -> {
                dismissOverlay();
                startCloudRestore(getString(R.string.settings_claim_yours));
            });
        }
        Button launchLog = settingsFooterLink(footer, getString(R.string.settings_launch_log), gap);
        onTap(launchLog, v -> showLaunchLog());

        LinearLayout.LayoutParams footLp = wrap();
        footLp.topMargin = dp(14);
        footLp.gravity = Gravity.CENTER_HORIZONTAL;
        box.addView(footer, footLp);
        addSettingsAction(box, panelText(prepareBlockReason, 11), dp(2));

        int maxW = Math.max(dp(280), root.getWidth() - dp(12));
        footer.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int footW = footer.getMeasuredWidth();
        int padSide = maxW - footW >= dp(20) ? dp(10) : Math.max(dp(4), (maxW - footW) / 2);
        box.setPadding(padSide, dp(12), padSide, dp(12));
        int width = Math.min(Math.max(footW + padSide * 2, dp(280)), maxW);
        final int maxH = Math.max(dp(240), Math.round(root.getHeight() * 0.78f));
        ScrollView scroll = new ScrollView(this) {
            @Override protected void onMeasure(int w, int h) {
                super.onMeasure(w, MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST));
            }
        };
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        scroll.addView(box, new FrameLayout.LayoutParams(width, FrameLayout.LayoutParams.WRAP_CONTENT));
        FrameLayout.LayoutParams scrollLp = anchoredLp(settingsButton, scroll);
        scrollLp.width = width;
        scrollLp.height = FrameLayout.LayoutParams.WRAP_CONTENT;
        showOverlay(scroll, scrollLp, root);
    }

    private Button settingsFooterLink(LinearLayout footer, String label, int leftMarginPx) {
        Button b = tinyButton(label, 12);
        b.setMinimumWidth(0);
        b.setMinimumHeight(dp(36));
        b.setPadding(dp(1), 0, dp(1), 0);
        b.setSingleLine(true);
        b.setEllipsize(null);
        b.setHorizontallyScrolling(true);
        LinearLayout.LayoutParams lp = wrap();
        lp.leftMargin = leftMarginPx;
        footer.addView(b, lp);
        return b;
    }

    private void addSettingsAction(LinearLayout box, View row, int topMarginPx) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = topMarginPx;
        box.addView(row, lp);
    }

    /**
     * Display &amp; Text Size: small A · snap SeekBar · large A; Bold.
     * Apply size only on thumb release (no recreate while dragging).
     */
    private LinearLayout buildUiSizeSection() {
        LinearLayout section = new LinearLayout(this);
        section.setOrientation(LinearLayout.VERTICAL);
        // SeekBar + A samples are enough; no separate "UI size" title.

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(4), 0, dp(2));

        TextView smallA = new TextView(this);
        smallA.setText(R.string.settings_ui_size_sample);
        smallA.setTextColor(Color.BLACK);
        smallA.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        smallA.setPadding(0, 0, dp(6), 0);
        row.addView(smallA, wrap());

        UiScale.Size[] sizes = UiScale.Size.values();
        UiScale.Size selected = UiScale.load(this);

        SeekBar bar = new SeekBar(this);
        bar.setMax(sizes.length - 1);
        bar.setProgress(selected.ordinal());
        bar.setKeyProgressIncrement(1);
        bar.setPadding(dp(8), dp(8), dp(8), dp(8));
        bar.setMinHeight(dp(40));
        GradientDrawable track = new GradientDrawable();
        track.setColor(Color.BLACK);
        track.setSize(-1, dp(2));
        track.setCornerRadius(dp(1));
        bar.setProgressDrawable(new InsetDrawable(track, 0, dp(18), 0, dp(18)));
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(Color.WHITE);
        thumb.setStroke(dp(2), Color.BLACK);
        thumb.setSize(dp(22), dp(22));
        bar.setThumb(thumb);
        bar.setSplitTrack(false);
        GradientDrawable tick = new GradientDrawable();
        tick.setColor(Color.BLACK);
        tick.setSize(dp(2), dp(8));
        bar.setTickMark(tick);
        bar.setContentDescription(getString(R.string.settings_ui_size_option,
                getString(selected.label)));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                int i = Math.max(0, Math.min(progress, sizes.length - 1));
                seekBar.setContentDescription(getString(R.string.settings_ui_size_option,
                        getString(sizes[i].label)));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                int i = Math.max(0, Math.min(seekBar.getProgress(), sizes.length - 1));
                seekBar.setProgress(i);
                applyUiChrome(sizes[i], UiScale.bold(CanvasActivity.this));
            }
        });
        row.addView(bar, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView largeA = new TextView(this);
        largeA.setText(R.string.settings_ui_size_sample);
        largeA.setTextColor(Color.BLACK);
        largeA.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        largeA.setTypeface(Typeface.DEFAULT_BOLD);
        largeA.setPadding(dp(6), 0, 0, 0);
        row.addView(largeA, wrap());

        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(2);
        section.addView(row, rowLp);

        CheckBox bold = inkCheck(R.string.settings_ui_bold);
        bold.setChecked(UiScale.bold(this));
        bold.setOnCheckedChangeListener((b, on) -> applyUiChrome(UiScale.load(this), on));
        section.addView(bold, matchWrap());
        return section;
    }

    /** Shared e-ink CheckBox style for every toggle. */
    private CheckBox inkCheck(int labelRes) {
        CheckBox box = new CheckBox(this);
        box.setText(labelRes);
        box.setTextColor(Color.BLACK);
        box.setButtonTintList(ColorStateList.valueOf(Color.BLACK));
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        box.setIncludeFontPadding(false);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setMinHeight(dp(44));
        return box;
    }

    /** Persist size and/or bold, recreate so {@link UiScale#wrap} reapplies. */
    private void applyUiChrome(UiScale.Size size, boolean bold) {
        boolean changed = UiScale.save(this, size) | UiScale.saveBold(this, bold);
        if (!changed) {
            return;
        }
        rememberOpenScroll();
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putBoolean(PREF_REOPEN_SETTINGS, true)
                .apply();
        recreate();
    }

    /** Google Sign-In; on success clears session-expired and optionally resumes {@code after}. */
    private void beginGoogleSignIn(Button accountBtn, TextView statusLine, Runnable after) {
        statusLine.setVisibility(View.VISIBLE);
        statusLine.setText(R.string.settings_signing_in);
        if (accountBtn != null) {
            accountBtn.setEnabled(false);
        }
        GoogleAuth.signIn(this, new GoogleAuth.Callback() {
            @Override
            public void onSuccess(String email, String claimStatus) {
                String msg = switch (claimStatus) {
                    case "claimed", "nothing_to_claim" -> getString(R.string.settings_claim_claimed);
                    case "already_yours" -> getString(R.string.settings_claim_yours);
                    case "already_taken" -> getString(R.string.settings_claim_taken);
                    default -> getString(R.string.settings_signed_in_as, email);
                };
                if (after != null) {
                    statusLine.setText(msg);
                    ZettelData.repository(CanvasActivity.this).ensureUnsyncedQueued();
                    after.run();
                    return;
                }
                dismissOverlay();
                ZettelData.repository(CanvasActivity.this).ensureUnsyncedQueued();
                startCloudRestore(msg);
            }

            @Override
            public void onError(String message) {
                statusLine.setText(message);
                if (accountBtn != null) {
                    accountBtn.setEnabled(true);
                }
            }
        });
    }

    /**
     * After Google sign-in on an empty/unseeded device: pull cloud seed with a
     * sticky chip until done/failed. One DB {@code restoring} flag freezes the
     * shell (no pen / Create / Move / push). Retry / crash resume via cursor.
     */
    private void startCloudRestore(String signInMsg) {
        SyncStore store = ZettelData.repository(this);
        store.setRestoring(true);
        String prefix = signInMsg == null || signInMsg.isEmpty() ? "" : signInMsg + " · ";
        enterRestoreShell(prefix + getString(R.string.settings_restore_started));
        if (!cloudRestoreInFlight.compareAndSet(false, true)) {
            return;
        }
        UiExecutors.loader.execute(() -> {
            try {
                SyncConfig cfg = SyncConfig.load(CanvasActivity.this);
                SyncEngine.Result r = new SyncEngine(
                        store, new SyncClient(cfg, ZettelDatabase.SCHEMA_VERSION),
                        cfg, System::currentTimeMillis)
                        .run(line -> runOnUiThread(() -> {
                            if (!isDestroyed()) {
                                showRestoreProgress(prefix + line);
                            }
                        }));
                if (r.blockedAsNonWriter) {
                    SyncConfig.noteLease(CanvasActivity.this, false, r.writerBlockMessage,
                            r.sotLabel, r.sotSince);
                    if (r.restoredFromCloud) {
                        SyncConfig.markRestoreComplete(CanvasActivity.this,
                                r.restoreNotebooks, r.restorePages, System.currentTimeMillis());
                    }
                    LaunchLog.mark("cloud restore pull-ok blocked: " + r.writerBlockMessage);
                    runOnUiThread(() -> {
                        exitRestoreShell();
                        applySotChrome();
                        showRestoreFailure(
                                SyncUserCopy.restoreWriterBlock(this, r.writerBlockMessage),
                                SyncUserCopy.restoreNextStepForBlock(this),
                                () -> startCloudRestore(signInMsg));
                    });
                } else {
                    SyncConfig.noteLease(CanvasActivity.this, true, "", r.sotLabel, r.sotSince);
                    int notebooks = r.restoreNotebooks;
                    int pages = r.restorePages;
                    long at = System.currentTimeMillis();
                    SyncConfig.markRestoreComplete(CanvasActivity.this, notebooks, pages, at);
                    LaunchLog.mark("cloud restore ok notebooks=" + notebooks + " pages=" + pages);
                    runOnUiThread(() -> {
                        exitRestoreShell();
                        showRestoreComplete(notebooks, pages, at);
                    });
                }
            } catch (SyncClient.SessionExpired e) {
                SyncConfig.markSessionExpired(CanvasActivity.this);
                LaunchLog.mark("cloud restore failed: " + SyncUserCopy.prepareFailureDetail(e));
                runOnUiThread(() -> showRestoreFailure(
                        SyncUserCopy.restoreFailure(this, e),
                        SyncUserCopy.restoreNextStep(this, e),
                        () -> startCloudRestore(signInMsg)));
            } catch (Throwable e) {
                Log.w("zd-restore", "cloud restore failed", e);
                LaunchLog.mark("cloud restore failed: " + SyncUserCopy.prepareFailureDetail(e));
                runOnUiThread(() -> showRestoreFailure(
                        SyncUserCopy.restoreFailure(this, e),
                        SyncUserCopy.restoreNextStep(this, e),
                        () -> startCloudRestore(signInMsg)));
            } finally {
                cloudRestoreInFlight.set(false);
                SyncScheduler.schedule(CanvasActivity.this);
            }
        });
    }

    /** One DB flag: signed-in restore until first full seed. */
    private boolean restoreFrozen() {
        return repository.isRestoring();
    }

    /** Signed-in copy that lost the writer lease. Local library stays viewable. */
    private boolean nonWriterFrozen() {
        SyncConfig cfg = SyncConfig.load(this);
        return cfg.hasGoogleAccount()
                && !SyncConfig.liveWriter(this)
                && !SyncConfig.writerBlockMessage(this).isEmpty()
                && !restoreFrozen();
    }

    private boolean editsBlocked() {
        return loading() || restoreFrozen() || nonWriterFrozen();
    }

    private void applySotChrome() {
        SyncConfig cfg = SyncConfig.load(this);
        boolean signed = cfg.hasGoogleAccount() && !SyncConfig.sessionExpired(this);
        if (!signed || restoreFrozen() || !nonWriterFrozen()) {
            sotBanner.setVisibility(View.GONE);
            if (!restoreFrozen()) {
                inkView.release(PageInkView.Hold.RESTORING);
            }
            return;
        }
        String name = SyncConfig.sotLabel(this);
        if (name.isEmpty()) {
            name = getString(R.string.sot_unknown_device);
        }
        sotBanner.setText(getString(R.string.sot_read_only, name));
        sotBanner.setVisibility(View.VISIBLE);
        inkView.hold(PageInkView.Hold.RESTORING);
        createPageButton.setVisibility(View.GONE);
    }

    private void refreshWriterLease() {
        SyncConfig cfg = SyncConfig.load(this);
        if (!cfg.enabled() || cfg.accessToken().isEmpty()) {
            return;
        }
        UiExecutors.loader.execute(() -> {
            try {
                SyncClient client = new SyncClient(cfg, ZettelDatabase.SCHEMA_VERSION);
                org.json.JSONObject w = client.writerStatus();
                // Unreachable or empty writer id: keep the last known lease.
                // Freeze only when the server names a different device.
                if (!SyncConfig.noteWriterAnswer(CanvasActivity.this, cfg.deviceId(),
                        w.optString("device_id", ""),
                        w.optString("device_label", ""), w.optLong("claimed_at", 0L))) {
                    return;
                }
                runOnUiThread(() -> {
                    if (!isDestroyed()) {
                        applySotChrome();
                    }
                });
            } catch (Exception ignored) {
            }
        });
    }

    /**
     * Crash / cold start: if Google is signed in and never synced (or the
     * restoring flag stuck), re-enter the freeze shell and resume pull.
     */
    private void maybeEnterRestoreFreeze() {
        SyncConfig cfg = SyncConfig.load(this);
        if (!cfg.hasGoogleAccount() || SyncConfig.sessionExpired(this)) {
            return;
        }
        SyncStore store = ZettelData.repository(this);
        PrepareGate.heal(store, SyncConfig.lastRestoreAt(this), System.currentTimeMillis());
        if (!store.isRestoring() && !PrepareGate.restoreComplete(false, store.lastSyncedAt(),
                store.pullCursor(), SyncConfig.lastRestoreAt(this))) {
            store.setRestoring(true);
        }
    }

    private void resumeCloudRestoreIfNeeded() {
        if (!restoreFrozen() || cloudRestoreInFlight.get()) {
            return;
        }
        startCloudRestore("");
    }

    /** Loading shell: no page chrome / pen / Create until restore finishes. */
    private void enterRestoreShell(String progress) {
        inkView.hold(PageInkView.Hold.RESTORING);
        cancelMode();
        hideLassoMenu();
        ++loadGeneration;
        shownGeneration = loadGeneration;
        currentPages = java.util.Collections.emptyList();
        slots.clear();
        pageColumn.removeAllViews();
        if (createPageButton.getParent() instanceof ViewGroup) {
            ((ViewGroup) createPageButton.getParent()).removeView(createPageButton);
        }
        createPageButton.setVisibility(View.GONE);
        inkView.setPages(java.util.Collections.emptyList(), new int[0], 0, 0);
        showRestoreProgress(progress == null || progress.isEmpty()
                ? getString(R.string.settings_restore_frozen) : progress);
        rebuildNotebookTabs(java.util.Collections.emptyList());
        updateExcludeRects();
    }

    private void exitRestoreShell() {
        inkView.release(PageInkView.Hold.RESTORING);
        createPageButton.setVisibility(View.VISIBLE);
        hideSoftLimitChip();
        if (pageHeight > 0) {
            openScratchpad(null);
        }
    }

    /** Sticky restore progress on the shared bottom chip (no auto-dismiss). */
    private void showRestoreProgress(String text) {
        styleRestoreChip(false);
        deleteUndoBar.removeCallbacks(clearDeleteUndo);
        deleteUndoBar.removeCallbacks(clearSoftLimit);
        softLimitShowing = true;
        deleteUndoText.setText(text);
        deleteUndoText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        deleteUndoText.setMaxWidth(dp(320));
        deleteUndoButton.setVisibility(View.GONE);
        deleteUndoBar.setVisibility(View.VISIBLE);
        updateExcludeRects();
    }

    /** Persistent completion on the same chip — Dismiss clears it. */
    private void showRestoreComplete(int notebooks, int pages, long atMs) {
        if (isDestroyed()) {
            return;
        }
        String when = restoreTimeLabel(atMs);
        styleRestoreChip(false);
        deleteUndoBar.removeCallbacks(clearDeleteUndo);
        deleteUndoBar.removeCallbacks(clearSoftLimit);
        softLimitShowing = true;
        deleteUndoText.setText(getString(R.string.settings_restore_done, notebooks, pages, when));
        deleteUndoText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        deleteUndoText.setMaxWidth(dp(360));
        deleteUndoButton.setText(R.string.settings_restore_done_dismiss);
        deleteUndoButton.setVisibility(View.VISIBLE);
        styleButton(deleteUndoButton, true);
        onTap(deleteUndoButton, v -> hideSoftLimitChip());
        onTap(deleteUndoText, v -> hideSoftLimitChip());
        deleteUndoBar.setVisibility(View.VISIBLE);
        updateExcludeRects();
    }

    /** Red failure chip + Retry; panel keeps Launch log. */
    private void showRestoreFailure(String reason, String nextStep, Runnable retry) {
        if (isDestroyed()) {
            return;
        }
        String chip = reason + (nextStep == null || nextStep.isEmpty() ? "" : "\n" + nextStep);
        styleRestoreChip(true);
        deleteUndoBar.removeCallbacks(clearDeleteUndo);
        deleteUndoBar.removeCallbacks(clearSoftLimit);
        softLimitShowing = true;
        deleteUndoText.setText(chip);
        deleteUndoText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        deleteUndoText.setMaxWidth(dp(320));
        deleteUndoButton.setText(R.string.settings_restore_retry);
        deleteUndoButton.setVisibility(View.VISIBLE);
        styleButton(deleteUndoButton, true);
        onTap(deleteUndoButton, v -> {
            hideSoftLimitChip();
            dismissOverlay();
            if (retry != null) {
                retry.run();
            }
        });
        deleteUndoBar.setVisibility(View.VISIBLE);
        updateExcludeRects();
        LinearLayout box = panel();
        box.addView(panelText(reason, 15));
        if (nextStep != null && !nextStep.isEmpty()) {
            box.addView(panelText(nextStep, 13));
        }
        addPanelButton(box, getString(R.string.settings_restore_retry), () -> {
            dismissOverlay();
            hideSoftLimitChip();
            if (retry != null) {
                retry.run();
            }
        });
        addPanelButton(box, getString(R.string.settings_restore_view_log), () -> {
            dismissOverlay();
            showLaunchLog();
        });
        addCloseActionsRow(box, 0);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.BOTTOM;
        lp.leftMargin = dp(8);
        lp.rightMargin = dp(8);
        lp.bottomMargin = dp(72);
        showOverlay(box, lp, root);
    }

    private void styleRestoreChip(boolean fail) {
        if (fail) {
            deleteUndoBar.setBackground(inkBox(6, 2, 0xFFB00020));
            deleteUndoText.setTextColor(Color.WHITE);
        } else {
            deleteUndoBar.setBackground(inkBox(6, 1));
            deleteUndoText.setTextColor(Color.BLACK);
        }
    }

    private static String restoreTimeLabel(long atMs) {
        if (atMs <= 0) {
            return "—";
        }
        return new java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                .format(new java.util.Date(atMs));
    }

    /**
     * Settings Compact / Prepare progress — same status line (not navbar, not a
     * second snackbar formatter). Falls back to the bottom chip only if Settings closed.
     */
    private void settingsProgress(TextView statusLine, int generation, String message) {
        if (message == null || message.isEmpty()) {
            return;
        }
        runOnUiThread(() -> {
            if (isDestroyed()) {
                return;
            }
            if (generation == settingsGeneration) {
                statusLine.setVisibility(View.VISIBLE);
                statusLine.setText(message);
            } else {
                showFeedback(message, 120_000);
            }
        });
    }

    private void startPrepareTransfer(Button prepare, TextView statusLine) {
        statusLine.setVisibility(View.VISIBLE);
        statusLine.setText(R.string.settings_prepare_transfer_working);
        if (!prepareTransferInFlight.compareAndSet(false, true)) return;
        final int generation = settingsGeneration;
        prepare.setEnabled(false);
        UiExecutors.loader.execute(() -> {
            String err = null;
            boolean blocked = false;
            boolean expired = false;
            try {
                SyncConfig cfg = SyncConfig.load(CanvasActivity.this);
                SyncStore store = ZettelData.repository(CanvasActivity.this);
                PrepareGate.heal(store, SyncConfig.lastRestoreAt(CanvasActivity.this),
                        System.currentTimeMillis());
                store.ensureUnsyncedQueued();
                SyncEngine.Result r = new SyncEngine(
                        store, new SyncClient(cfg, ZettelDatabase.SCHEMA_VERSION),
                        cfg, System::currentTimeMillis).prepareTransfer(line ->
                        settingsProgress(statusLine, generation, line));
                if (r.blockedAsNonWriter) {
                    blocked = true;
                    SyncConfig.noteLease(CanvasActivity.this, false, r.writerBlockMessage,
                            r.sotLabel, r.sotSince);
                    err = getString(R.string.settings_not_live_writer);
                }
            } catch (SyncClient.SessionExpired e) {
                SyncConfig.markSessionExpired(CanvasActivity.this);
                expired = true;
                err = getString(R.string.settings_sign_in_expired);
            } catch (Throwable e) {
                // Catch Error too — races previously escaped Exception-only handlers.
                Log.w("zd-prepare", "prepare transfer failed", e);
                LaunchLog.mark("prepare failed: " + SyncUserCopy.prepareFailureDetail(e));
                err = SyncUserCopy.prepareFailure(CanvasActivity.this, e);
            }
            String message = err;
            boolean wasBlocked = blocked;
            boolean needReauth = expired;
            runOnUiThread(() -> {
                prepareTransferInFlight.set(false);
                if (needReauth) {
                    if (isDestroyed() || generation != settingsGeneration) {
                        showFeedback(getString(R.string.settings_sign_in_expired));
                        return;
                    }
                    statusLine.setText(R.string.settings_sign_in_expired);
                    prepare.setEnabled(false);
                    prepare.setAlpha(0.35f);
                    beginGoogleSignIn(null, statusLine,
                            () -> startPrepareTransfer(prepare, statusLine));
                    return;
                }
                long now = System.currentTimeMillis();
                if (message == null) {
                    PrepareOutcome.markSuccess(CanvasActivity.this, now,
                            ZettelData.repository(CanvasActivity.this).maxOutboxQueuedAt());
                } else {
                    PrepareOutcome.markFailure(CanvasActivity.this, now, message);
                }
                String shown = message == null
                        ? PrepareOutcome.line(CanvasActivity.this,
                        ZettelData.repository(CanvasActivity.this).maxOutboxQueuedAt(), true)
                        : message;
                if (shown == null) {
                    shown = getString(R.string.settings_prepare_transfer_done);
                }
                boolean errUi = message != null;
                if (isDestroyed() || generation != settingsGeneration) {
                    showFeedback(shown);
                    return;
                }
                statusLine.setTextColor(0xFF666666);
                statusLine.setText(shown);
                showFeedback(shown, errUi ? 8000 : 5000);
                prepare.setEnabled(errUi && !wasBlocked);
                prepare.setAlpha(!errUi || wasBlocked ? 0.35f : 1f);
                if (errUi && wasBlocked) { dismissOverlay(); showSettings(); }
            });
        });
    }

    private void startCompactBackup(Button button, TextView statusLine, TextView lastBackup) {
        if (!compactInFlight.compareAndSet(false, true)) {
            return;
        }
        commitDeleteUndo();
        final int generation = settingsGeneration;
        button.setEnabled(false);
        button.setAlpha(0.35f);
        statusLine.setVisibility(View.VISIBLE);
        statusLine.setText(R.string.settings_compact_working);
        String deviceId = SyncConfig.load(this).deviceId();
        Thread work = new Thread(() -> {
            String result;
            boolean ok = false;
            try {
                CloudBackup cloud = CloudBackup.load();
                if (cloud == null) {
                    result = getString(R.string.settings_compact_not_configured);
                } else {
                    String time = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
                            .withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.now());
                    InkCompaction.Report r = ZettelData.repository(this).compactAndBackUp(
                            cloud, deviceId + "/" + time,
                            msg -> settingsProgress(statusLine, generation, msg));
                    ok = r.backedUp > 0;
                    if (ok) {
                        SyncConfig.markCompactBackupAt(CanvasActivity.this, System.currentTimeMillis());
                    }
                    int pct = r.before == 0 ? 0 : (int) Math.round(100.0 * (r.before - r.after) / r.before);
                    StringBuilder text = new StringBuilder(getString(R.string.settings_compact_done,
                            InkCompaction.mb(r.before), InkCompaction.mb(r.after), pct, r.backedUp, r.total));
                    for (String problem : r.problems) {
                        text.append('\n').append(problem);
                    }
                    result = text.toString();
                }
            } catch (Throwable e) {
                Log.w("zd-compact", "compact & back-up failed", e);
                LaunchLog.mark("compact failed: " + e);
                result = getString(R.string.settings_compact_failed, "try again");
            }
            String message = result;
            boolean refreshed = ok;
            runOnUiThread(() -> {
                compactInFlight.set(false);
                if (isDestroyed() || generation != settingsGeneration) {
                    showFeedback(message);
                    return;
                }
                statusLine.setText(message);
                if (refreshed) {
                    lastBackup.setText(lastBackupLabel());
                }
                button.setEnabled(true);
                button.setAlpha(1f);
            });
        }, "zd-compact");
        work.setDaemon(true);
        work.start();
    }

    private String lastBackupLabel() {
        long at = SyncConfig.lastCompactBackupAt(this);
        return at <= 0 ? getString(R.string.settings_last_backup_never)
                : getString(R.string.settings_last_backup, DateUtils.getRelativeTimeSpanString(
                        at, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS));
    }

    private void focusEdit(EditText edit) {
        edit.requestFocus();
        edit.post(() -> {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    private void showLaunchLog() {
        LinearLayout box = panel();
        box.addView(panelText(getString(R.string.launch_log_title), 15));
        TextView text = new TextView(this);
        text.setText(LaunchLog.forViewer(2));
        text.setTextColor(Color.BLACK);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        text.setTextIsSelectable(true);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(text);
        box.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.round(root.getHeight() * 0.7f)));
        addCloseActionsRow(box, 0);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP;
        lp.leftMargin = dp(8);
        lp.rightMargin = dp(8);
        lp.topMargin = topBar.getBottom();
        showOverlay(box, lp, root);
    }

    /** The one frame of a menu or form; its rows and buttons are borderless. */
    private LinearLayout panel() {
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(6), dp(4), dp(6), dp(4));
        list.setBackground(inkBox(6, 1));
        list.setClickable(true);
        return list;
    }

    /** E-ink box: fill + black stroke (panels white; Compact soft dark grey). */
    private GradientDrawable inkBox(int radiusDp, int strokeDp) {
        return inkBox(radiusDp, strokeDp, Color.WHITE);
    }

    private GradientDrawable inkBox(int radiusDp, int strokeDp, int fill) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(radiusDp));
        bg.setColor(fill);
        bg.setStroke(dp(strokeDp), Color.BLACK);
        return bg;
    }

    private TextView panelText(String text, int sp) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(Color.BLACK);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setPadding(dp(2), dp(4), dp(2), dp(4));
        view.setMaxWidth(dp(320));
        return view;
    }

    private void addPanelButton(LinearLayout list, String label, Runnable action) {
        addPanelButton(list, label, 0, action);
    }

    /**
     * Hierarchy row: two type levels only — root 17sp bold, any nested depth 14sp
     * regular — plus 20dp/level indent. Flat menus use {@link #addPanelButton(LinearLayout, String, Runnable)}.
     */
    private Button addPanelButton(LinearLayout list, String label, int depth, Runnable action) {
        boolean root = depth <= 0;
        Button item = tinyButton(label, root ? 17 : 14);
        item.setTypeface(Typeface.DEFAULT, root ? Typeface.BOLD : Typeface.NORMAL);
        item.setPadding(dp(12 + 20 * depth), 0, dp(12), 0);
        item.setMinimumHeight(dp(48));
        item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        item.setSingleLine(true);
        item.setEllipsize(TextUtils.TruncateAt.END);
        onTap(item, v -> {
            dismissOverlay();
            if (action != null) {
                action.run();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        list.addView(item, lp);
        return item;
    }

    private FrameLayout.LayoutParams centeredLp() {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.topMargin = dp(24);
        return lp;
    }

    /** Places {@code content} (in {@link #root}) hanging from the top bar, left-aligned with {@code anchor}. */
    private FrameLayout.LayoutParams anchoredLp(View anchor, View content) {
        content.measure(
                View.MeasureSpec.makeMeasureSpec(root.getWidth() - dp(16), View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.AT_MOST));
        int[] rootAt = new int[2];
        int[] anchorAt = new int[2];
        root.getLocationInWindow(rootAt);
        anchor.getLocationInWindow(anchorAt);
        int left = anchorAt[0] - rootAt[0];
        left = Math.max(dp(8), Math.min(left, root.getWidth() - content.getMeasuredWidth() - dp(8)));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.leftMargin = left;
        lp.topMargin = anchorAt[1] - rootAt[1] + anchor.getHeight() - dp(4);
        return lp;
    }

    /**
     * {@code host} is {@link #drawingArea} for page menus, {@link #root} for
     * top-bar menus. A root-level scrim never covers the tool row: tapping
     * Pen/Eraser/Lasso must reach {@link ToolController#setTool}, not only
     * dismiss (v53 color-menu desync class of bug).
     */
    private void showOverlay(View content, FrameLayout.LayoutParams lp, FrameLayout host) {
        dismissOverlay();
        FrameLayout.LayoutParams contentLp = new FrameLayout.LayoutParams(lp);
        FrameLayout.LayoutParams scrimLp = matchMatch();
        if (host == root && drawingArea != null && drawingArea.getHeight() > 0) {
            int[] rootLoc = new int[2];
            int[] areaLoc = new int[2];
            root.getLocationOnScreen(rootLoc);
            drawingArea.getLocationOnScreen(areaLoc);
            int inset = Math.max(0, areaLoc[1] - rootLoc[1]);
            scrimLp.topMargin = inset;
            // Content was measured in full-root coordinates; shift into the inset scrim.
            contentLp.topMargin = Math.max(0, contentLp.topMargin - inset);
        }
        FrameLayout scrim = new FrameLayout(this);
        scrim.setClickable(true);
        onTap(scrim, v -> dismissOverlay());
        scrim.addView(content, contentLp);
        inkView.hold(PageInkView.Hold.OVERLAY);
        // Attach before publishing overlay so dismissOverlay never sees a null parent.
        host.addView(scrim, scrimLp);
        overlay = scrim;
        updateExcludeRects();
    }

    private void dismissOverlay() {
        FrameLayout scrim = overlay;
        if (scrim == null) {
            return;
        }
        overlay = null;
        archiveView = false;
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) {
            imm.hideSoftInputFromWindow(scrim.getWindowToken(), 0);
        }
        ViewParent parent = scrim.getParent();
        if (parent instanceof ViewGroup) {
            ((ViewGroup) parent).removeView(scrim);
        }
        updateExcludeRects();
        if (inkView != null) {
            inkView.release(PageInkView.Hold.OVERLAY);
        }
    }

    private void wipe(PageSlot slot) {
        if (editsBlocked()) {
            return;
        }
        commitDeleteUndo();
        repository.wipePage(slot.page.id);
        inkView.invalidatePage(slot.page.id);
        if (pagesIn(collectionId).size() != slots.size()) {
            reloadPages(effectiveScrollY());
        } else {
            inkView.redrawAll();
        }
    }

    /** Side effects after {@link ToolController} has synced chrome + ink tool. The lasso has no status text. */
    private void afterToolChanged(PageInkView.Tool tool) {
        if (tool == PageInkView.Tool.LASSO) {
            if (inkView.hasSelection()) {
                showLassoMenu();
            }
        } else if (!inkView.hasSelection()) {
            hideLassoMenu();
        }
    }

    private void styleTabs() {
        boolean scratch = SCRATCHPAD.equals(collectionId);
        // Mutual-exclusive underline from active-sheet SoT — never both.
        styleTool(scratchpadTab, scratch);
        String chipId = chipNotebookId();
        String title = chipId == null ? "" : titleOf(chipId);
        if (title.isEmpty()) {
            title = getString(R.string.notebook_fallback);
        }
        // Always a real notebook name (no ▾); never the label "Notebooks".
        activeNotebookButton.setText(title);
        boolean inNotebook = !scratch && notebookKey(collectionId) != null;
        styleTab(activeNotebookButton, inNotebook);
        inkLabel(activeNotebookButton, inNotebook);
        activeNotebookButton.setSelected(inNotebook);
    }

    /** E-ink selection without fills: a 2 dp black underline (and bold label). */
    private void styleTab(View tab, boolean selected) {
        // Always assign a drawable (never null) so e-ink clears the previous mark.
        tab.setBackground(new Underline(dp(2), dp(12), selected));
        tab.setSelected(selected);
    }

    private static void inkLabel(TextView label, boolean selected) {
        label.setTextColor(Color.BLACK);
        label.setTypeface(Typeface.DEFAULT, selected ? Typeface.BOLD : Typeface.NORMAL);
    }

    private void updateExcludeRects() {
        ArrayList<Rect> rects = new ArrayList<>();
        if (overlay != null) {
            rects.add(new Rect(0, 0, inkView.getWidth(), inkView.getHeight()));
            inkView.setExtraExcludeRects(rects);
            return;
        }
        int[] origin = new int[2];
        int[] loc = new int[2];
        inkView.getLocationOnScreen(origin);
        // The reader owns the stylus wherever it can draw. Every control is a hole,
        // in the surface view's coordinates, including the bars above the page.
        addExclude(rects, topBar, dp(6), origin, loc);
        addExclude(rects, modeBar, MOVE_EXCLUDE_PAD_PX, origin, loc);
        addExclude(rects, deleteUndoBar, MOVE_EXCLUDE_PAD_PX, origin, loc);
        addExclude(rects, lassoMenu, MOVE_EXCLUDE_PAD_PX, origin, loc);
        // + Create block: same hole as Link/Move so stylus taps click, not raw dots.
        addExclude(rects, createPageButton, MOVE_EXCLUDE_PAD_PX, origin, loc);
        int top = scroller.getScrollY();
        int bottom = top + scroller.getHeight();
        int first = indexAt(top);
        int last = indexAt(Math.max(top, bottom - 1));
        for (int i = first; i >= 0 && i <= last && i < slots.size(); i++) {
            PageSlot slot = slots.get(i);
            // Link / Reorder / Share / Record / Animate / Move are only the word.
            addExclude(rects, slot.linkButton, MOVE_EXCLUDE_PAD_PX, origin, loc);
            addExclude(rects, slot.reorderButton, MOVE_EXCLUDE_PAD_PX, origin, loc);
            addExclude(rects, slot.shareButton, MOVE_EXCLUDE_PAD_PX, origin, loc);
            addExclude(rects, slot.recordButton, MOVE_EXCLUDE_PAD_PX, origin, loc);
            addExclude(rects, slot.animateButton, MOVE_EXCLUDE_PAD_PX, origin, loc);
            addExclude(rects, slot.moveButton, MOVE_EXCLUDE_PAD_PX, origin, loc);
            // moreButton already has a finger-sized min box; small pad only.
            addExclude(rects, slot.moreButton, MOVE_EXCLUDE_PAD_PX, origin, loc);
            addExclude(rects, slot.number, dp(6), origin, loc);
            for (View line : slot.linkLines) {
                addExclude(rects, line, MOVE_EXCLUDE_PAD_PX, origin, loc);
            }
        }
        inkView.setExtraExcludeRects(rects);
    }

    /** A couple of pixels: ink reaches the word Move, and the hole is that box. */
    private static final int MOVE_EXCLUDE_PAD_PX = 2;

    private void addExclude(List<Rect> rects, View chrome, int padPx, int[] origin, int[] loc) {
        if (chrome == null || chrome.getWidth() <= 0 || chrome.getVisibility() != View.VISIBLE) {
            return;
        }
        // Off-screen chrome (scrolled-away + block) must not leave a hole over page ink.
        if (!chrome.getGlobalVisibleRect(new Rect())) {
            return;
        }
        chrome.getLocationOnScreen(loc);
        rects.add(chromeExcludeRect(origin[0], origin[1], loc[0], loc[1],
                chrome.getWidth(), chrome.getHeight(), padPx));
    }

    /** TouchHelper hole for chrome, in ink-surface coordinates. Package-visible for tests. */
    static Rect chromeExcludeRect(int originX, int originY, int locX, int locY,
            int width, int height, int padPx) {
        return new Rect(
                locX - originX - padPx,
                locY - originY - padPx,
                locX - originX + width + padPx,
                locY - originY + height + padPx);
    }

    private PageSlot slotFor(String pageId) {
        for (PageSlot slot : slots) {
            if (slot.page.id.equals(pageId)) {
                return slot;
            }
        }
        return null;
    }

    /** The dashed line is a mark. On a one-sheet notebook it adds no gap. */
    private int layoutGap(List<Board> pages) {
        if (pages != null && !pages.isEmpty() && pages.get(0).paper != null) {
            return 0;
        }
        return pageGap;
    }

    /**
     * Transparent stand-in for one page above the ink surface: carries the
     * page's "k/n" number (top-left, Ready slice count), Link / Reorder /
     * Share / Record with stacked references (bottom-left), Move and ⋮
     * (bottom-right), and the dashed separator below it. Slots are rebuilt
     * whenever the list changes, so n is always current.
     */
    private final class PageSlot extends FrameLayout {
        final Board page;
        /** 1-based page index; snackbars use this alone, chrome shows {@code index/total}. */
        int index;
        final TextView number;
        final LinearLayout actions;
        final Button linkButton;
        final Button reorderButton;
        final Button shareButton;
        final Button recordButton;
        final Button animateButton;
        final Button moveButton;
        final Button moreButton;
        final ArrayList<View> linkLines = new ArrayList<>();

        PageSlot(Context context, Board page, int index, int total) {
            super(context);
            this.page = page;
            number = new TextView(context);
            // One step up from 11sp, and gray rather than ink-black, so it reads on e-ink.
            number.setTextColor(Color.rgb(0x55, 0x55, 0x55));
            number.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            setIndex(index, total);
            FrameLayout.LayoutParams labelLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT);
            labelLp.gravity = Gravity.TOP | Gravity.START;
            labelLp.leftMargin = dp(10);
            labelLp.topMargin = dp(6);
            addView(number, labelLp);

            boolean recording = PageRecordSession.isRecording();
            linkButton = tinyButton(getString(R.string.link), 14);
            reorderButton = tinyButton(getString(R.string.reorder), 14);
            shareButton = tinyButton(getString(R.string.share_page), 14);
            recordButton = tinyButton(getString(recording
                    ? R.string.page_record_stop : R.string.page_record_start), 14);
            animateButton = tinyButton(getString(R.string.page_record_animate), 14);
            moveButton = tinyButton(getString(R.string.move), 14);
            // Hit ≈ visible label (no 48dp min / pad slop) so lasso can reach near the word.
            chromeWord(linkButton);
            chromeWord(reorderButton);
            chromeWord(shareButton);
            chromeWord(recordButton);
            chromeWord(animateButton);
            chromeWord(moveButton);
            inkLabel(recordButton, recording);
            // 20sp glyph + finger min box (pad still 0). See chromeMore().
            moreButton = tinyButton(getString(R.string.notebook_options), 20);
            chromeMore(moreButton);
            moreButton.setContentDescription(getString(R.string.page_options));
            onTap(linkButton, v -> startMode(this, false));
            onTap(reorderButton, v -> startMode(this, true));
            onTap(shareButton, v -> sharePage(this));
            onTap(recordButton, v -> togglePageRecord(this));
            onTap(animateButton, v -> exportPageVideo(this, true));
            onTap(moveButton, v -> showMoveMenu(this));
            onTap(moreButton, v -> showPageMenu(this));

            int mark = page.paper != null ? dp(2) : pageGap;
            // Comfortable inset from dashed edge / page rim (hit pad stays 0).
            int chromeBottom = (page.paper != null ? 0 : pageGap) + dp(16);
            // ⋮ is a Noto Symbols fallback glyph (Roboto has no U+22EE): its dots
            // run baseline→cap height, so their midline sits higher above the
            // shared bottom line than a 14sp word's. Lift the words by the
            // measured difference; ⋮ itself stays put.
            Rect dots = inkBounds(moreButton);
            int lift = inkMidlineAboveBottom(moreButton, dots)
                    - inkMidlineAboveBottom(moveButton, inkBounds(moveButton));

            // Left: references above Link · Reorder · Share · Record · Animate.
            LinearLayout left = new LinearLayout(context);
            left.setOrientation(LinearLayout.VERTICAL);
            LinearLayout lines = new LinearLayout(context);
            lines.setOrientation(LinearLayout.VERTICAL);
            fillLinkLines(lines);
            left.addView(lines, wrap());
            LinearLayout leftRow = new LinearLayout(context);
            leftRow.setOrientation(LinearLayout.HORIZONTAL);
            leftRow.addView(linkButton, wrap());
            // Pre-v173 optical gaps used pad+margin; pad is 0 now — put the
            // same space in margin so interstitial hits stay drawable (lasso).
            LinearLayout.LayoutParams reorderLp = wrap();
            reorderLp.leftMargin = dp(14); // was 4+6+4
            leftRow.addView(reorderButton, reorderLp);
            LinearLayout.LayoutParams shareLp = wrap();
            shareLp.leftMargin = dp(14);
            leftRow.addView(shareButton, shareLp);
            LinearLayout.LayoutParams recordLp = wrap();
            recordLp.leftMargin = dp(14);
            leftRow.addView(recordButton, recordLp);
            LinearLayout.LayoutParams animLp = wrap();
            animLp.leftMargin = dp(14);
            leftRow.addView(animateButton, animLp);
            left.addView(leftRow, wrap());
            FrameLayout.LayoutParams leftLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT);
            leftLp.gravity = Gravity.BOTTOM | Gravity.START;
            leftLp.leftMargin = dp(22); // farther from left edge (was 14)
            leftLp.bottomMargin = chromeBottom + lift;
            addView(left, leftLp);

            // Right: Move + ⋮. Host is 40dp for finger hit with the glyph on its
            // bottom; Move is lifted like Link/Reorder so word and dot midlines meet.
            actions = new LinearLayout(context);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setGravity(Gravity.BOTTOM);
            actions.setBaselineAligned(false);
            LinearLayout.LayoutParams moveLp = wrap();
            moveLp.bottomMargin = lift;
            actions.addView(moveButton, moveLp);
            FrameLayout moreHost = new FrameLayout(context);
            moreHost.addView(moreButton, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
            LinearLayout.LayoutParams moreLp = new LinearLayout.LayoutParams(dp(40), dp(40));
            moreLp.leftMargin = dp(20); // was Move pad 4 + 6 + ⋮ pad 10
            actions.addView(moreHost, moreLp);
            FrameLayout.LayoutParams actionsLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT);
            actionsLp.gravity = Gravity.BOTTOM | Gravity.END;
            // The dots' ink sits 22dp from the rim, mirroring Link's left inset;
            // the glyph stays centred in the host so the finger box straddles it.
            actionsLp.rightMargin = dp(22) - (dp(40) - dots.width()) / 2;
            actionsLp.bottomMargin = chromeBottom;
            addView(actions, actionsLp);

            FrameLayout.LayoutParams dashLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, mark);
            dashLp.gravity = Gravity.BOTTOM;
            addView(new DashedRule(context), dashLp);
        }

        void setIndex(int index, int total) {
            this.index = index;
            number.setText(index + "/" + total);
            number.setContentDescription(getString(R.string.page_number, index, total));
        }

        /** Outgoing lines first, then backlinks. A missing page is not shown. */
        private void fillLinkLines(LinearLayout lines) {
            ArrayList<BoardRepository.PageLink> outgoing = new ArrayList<>();
            ArrayList<BoardRepository.PageLink> incoming = new ArrayList<>();
            for (BoardRepository.PageLink link : repository.linksTouching(page.id)) {
                if (page.id.equals(link.sourceId())) {
                    outgoing.add(link);
                } else if (page.id.equals(link.targetId())) {
                    incoming.add(link);
                }
            }
            for (BoardRepository.PageLink link : outgoing) {
                addLinkLine(lines, link.targetId(), true);
            }
            for (BoardRepository.PageLink link : incoming) {
                addLinkLine(lines, link.sourceId(), false);
            }
        }

        private void addLinkLine(LinearLayout lines, String otherId, boolean outgoing) {
            String ref = pageRef(otherId);
            if (ref == null) {
                return;
            }
            TextView line = new TextView(getContext());
            String label = getString(outgoing ? R.string.link_outgoing : R.string.link_incoming, ref);
            // ← and → at ⋮'s size so both directions match its weight; the page name stays 14sp.
            SpannableString text = new SpannableString(label);
            text.setSpan(new AbsoluteSizeSpan(18, true), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new StyleSpan(Typeface.BOLD), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            line.setText(text);
            line.setTextColor(Color.BLACK);
            line.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
            line.setPadding(dp(2), dp(4), dp(2), dp(4));
            line.setIncludeFontPadding(false);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.setMinHeight(dp(32));
            onTap(line, v -> openLinkedPage(otherId));
            lines.addView(line, wrap());
            linkLines.add(line);
        }
    }

    /**
     * Page chrome Link / Reorder / Share / Record / Move: padding 0 and no min
     * size so the hit target is the visible label. Visual gaps live on layout
     * margins (outside the hit rect). Ink exclude holes follow view bounds.
     */
    private void chromeWord(Button button) {
        button.setMinimumWidth(0);
        button.setMinimumHeight(0);
        button.setPadding(0, 0, 0, 0);
        button.setIncludeFontPadding(false);
        button.setGravity(Gravity.CENTER);
    }

    /**
     * Page ⋮: pad 0, filling its 40dp finger host (the host, not a min size,
     * is the hit box). Glyph gravity is BOTTOM so the dots sit on the host
     * bottom; the host extends upward for the tap. Fallback line spacing is
     * off so the line box ends a Roboto descent below the baseline on every
     * Android version (13+ would otherwise grow it to the Noto Symbols
     * descent), which {@link #inkMidlineAboveBottom} relies on.
     */
    private void chromeMore(Button button) {
        chromeWord(button);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            button.setFallbackLineSpacing(false);
        }
        button.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
    }

    /** Ink bounds of a label's text, relative to its baseline (y grows downward). */
    private static Rect inkBounds(TextView label) {
        Rect ink = new Rect();
        String text = label.getText().toString();
        label.getPaint().getTextBounds(text, 0, text.length(), ink);
        return ink;
    }

    /**
     * How far the label's ink midline sits above the view's bottom edge. With
     * includeFontPadding off the line box ends {@code descent} below the
     * baseline, and the ink midline is half the text bounds above it.
     */
    private static int inkMidlineAboveBottom(TextView label, Rect ink) {
        return label.getPaint().getFontMetricsInt().descent - (ink.top + ink.bottom) / 2;
    }

    private static final class DashedRule extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        DashedRule(Context context) {
            super(context);
            float density = context.getResources().getDisplayMetrics().density;
            paint.setColor(Color.BLACK);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, 1.5f * density));
            paint.setPathEffect(new DashPathEffect(new float[]{8f * density, 6f * density}, 0f));
            setLayerType(LAYER_TYPE_SOFTWARE, null);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float y = getHeight() / 2f;
            canvas.drawLine(0f, y, getWidth(), y, paint);
        }
    }

    private LinearLayout row(int gravity) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(gravity);
        row.setPadding(dp(8), dp(6), dp(8), dp(6));
        return row;
    }

    private View rule() {
        View rule = new View(this);
        rule.setBackgroundColor(Color.BLACK);
        return rule;
    }

    private LinearLayout.LayoutParams ruleLp() {
        return new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private static FrameLayout.LayoutParams matchMatch() {
        return new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT);
    }

    /**
     * Soft click on press ({@link MotionEvent#ACTION_DOWN}), action on click.
     * Sound is down-only so it never double-fires with the click/long-click.
     */
    private void onTap(View view, View.OnClickListener listener) {
        attachDownClick(view);
        view.setOnClickListener(listener);
    }

    /** Soft click on press; disable framework click sound so it never double-fires. */
    private static void attachDownClick(View view) {
        view.setSoundEffectsEnabled(false);
        view.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_DOWN) {
                UiClick.play(v.getContext());
            }
            return false;
        });
    }

    private Button tinyButton(String label, int textSp) {
        Button button = new Button(this, null, android.R.attr.borderlessButtonStyle);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, textSp);
        button.setMinHeight(0);
        button.setMinWidth(0);
        button.setMinimumHeight(dp(48));
        button.setMinimumWidth(dp(48));
        button.setPadding(dp(12), 0, dp(12), 0);
        button.setStateListAnimator(null);
        styleButton(button, false);
        return button;
    }

    /** Borderless text button; the primary action of a form is bold. */
    private void styleButton(Button button, boolean primary) {
        button.setBackground(null);
        button.setTextColor(Color.BLACK);
        button.setTypeface(Typeface.DEFAULT, primary ? Typeface.BOLD : Typeface.NORMAL);
    }

    /**
     * A black bar along the bottom edge when selected. When not selected, paints
     * the same slot white so e-ink clears the previous mark (drawing nothing
     * left a stuck Pen underline while Lasso was active).
     */
    private static final class Underline extends Drawable {
        private final Paint paint = new Paint();
        private final int thickness;
        private final int inset;
        private final boolean selected;

        Underline(int thickness, int inset, boolean selected) {
            this.thickness = thickness;
            this.inset = inset;
            this.selected = selected;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            paint.setColor(selected ? Color.BLACK : Color.WHITE);
            canvas.drawRect(b.left + inset, b.bottom - thickness, b.right - inset, b.bottom, paint);
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter filter) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}

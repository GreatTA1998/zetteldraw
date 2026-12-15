package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.graphics.Rect;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.onyx.android.sdk.data.note.TouchPoint;
import com.zetteldraw.penpoc.data.TestInk;
import com.zetteldraw.penpoc.data.BoardRepository;
import com.zetteldraw.penpoc.data.ZettelData;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.ArrayList;
import java.util.List;

/** Drives the notebook UI without a Boox: create, rename, delete via the in-window forms. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w1264dp-h1000dp",
        shadows = IdleSurfaceViewShadow.class)
public class CanvasActivitySmokeTest {
    @Before
    public void freshRepository() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
        BoardRepository repo = ZettelData.repository(
                androidx.test.core.app.ApplicationProvider.getApplicationContext());
        repo.ensureSheet(null, 800);
        if (repo.scratchpadPages().isEmpty()) {
            repo.createPage(null);
        }
    }

    @Test
    public void createRenameDeleteNotebookThroughTheUi() {
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        CanvasActivity activity = controller.get();
        View root = activity.getWindow().getDecorView();
        BoardRepository repo = ZettelData.repository(activity);
        idle();

        assertNull("never show the label Notebooks as chip text", find(root, "Notebooks"));
        View chip = byDescription(root, "Switch notebook").get(0);
        // Chip may show a seed name (MRU) — that is not a strip tab.
        assertNull("other seeds stay off the bar", find(root, "Notebook 2"));
        String chipText = ((android.widget.TextView) chip).getText().toString();
        assertFalse("no ▾ on notebook chip", chipText.contains("▾"));
        assertFalse("chip shows a real notebook name on Scratchpad", chipText.isEmpty());
        assertFalse("Scratchpad active → chip not selected/underlined", chip.isSelected());
        assertTrue("Scratchpad active → Scratchpad underlined",
                byDescription(root, "Scratchpad").get(0).isSelected());
        assertTrue("no options glyph in the top bar", tabMenus(root).isEmpty());
        assertTrue("no Trash icon on the bar", byDescription(root, "Trash").isEmpty());
        // Scratchpad re-tap while active toggles the same hierarchy menu as the chip.
        View scratch = byDescription(root, "Scratchpad").get(0);
        assertTrue(scratch.performClick());
        idle();
        assertNotNull("Scratchpad re-tap opens hierarchy menu", find(root, "+ New notebook"));
        assertTrue(scratch.isSelected());
        assertFalse("chip stays unselected while Scratchpad menu is open", chip.isSelected());
        assertTrue(scratch.performClick());
        idle();
        assertNull("second Scratchpad tap closes hierarchy menu", find(root, "+ New notebook"));
        // Scratchpad: first chip tap selects the named notebook — no menu.
        String mru = chipText;
        assertTrue(chip.performClick());
        idle();
        assertTrue("chip tap from Scratchpad selects named notebook", chip.isSelected());
        assertEquals(mru, ((android.widget.TextView) chip).getText().toString());
        assertNull("no hierarchy menu on select tap", find(root, "+ New notebook"));
        assertFalse(byDescription(root, "Scratchpad").get(0).isSelected());
        clickDesc(root, "Scratchpad");
        idle();
        NavClicks.openNotebook(root, "Notebook 1");
        View comedyChip = byDescription(root, "Switch notebook").get(0);
        assertTrue("open notebook chip is marked", comedyChip.isSelected());
        assertEquals("Notebook 1", ((android.widget.TextView) comedyChip).getText().toString());
        assertTrue("open chip is underlined, not filled", comedyChip.getBackground() != null
                && !(comedyChip.getBackground() instanceof android.graphics.drawable.GradientDrawable));
        assertNull("other notebooks stay off the bar", find(root, "Notebook 2"));
        assertFalse("notebook active → Scratchpad not underlined",
                byDescription(root, "Scratchpad").get(0).isSelected());
        assertTrue("still no tab options glyph once a notebook is open", tabMenus(root).isEmpty());
        assertNull("bar + is gone — create lives in the switcher menu", barPlus(root, comedyChip));

        assertTrue(comedyChip.performClick());
        idle();
        click(root, "+ New notebook");
        EditText name = findEdit(root);
        assertNotNull("name form shown in-window", name);
        name.setText("sketches");
        click(root, "Create");
        assertNull("form closed", findEdit(root));
        // 3 seeds + sketches
        assertEquals(4, repo.notebooks().size());
        assertEquals("sketches", ((android.widget.TextView) byDescription(root, "Switch notebook").get(0)).getText().toString());
        assertTrue(byDescription(root, "Switch notebook").get(0).isSelected());

        assertTrue(byDescription(root, "Switch notebook").get(0).performLongClick());
        idle();
        click(root, "Rename");
        name = findEdit(root);
        assertEquals("sketches", name.getText().toString());
        name.setText("drawings");
        click(root, "Save");
        assertEquals("drawings", repo.notebooks().get(3).title());
        assertEquals("drawings", ((android.widget.TextView) byDescription(root, "Switch notebook").get(0)).getText().toString());

        assertTrue(byDescription(root, "Switch notebook").get(0).performLongClick());
        idle();
        click(root, "Delete");
        assertNotNull("confirmation shown", find(root, "Delete “drawings”?"));
        click(root, "Cancel");
        assertEquals(4, repo.notebooks().size());

        assertTrue(byDescription(root, "Switch notebook").get(0).performLongClick());
        idle();
        click(root, "Delete");
        clickLast(root, "Delete");
        assertEquals(3, repo.notebooks().size());
        assertNull(find(root, "drawings"));

        controller.pause().stop().destroy();
    }

    @Test
    public void longPressActiveNotebookOpensItsMenu() {
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();

        NavClicks.longPressOpenNotebook(root, "Notebook 2");
        View chip = byDescription(root, "Switch notebook").get(0);
        assertTrue("long-press keeps the notebook selected", chip.isSelected());
        TextView rename = find(root, "Rename");
        assertNotNull("menu shown in-window", rename);
        int[] tab = new int[2];
        int[] item = new int[2];
        chip.getLocationInWindow(tab);
        ((View) rename.getParent()).getLocationInWindow(item);
        assertTrue("menu hangs below the chip", item[1] > tab[1]);

        click(root, "Rename");
        EditText name = findEdit(root);
        assertEquals("Notebook 2", name.getText().toString());
        name.setText("diary");
        click(root, "Save");
        assertEquals("diary", ((android.widget.TextView) byDescription(root, "Switch notebook").get(0)).getText().toString());
        assertNull(find(root, "Notebook 2"));

        clickDesc(root, "Scratchpad");
        assertTrue(byDescription(root, "Scratchpad").get(0).isSelected());
        assertEquals("MRU notebook name on Scratchpad",
                "diary",
                ((android.widget.TextView) byDescription(root, "Switch notebook").get(0)).getText().toString());
        assertFalse(byDescription(root, "Switch notebook").get(0).isSelected());
        controller.pause().stop().destroy();
    }

    @Test
    public void pageMenuWipesAndDeletesWithoutConfirmAndEmptySheetShowsCreate() {
        Application app = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        assertTrue(repo.ensureSheet(null, 800));
        if (repo.scratchpadPages().isEmpty()) {
            repo.createPage(null);
        }
        Board first = repo.scratchpadPages().get(0);
        TestInk.appendCovering(first.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(20f, first.paperOrigin() + 20f), first.id);
        repo.saveInk(first);
        Board second = repo.createPage(null);
        TestInk.appendCovering(second.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(40f, second.paperOrigin() + 40f), second.id);
        repo.saveInk(second);

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        loadScratchpad(root);
        List<View> menus = byDescription(root, "Page options");
        assertEquals("every Ready page shows enabled ⋮", 2, menus.size());
        assertTrue(menus.get(0).isEnabled());
        assertTrue(menus.get(1).isEnabled());
        assertEquals(java.util.Arrays.asList("1/2", "2/2"), pageLabels(root));
        assertNull("Wipe lives in the menu now", find(root, "Wipe"));

        menus.get(0).performClick();
        idle();
        click(root, "Wipe");
        assertNull("no wipe confirm dialog", find(root, "Wipe this page?"));
        assertNotNull(find(root, "Page wiped"));
        assertNotNull(find(root, "Undo"));
        assertTrue(first.isBlank());
        click(root, "Undo");
        idle();
        assertFalse("Undo restores the wiped ink", first.isBlank());
        assertNull(find(root, "Page wiped"));
        byDescription(root, "Page options").get(0).performClick();
        idle();
        click(root, "Wipe");
        assertTrue(first.isBlank());
        assertNotNull(find(root, "Page wiped"));

        // Timeout commits the wipe, same as delete. Advance past the 5s chip.
        ShadowLooper.idleMainLooper(5, java.util.concurrent.TimeUnit.SECONDS);
        idle();
        assertNull(find(root, "Page wiped"));
        assertTrue(first.isBlank());

        byDescription(root, "Page options").get(0).performClick();
        idle();
        // Blank Ready pages keep full ⋮ (Wipe is a no-op on empty ink).
        assertNotNull("Wipe stays on blank Ready pages", find(root, "Wipe"));
        // Real delete immediately (no confirm) + Undo snackbar; page is gone.
        click(root, "Delete page");
        assertNull("no delete confirm dialog", find(root, "Delete this page?"));
        assertNotNull(find(root, "Page deleted"));
        assertNotNull(find(root, "Undo"));
        List<Board> pages = repo.scratchpadPages();
        assertEquals(1, pages.size());
        assertEquals(second.id, pages.get(0).id);
        assertNull(repo.placeOf(first.id));
        menus = byDescription(root, "Page options");
        assertEquals(1, menus.size());
        assertTrue("stored blank keeps enabled ⋮", menus.get(0).isEnabled());

        byDescription(root, "Page options").get(0).performClick();
        idle();
        click(root, "Delete page");
        pages = repo.scratchpadPages();
        assertTrue("empty Ready sheet is valid", pages.isEmpty());
        assertTrue(pageLabels(root).isEmpty());
        assertEquals("Create new page remains", 1, byDescription(root, "Create new page").size());
        controller.pause().stop().destroy();
    }

    /** v266 non-writer freeze: Wipe must not clear ink on a copy that is not the live writer. */
    @Test
    public void nonWriterFreezeBlocksWipe() {
        Application app = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        assertTrue(repo.ensureSheet(null, 800));
        if (repo.scratchpadPages().isEmpty()) {
            repo.createPage(null);
        }
        Board first = repo.scratchpadPages().get(0);
        TestInk.appendCovering(first.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(20f, first.paperOrigin() + 20f), first.id);
        repo.saveInk(first);

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        loadScratchpad(root);
        // Direct prefs: saveGoogleSession schedules WorkManager, which smoke tests do not init.
        app.getSharedPreferences("zetteldraw_sync", android.content.Context.MODE_PRIVATE)
                .edit()
                .putString("google_email", "a@b.c")
                .putString("google_sub", "sub")
                .apply();
        com.zetteldraw.penpoc.sync.SyncConfig.noteLease(app, false, "not live", "other", 1L);
        byDescription(root, "Page options").get(0).performClick();
        idle();
        click(root, "Wipe");
        assertFalse("frozen non-writer must not wipe", first.isBlank());
        assertNull(find(root, "Page wiped"));
        app.getSharedPreferences("zetteldraw_sync", android.content.Context.MODE_PRIVATE)
                .edit().clear().apply();
        controller.pause().stop().destroy();
    }

    /**
     * Delete stays on the open sheet (no other notebook replayed — the
     * v171–v188 main-thread freeze), new ink ends the Undo window instead of
     * being lost to it, and the chip is a left pill that leaves + reachable.
     */
    @Test
    public void deleteNeverOpensOtherNotebooksAndInkEndsTheWindow() {
        Application app = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        com.zetteldraw.penpoc.data.RoomBoardRepository repo = ZettelData.repository(app);
        for (Notebook other : List.of(Notebook.NOTEBOOK_1, Notebook.NOTEBOOK_2)) {
            assertTrue(repo.ensureSheet(other.uuid, 800));
            Board page = repo.createPage(other.uuid);
            TestInk.appendCovering(page.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(30f, page.paperOrigin() + 30f), page.id);
            repo.saveInk(page);
            repo.invalidateOpenSheet(other.uuid);
        }
        Board first = repo.scratchpadPages().get(0);
        TestInk.appendCovering(first.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(20f, first.paperOrigin() + 20f), first.id);
        repo.saveInk(first);
        Board second = repo.createPage(null);
        TestInk.appendCovering(second.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(40f, second.paperOrigin() + 40f), second.id);
        repo.saveInk(second);

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        loadScratchpad(root);
        int replays = com.zetteldraw.penpoc.data.RoomBoardRepository.logReplays.get();

        byDescription(root, "Page options").get(0).performClick();
        idle();
        click(root, "Delete page");
        TextView undo = find(root, "Undo");
        assertNotNull(undo);
        View chip = (View) undo.getParent();
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) chip.getLayoutParams();
        assertEquals("content width, not a full-width bar", FrameLayout.LayoutParams.WRAP_CONTENT, lp.width);
        assertEquals(Gravity.BOTTOM | Gravity.START, lp.gravity);
        assertTrue("+ on the last page stays reachable", chip.getRight() < root.getWidth() / 2);
        assertEquals(1, byDescription(root, "Create new page").size());

        PageInkView ink = findInk(root);
        ArrayList<TouchPoint> stroke = new ArrayList<>();
        stroke.add(new TouchPoint(100f, 100f, 0.5f, 1f, 0, 0, 1L));
        stroke.add(new TouchPoint(160f, 140f, 0.5f, 1f, 0, 0, 2L));
        ink.addStroke(stroke);
        idle();
        assertNull("new ink committed the delete — no Undo that would drop it", find(root, "Undo"));
        assertFalse(repo.undoPendingDelete());
        List<Board> pages = repo.scratchpadPages();
        assertEquals(second.id, pages.get(0).id);
        assertEquals("the new stroke is on the remaining page", 2, TestInk.strokesOf(pages.get(0)).size());

        assertEquals("no ink log replayed on the main thread", replays,
                com.zetteldraw.penpoc.data.RoomBoardRepository.logReplays.get());
        assertFalse(repo.isSheetReady(Notebook.NOTEBOOK_1.uuid));
        assertFalse(repo.isSheetReady(Notebook.NOTEBOOK_2.uuid));
        controller.pause().stop().destroy();
    }

    @Test
    public void notebookGrowsAPageOnFirstInkAndPagesAreNumbered() {
        Application app = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();

        NavClicks.openNotebook(root, "Notebook 1");
        assertEquals("empty notebook shows Create new page", 1, byDescription(root, "Create new page").size());
        assertTrue(pageLabels(root).isEmpty());
        assertNull("no empty-notebook hint any more", find(root, "No notebooks yet. Tap + to add one."));

        clickDesc(root, "Create new page");
        idle();
        assertEquals(java.util.Arrays.asList("1/1"), pageLabels(root));
        List<View> emptyMenus = byDescription(root, "Page options");
        assertEquals(1, emptyMenus.size());
        assertTrue("stored blank page keeps enabled ⋮", emptyMenus.get(0).isEnabled());

        PageInkView ink = findInk(root);
        ArrayList<TouchPoint> stroke = new ArrayList<>();
        stroke.add(new TouchPoint(100f, 100f, 0.5f, 1f, 0, 0, 1L));
        stroke.add(new TouchPoint(160f, 140f, 0.5f, 1f, 0, 0, 2L));
        ink.addStroke(stroke);
        idle();
        List<Board> pages = repo.notebookPages(Notebook.NOTEBOOK_1.uuid);
        assertEquals(1, pages.size());
        assertFalse(pages.get(0).isBlank());
        List<View> menus = byDescription(root, "Page options");
        assertEquals(1, menus.size());
        assertTrue(menus.get(0).isEnabled());
        assertEquals(java.util.Arrays.asList("1/1"), pageLabels(root));

        byDescription(root, "Page options").get(0).performClick();
        idle();
        click(root, "Delete page");
        pages = repo.notebookPages(Notebook.NOTEBOOK_1.uuid);
        assertTrue("empty Ready notebook is valid", pages.isEmpty());
        assertTrue(pageLabels(root).isEmpty());
        assertEquals("Create new page remains", 1, byDescription(root, "Create new page").size());

        clickDesc(root, "Scratchpad");
        assertEquals(java.util.Arrays.asList("1/1"), pageLabels(root));
        controller.pause().stop().destroy();
    }

    @Test
    public void penStrokesAndEraseUndoAndRedoKeepPageCount() {
        Application app = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        loadScratchpad(root);
        PageInkView ink = findInk(root);
        Board page = repo.scratchpadPages().get(0);

        ink.addStroke(points(100f, 100f));
        idle();
        ink.addStroke(points(300f, 300f));
        idle();
        assertEquals(2, page.paper().strokes().size());
        assertEquals("ink does not mint a Create-new-page blank", 1, repo.scratchpadPages().size());
        assertEquals(java.util.Arrays.asList("1/1"), pageLabels(root));

        clickDesc(root, "Undo");
        assertEquals(1, page.paper().strokes().size());
        clickDesc(root, "Undo");
        assertTrue(page.isBlank());
        assertEquals("undo to blank keeps the Ready slice", 1, repo.scratchpadPages().size());
        assertEquals(java.util.Arrays.asList("1/1"), pageLabels(root));
        assertFalse(byDescription(root, "Undo").get(0).isEnabled());

        clickDesc(root, "Redo");
        clickDesc(root, "Redo");
        assertEquals(2, page.paper().strokes().size());
        assertEquals("redo does not mint a blank either", 1, repo.scratchpadPages().size());
        assertEquals(java.util.Arrays.asList("1/1"), pageLabels(root));
        assertEquals(2, repo.scratchpadPages().get(0).paper().strokes().size());

        InkRenderer.InkStroke first = page.paper().strokes().get(0);
        clickDesc(root, "Eraser");
        assertTrue(byDescription(root, "Eraser").get(0).isSelected());
        ink.eraseStrokes(points(100f, 100f));
        idle();
        assertEquals(1, page.paper().strokes().size());
        clickDesc(root, "Undo");
        assertEquals(2, page.paper().strokes().size());
        assertSame("erased stroke comes back", first, page.paper().stroke(first.id));
        clickDesc(root, "Redo");
        assertEquals(1, page.paper().strokes().size());

        ink.addStroke(points(500f, 500f));
        idle();
        assertFalse("a new edit clears redo", byDescription(root, "Redo").get(0).isEnabled());

        NavClicks.openNotebook(root, "Notebook 1");
        assertFalse("history is per page list", byDescription(root, "Undo").get(0).isEnabled());
        controller.pause().stop().destroy();
    }

    private static ArrayList<TouchPoint> points(float x, float y) {
        ArrayList<TouchPoint> list = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            list.add(new TouchPoint(x + i * 6f, y + i * 4f, 0.5f, 1f, 0, 0, 1L + i));
        }
        return list;
    }

    private static void clickDesc(View root, String description) {
        List<View> views = byDescription(root, description);
        assertEquals(description, 1, views.size());
        assertTrue(description + " clickable", views.get(0).performClick());
        idle();
    }

    /** Ensure Scratchpad is selected (re-tap while active opens the menu — skip if already selected). */
    private static void loadScratchpad(View root) {
        View scratch = byDescription(root, "Scratchpad").get(0);
        if (!scratch.isSelected()) {
            clickDesc(root, "Scratchpad");
        }
    }

    @Test
    public void moveFilesPagesIntoExistingAndNewNotebooks() {
        Application app = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        loadScratchpad(root);

        Board first = repo.scratchpadPages().get(0);
        TestInk.appendCovering(first.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(20f, first.paperOrigin() + 20f), first.id);
        repo.saveInk(first);
        Board second = repo.createPage(null);
        TestInk.appendCovering(second.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(40f, second.paperOrigin() + 40f), second.id);
        repo.saveInk(second);
        // Leave and return: Scratchpad re-tap while active toggles the menu, not a reload.
        NavClicks.openNotebook(root, "Notebook 1");
        clickDesc(root, "Scratchpad");
        idle();

        assertEquals(java.util.Arrays.asList("1/2", "2/2"), pageLabels(root));
        String movedFirst = repo.scratchpadPages().get(0).id;
        clickFirstEnabled(root, "Move");
        assertNull("Move opens notebook menu", find(root, "Moving Scratchpad 1"));
        assertNull(find(root, "Reordering Scratchpad 1"));
        // Overlay menu item is last; tab bars match earlier in DFS.
        clickLast(root, "Notebook 2");
        assertEquals(1, repo.notebookPages(Notebook.NOTEBOOK_2.uuid).size());
        assertEquals(movedFirst, repo.notebookPages(Notebook.NOTEBOOK_2.uuid).get(0).id);
        assertEquals("moving a page away updates the count", java.util.Arrays.asList("1/1"), pageLabels(root));

        // Still on Scratchpad: first chip tap selects MRU; second opens the menu.
        View chip = byDescription(root, "Switch notebook").get(0);
        assertFalse(chip.isSelected());
        assertTrue(chip.performClick());
        idle();
        assertTrue(chip.isSelected());
        assertTrue(chip.performClick());
        idle();
        click(root, "+ New notebook");
        EditText name = findEdit(root);
        name.setText("fresh");
        click(root, "Create");
        idle();
        BoardRepository.NotebookInfo fresh = null;
        for (BoardRepository.NotebookInfo each : repo.notebooks()) {
            if ("fresh".equals(each.title())) {
                fresh = each;
            }
        }
        assertNotNull(fresh);
        clickDesc(root, "Scratchpad");
        idle();
        String movedSecond = repo.scratchpadPages().get(0).id;
        clickFirstEnabled(root, "Move");
        clickLast(root, "fresh");
        // New notebook already has one Create (+) seed page (v227); Move appends.
        List<Board> freshPages = repo.notebookPages(fresh.id());
        assertEquals(2, freshPages.size());
        assertEquals(movedSecond, freshPages.get(freshPages.size() - 1).id);
        assertTrue("Scratchpad may be empty after filing the last page",
                repo.scratchpadPages().isEmpty());

        controller.pause().stop().destroy();
    }

    @Test
    public void lassoDragMovesStrokesThenUndoAndRedo() {
        Application app = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        assertTrue(repo.ensureSheet(null, 800));
        if (repo.scratchpadPages().isEmpty()) {
            repo.createPage(null);
        }
        Board page = repo.scratchpadPages().get(0);
        TestInk.appendCovering(page.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(200f, page.paperOrigin() + 200f), page.id);
        TestInk.appendCovering(page.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(500f, page.paperOrigin() + 700f), page.id);
        repo.saveInk(page);
        BoardRepository.NotebookInfo notebook = repo.createNotebook("lasso");
        assertTrue(repo.ensureSheet(notebook.id(), 800));
        repo.movePageToNotebook(page.id, notebook.id());
        InkRenderer.InkStroke original = page.paper().strokes().get(0);
        InkRenderer.InkStroke other = page.paper().strokes().get(1);

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        NavClicks.openNotebook(root, "lasso");
        PageInkView ink = findInk(root);
        assertNotNull(ink);

        View undo = byDescription(root, "Undo").get(0);
        View redo = byDescription(root, "Redo").get(0);
        assertFalse("nothing to undo yet", undo.isEnabled());
        assertFalse(redo.isEnabled());
        clickDesc(root, "Lasso");
        assertTrue("active tool is inverted", byDescription(root, "Lasso").get(0).isSelected());
        assertEquals(PageInkView.Tool.LASSO, ink.tool());
        assertNull("no instructional helper when selecting Lasso", find(root, "Circle ink to select it"));

        ArrayList<TouchPoint> outline = new ArrayList<>();
        outline.add(new TouchPoint(150f, 150f, 0.5f, 1f, 0, 0, 1L));
        outline.add(new TouchPoint(300f, 150f, 0.5f, 1f, 0, 0, 2L));
        outline.add(new TouchPoint(300f, 300f, 0.5f, 1f, 0, 0, 3L));
        outline.add(new TouchPoint(150f, 300f, 0.5f, 1f, 0, 0, 4L));
        ink.finishLasso(outline);
        idle();
        assertTrue(ink.hasSelection());
        assertTrue(ink.capturesTouches());
        assertNull("no lasso status text — the selection and its pill are the feedback",
                find(root, "1 stroke selected. Drag, or use the menu above"));
        assertFloatingLassoPill(root, ink);

        touch(ink, MotionEvent.ACTION_DOWN, 210f, 205f);
        touch(ink, MotionEvent.ACTION_MOVE, 260f, 235f);
        touch(ink, MotionEvent.ACTION_MOVE, 310f, 285f);
        touch(ink, MotionEvent.ACTION_UP, 310f, 285f);
        idle();

        // Notes: stay in the selection / move process after a drag commit.
        assertTrue("selection stays after move so it can be dragged again", ink.hasSelection());
        assertFloatingLassoPill(root, ink);
        assertEquals("stays on Lasso after one move (Notes)", PageInkView.Tool.LASSO, ink.tool());
        assertTrue(byDescription(root, "Lasso").get(0).isSelected());
        InkRenderer.InkStroke moved = page.paper().stroke(original.id);
        assertEquals(original.id, moved.id);
        assertEquals(original.points.get(0).x + 100f, moved.points.get(0).x, 0.001f);
        assertEquals(original.points.get(0).y + 80f, moved.points.get(0).y, 0.001f);
        assertEquals(other.id, page.paper().stroke(other.id).id);
        assertEquals(other.points.get(0).x, page.paper().stroke(other.id).points.get(0).x, 0.001f);
        assertTrue(undo.isEnabled());

        // Second drag without re-lassoing (Elton v75 → v76).
        touch(ink, MotionEvent.ACTION_DOWN, 310f, 285f);
        touch(ink, MotionEvent.ACTION_MOVE, 360f, 315f);
        touch(ink, MotionEvent.ACTION_UP, 360f, 315f);
        idle();
        assertTrue(ink.hasSelection());
        moved = page.paper().stroke(original.id);
        assertEquals(original.points.get(0).x + 150f, moved.points.get(0).x, 0.001f);
        assertEquals(original.points.get(0).y + 110f, moved.points.get(0).y, 0.001f);

        touch(ink, MotionEvent.ACTION_DOWN, 20f, 900f);
        touch(ink, MotionEvent.ACTION_UP, 20f, 900f);
        idle();
        assertFalse("tap outside dismisses selection", ink.hasSelection());

        clickDesc(root, "Undo");
        // Undo of second move; selection was already dismissed.
        assertEquals(original.points.get(0).x + 100f, page.paper().stroke(original.id).points.get(0).x, 0.001f);
        assertEquals(original.points.get(0).y + 80f, page.paper().stroke(original.id).points.get(0).y, 0.001f);
        assertTrue(undo.isEnabled());
        assertTrue(redo.isEnabled());
        clickDesc(root, "Undo");
        assertEquals(original.points.get(0).x, page.paper().stroke(original.id).points.get(0).x, 0.001f);
        assertEquals(original.points.get(0).y, page.paper().stroke(original.id).points.get(0).y, 0.001f);
        assertFalse(undo.isEnabled());
        assertTrue(redo.isEnabled());
        assertEquals("undo saves through the repository",
                original.points.get(0).y,
                repo.notebookPages(notebook.id()).get(0).paper().stroke(original.id).points.get(0).y, 0.001f);
        clickDesc(root, "Redo");
        assertEquals(original.points.get(0).x + 100f, page.paper().stroke(original.id).points.get(0).x, 0.001f);
        clickDesc(root, "Undo");
        assertEquals(original.points.get(0).y, page.paper().stroke(original.id).points.get(0).y, 0.001f);

        clickDesc(root, "Lasso");
        ink.finishLasso(outline);
        idle();
        assertTrue(ink.hasSelection());
        touch(ink, MotionEvent.ACTION_DOWN, 20f, 900f);
        touch(ink, MotionEvent.ACTION_UP, 20f, 900f);
        idle();
        assertFalse("tap outside cancels", ink.hasSelection());
        assertEquals(original.points.get(0).y, page.paper().stroke(original.id).points.get(0).y, 0.001f);
        assertEquals(PageInkView.Tool.LASSO, ink.tool());

        controller.pause().stop().destroy();
    }

    @Test
    public void lassoLongPressPastesAtHoldPoint() {
        Application app = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        assertTrue(repo.ensureSheet(null, 800));
        if (repo.scratchpadPages().isEmpty()) {
            repo.createPage(null);
        }
        Board page = repo.scratchpadPages().get(0);
        TestInk.appendCovering(page.paper(), com.zetteldraw.penpoc.data.TestStrokes.stroke(200f, page.paperOrigin() + 200f), page.id);
        repo.saveInk(page);
        BoardRepository.NotebookInfo notebook = repo.createNotebook("longpress-paste");
        assertTrue(repo.ensureSheet(notebook.id(), 800));
        repo.movePageToNotebook(page.id, notebook.id());
        InkRenderer.InkStroke original = page.paper().strokes().get(0);

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        NavClicks.openNotebook(root, "longpress-paste");
        idle();
        clickDesc(root, "Lasso");
        PageInkView ink = findInk(root);
        assertNotNull(ink);
        assertNotNull(page.paper());
        int strokesBefore = page.paper().strokes().size();

        ArrayList<TouchPoint> outline = new ArrayList<>();
        outline.add(new TouchPoint(150f, 150f, 0.5f, 1f, 0, 0, 1L));
        outline.add(new TouchPoint(300f, 150f, 0.5f, 1f, 0, 0, 2L));
        outline.add(new TouchPoint(300f, 300f, 0.5f, 1f, 0, 0, 3L));
        outline.add(new TouchPoint(150f, 300f, 0.5f, 1f, 0, 0, 4L));
        ink.finishLasso(outline);
        idle();
        assertTrue(ink.hasSelection());
        assertTrue(ink.copySelection());
        // Cancel selection so the page is free to scroll / long-press.
        touch(ink, MotionEvent.ACTION_DOWN, 20f, 900f);
        touch(ink, MotionEvent.ACTION_UP, 20f, 900f);
        idle();
        assertFalse(ink.hasSelection());
        assertTrue(ink.hasClipboard());

        assertTrue(ink.pasteClipboardAt(400f, 500f));
        idle();
        assertEquals(strokesBefore + 1, page.paper().strokes().size());
        assertNotNull(page.paper().stroke(original.id));

        controller.pause().stop().destroy();
    }

    @Test
    public void penReaderLeavesHolesForTheBarsAndHugsMove() {
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        CanvasActivity activity = controller.get();
        View root = activity.getWindow().getDecorView();
        idle();
        loadScratchpad(root);
        PageInkView ink = findInk(root);
        List<Rect> holes = ink.penExcludes();

        View topBar = (View) byDescription(root, "Scratchpad").get(0).getParent();
        View lasso = byDescription(root, "Lasso").get(0);
        // Lasso sits in the scrollable tool strip under the same top bar as Scratchpad.
        assertTrue("Lasso lives under the compact top bar with Scratchpad",
                under(topBar, lasso));
        assertNotNull("compact top bar is a hole in the pen reader", cover(ink, topBar, holes));

        Rect hole = null;
        for (TextView candidate : collectAll(root, "Move")) {
            hole = cover(ink, candidate, holes);
            if (hole != null) {
                break;
            }
        }
        assertNotNull("a visible Move is excluded", hole);
        assertNotNull("page number is a hole in the pen reader", cover(ink, pageLabelViews(root).get(0), holes));
        View create = byDescription(root, "Create new page").get(0);
        assertNotNull("+ Create block is a hole so stylus taps click, not raw dots",
                cover(ink, create, ink.penExcludes()));

        controller.pause().stop().destroy();
    }

    @Test
    public void createPageExcludeClearsWhenScrolledOffAndClickStillCreates() {
        Application app = androidx.test.core.app.ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        // Tall stack so + can leave the viewport.
        for (int i = 0; i < 4; i++) {
            Board page = repo.createPage(null);
            TestInk.appendCovering(page.paper(),
                    com.zetteldraw.penpoc.data.TestStrokes.stroke(10f + i, page.paperOrigin() + 10f), page.id);
            repo.saveInk(page);
        }

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        loadScratchpad(root);
        idle();
        PageInkView ink = findInk(root);
        View create = byDescription(root, "Create new page").get(0);
        assertNotNull(cover(ink, create, ink.penExcludes()));

        PageScroller scroller = findScroller(root);
        assertNotNull(scroller);
        scroller.scrollTo(0, 0);
        ShadowLooper.idleMainLooper();
        // Settle scroll hold so excludes refresh.
        ShadowLooper.shadowMainLooper().idleFor(java.time.Duration.ofMillis(400));
        create = byDescription(root, "Create new page").get(0);
        Rect visible = new Rect();
        if (!create.getGlobalVisibleRect(visible)) {
            assertNull("+ off-screen must not leave a TouchHelper hole",
                    cover(ink, create, ink.penExcludes()));
        }

        int before = repo.scratchpadPages().size();
        assertTrue(byDescription(root, "Create new page").get(0).performClick());
        idle();
        assertEquals("finger/click path still creates", before + 1, repo.scratchpadPages().size());

        controller.pause().stop().destroy();
    }

    private static boolean under(View ancestor, View child) {
        for (ViewParent p = child.getParent(); p != null; p = p.getParent()) {
            if (p == ancestor) {
                return true;
            }
        }
        return false;
    }

    /** The exclude rect that contains {@code view}, in the ink surface's coordinates. */
    private static Rect cover(PageInkView ink, View view, List<Rect> holes) {
        int[] origin = new int[2];
        int[] loc = new int[2];
        ink.getLocationOnScreen(origin);
        view.getLocationOnScreen(loc);
        Rect bounds = new Rect(
                loc[0] - origin[0],
                loc[1] - origin[1],
                loc[0] - origin[0] + view.getWidth(),
                loc[1] - origin[1] + view.getHeight());
        for (Rect hole : holes) {
            if (hole.contains(bounds)) {
                return hole;
            }
        }
        return null;
    }

    /** Every options glyph in the tab bar (pages use content-description "Page options"). */
    private static List<View> tabMenus(View root) {
        List<View> out = new ArrayList<>();
        for (TextView view : collectAll(root, "⋯")) {
            if (!"Page options".contentEquals(String.valueOf(view.getContentDescription()))) {
                out.add(view);
            }
        }
        for (TextView view : collectAll(root, "⋮")) {
            if (!"Page options".contentEquals(String.valueOf(view.getContentDescription()))) {
                out.add(view);
            }
        }
        return out;
    }

    private static List<TextView> collectAll(View root, String text) {
        List<TextView> all = new ArrayList<>();
        collect(root, text, all);
        return all;
    }

    /** The visible page-number views, top to bottom. */
    static List<TextView> pageLabelViews(View view) {
        List<TextView> out = new ArrayList<>();
        if (view.getVisibility() != View.VISIBLE) {
            return out;
        }
        CharSequence description = view.getContentDescription();
        if (view instanceof TextView && description != null && description.toString().matches("Page \\d+ of \\d+")) {
            out.add((TextView) view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                out.addAll(pageLabelViews(group.getChildAt(i)));
            }
        }
        return out;
    }

    /** Visible page numbers top to bottom, e.g. ["1/2", "2/2"]. */
    static List<String> pageLabels(View view) {
        List<String> out = new ArrayList<>();
        if (view.getVisibility() != View.VISIBLE) {
            return out;
        }
        CharSequence description = view.getContentDescription();
        if (view instanceof TextView && description != null && description.toString().matches("Page \\d+ of \\d+")) {
            out.add(((TextView) view).getText().toString());
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                out.addAll(pageLabels(group.getChildAt(i)));
            }
        }
        return out;
    }

    private static List<View> byDescription(View view, String description) {
        List<View> out = new ArrayList<>();
        collectByDescription(view, description, out);
        return out;
    }

    private static void collectByDescription(View view, String description, List<View> out) {
        if (view.getVisibility() != View.VISIBLE) {
            return;
        }
        if (description.contentEquals(String.valueOf(view.getContentDescription()))) {
            out.add(view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectByDescription(group.getChildAt(i), description, out);
            }
        }
    }

    private static void touch(View target, int action, float x, float y) {
        MotionEvent event = MotionEvent.obtain(0L, 0L, action, x, y, 0);
        target.dispatchTouchEvent(event);
        event.recycle();
    }

    /**
     * Selection chrome must be a WRAP_CONTENT pill on the window root (not a
     * MATCH_PARENT Gravity.BOTTOM snackbar), parked near the selection box.
     */
    private static void assertFloatingLassoPill(View root, PageInkView ink) {
        idle();
        TextView cut = find(root, "Cut");
        assertNotNull("Cut action visible while selected", cut);
        assertNotNull("Copy on the pill", find(root, "Copy"));
        assertNotNull("Delete on the pill", find(root, "Delete"));
        assertNull("Dup removed — Copy/Paste covers it", find(root, "Dup"));
        View pill = cut.getParent() instanceof View ? (View) cut.getParent() : null;
        assertNotNull(pill);
        assertEquals(View.VISIBLE, pill.getVisibility());
        ViewGroup.LayoutParams raw = pill.getLayoutParams();
        assertTrue("pill uses FrameLayout.LayoutParams on the window root",
                raw instanceof FrameLayout.LayoutParams);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) raw;
        assertEquals(FrameLayout.LayoutParams.WRAP_CONTENT, lp.width);
        assertEquals(FrameLayout.LayoutParams.WRAP_CONTENT, lp.height);
        assertEquals(Gravity.TOP | Gravity.START, lp.gravity);
        assertTrue("not pinned as a bottom snackbar", lp.bottomMargin == 0);
        android.graphics.RectF box = ink.selectionBoundsOnSurface();
        assertNotNull(box);
        // Pill top should sit near the selection, not at the window bottom band.
        int[] pillLoc = new int[2];
        int[] inkLoc = new int[2];
        pill.getLocationOnScreen(pillLoc);
        ink.getLocationOnScreen(inkLoc);
        int pillTopInSurface = pillLoc[1] - inkLoc[1];
        assertTrue("pill co-located with selection (pillTop=" + pillTopInSurface
                        + ", box.top=" + box.top + ", surfaceH=" + ink.getHeight() + ")",
                pillTopInSurface < ink.getHeight() * 0.75f);
        assertTrue(Math.abs(pillTopInSurface - box.top) < ink.getHeight() * 0.5f
                || Math.abs(pillTopInSurface - box.bottom) < ink.getHeight() * 0.5f);
    }

    private static PageInkView findInk(View view) {
        if (view instanceof PageInkView) {
            return (PageInkView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                PageInkView found = findInk(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static PageScroller findScroller(View view) {
        if (view instanceof PageScroller) {
            return (PageScroller) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                PageScroller found = findScroller(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void clickFirstEnabled(View root, String text) {
        List<TextView> all = new ArrayList<>();
        collect(root, text, all);
        for (TextView view : all) {
            if (view.isEnabled()) {
                view.performClick();
                idle();
                return;
            }
        }
        throw new AssertionError("no enabled " + text);
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }

    /** Bar + only — page Create-new-page also uses the glyph "+". */
    private static View barPlus(View root, View activeChip) {
        List<TextView> all = new ArrayList<>();
        collect(root, "+", all);
        for (TextView view : all) {
            if (view.getParent() == activeChip.getParent()) {
                return view;
            }
        }
        return null;
    }

    private static void click(View root, String text) {
        TextView view = find(root, text);
        assertNotNull("no view with text " + text, view);
        assertTrue(view.performClick());
        idle();
    }

    private static void clickLast(View root, String text) {
        List<TextView> all = new ArrayList<>();
        collect(root, text, all);
        assertTrue(!all.isEmpty());
        all.get(all.size() - 1).performClick();
        idle();
    }

    private static TextView find(View root, String text) {
        List<TextView> all = new ArrayList<>();
        collect(root, text, all);
        return all.isEmpty() ? null : all.get(0);
    }

    private static void collect(View view, String text, List<TextView> out) {
        if (view.getVisibility() != View.VISIBLE) {
            return;
        }
        if (view instanceof TextView && !(view instanceof EditText)
                && text.contentEquals(((TextView) view).getText())) {
            out.add((TextView) view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collect(group.getChildAt(i), text, out);
            }
        }
    }

    private static EditText findEdit(View view) {
        if (view.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (view instanceof EditText) {
            return (EditText) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                EditText found = findEdit(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

}

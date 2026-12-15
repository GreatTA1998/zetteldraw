package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.Context;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.BoardRepository;
import com.zetteldraw.penpoc.data.RoomBoardRepository;
import com.zetteldraw.penpoc.data.SyncStore;
import com.zetteldraw.penpoc.data.TestInk;
import com.zetteldraw.penpoc.data.TestStrokes;
import com.zetteldraw.penpoc.data.ZettelData;
import com.zetteldraw.penpoc.data.db.NotebookEntity;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Hold a row of the shared notebook menu and drag it: upper half of a row =
 * before it, lower half = into it, empty panel = top-level last. Every drop is
 * one {@code placeNotebook} row write; a bad drop writes nothing.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w600dp-h1000dp",
        shadows = IdleSurfaceViewShadow.class)
public class NotebookDragReorderTest {
    private BoardRepository repo;
    private BoardRepository.NotebookInfo shelf;
    private BoardRepository.NotebookInfo chapter;
    private BoardRepository.NotebookInfo scene;
    private BoardRepository.NotebookInfo notes;
    private ActivityController<CanvasActivity> controller;
    private View root;
    private long downTime;

    @Before
    public void freshRepository() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
        Application app = ApplicationProvider.getApplicationContext();
        repo = ZettelData.repository(app);
        repo.ensureSheet(null, 800);
        if (repo.scratchpadPages().isEmpty()) {
            repo.createPage(null);
        }
        app.getSharedPreferences("canvas", Context.MODE_PRIVATE).edit().clear().apply();
        // shelf → chapter → scene; notes is top-level after shelf.
        shelf = repo.createNotebook("shelf");
        chapter = repo.createNotebook("chapter", shelf.id());
        scene = repo.createNotebook("scene", chapter.id());
        notes = repo.createNotebook("notes");
        controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        root = controller.get().getWindow().getDecorView();
        idle();
    }

    @Test
    public void hierarchyRowsUseTwoTypeLevels() {
        openSwitcherMenu();
        TextView rootRow = last(root, "shelf");
        TextView child = last(root, "chapter");
        TextView deep = last(root, "scene");
        float sp = root.getResources().getDisplayMetrics().scaledDensity;
        assertEquals("root 17sp", 17f, rootRow.getTextSize() / sp, 0.1f);
        assertEquals("nested 14sp", 14f, child.getTextSize() / sp, 0.1f);
        assertEquals("any depth stays 14sp", 14f, deep.getTextSize() / sp, 0.1f);
        assertEquals(Typeface.BOLD, rootRow.getTypeface().getStyle() & Typeface.BOLD);
        assertEquals(0, child.getTypeface().getStyle() & Typeface.BOLD);
        assertEquals(0, deep.getTypeface().getStyle() & Typeface.BOLD);
        assertTrue("child indented", child.getPaddingLeft() > rootRow.getPaddingLeft());
        assertTrue("deeper indented", deep.getPaddingLeft() > child.getPaddingLeft());
        // Same addPanelButton(depth) path builds Move/Place rows.
        controller.pause().stop().destroy();
    }

    @Test
    public void archiveHidesFromDefaultMenuAndShowsAsArchiveRootLeaf() {
        repo.setNotebookArchived(scene.id(), true);
        openSwitcherMenuExpecting("shelf");
        assertNull("archived child hidden in default hierarchy", find(root, "scene"));
        assertNotNull(last(root, "chapter"));
        assertNull("Archive is never a named notebook row", find(root, "Archive"));
        View archiveIcon = NavClicks.byDescription(root, "Archive");
        assertNotNull("Archive is an icon", archiveIcon);
        assertEquals("Scratchpad icon beside Archive (tab + menu)",
                2, countDescription(root, "Scratchpad"));
        assertTrue(archiveIcon.performClick());
        idle();
        relayout(root);
        assertNotNull("Archive view lists the orphan", last(root, "scene"));
        assertNull("live parent is not in Archive view", find(root, "chapter"));
        assertEquals("SoT parent unchanged", chapter.id(), notebookById(scene.id()).parentId());
        assertTrue(notebookById(scene.id()).archived());
        View back = NavClicks.byDescription(root, "Notebooks");
        assertNotNull("Archive icon toggles back to Notebooks", back);
        assertTrue(back.performClick());
        idle();
        relayout(root);
        assertNull("back to default hierarchy hides archived orphan", find(root, "scene"));
        assertNotNull(last(root, "chapter"));
        controller.pause().stop().destroy();
    }

    @Test
    public void moveMenuScratchpadIconFilesPageBackToScratchpad() {
        NavClicks.openNotebook(root, "notes");
        idleForPaint();
        Board page = repo.createPage(notes.id());
        TestInk.appendCovering(page.paper(), TestStrokes.stroke(12f, page.paperOrigin() + 12f), page.id);
        repo.saveInk(page);
        String pageId = page.id;
        // Leave and return so the open sheet shows the new page.
        clickDesc(root, "Scratchpad");
        idle();
        NavClicks.openNotebook(root, "notes");
        idleForPaint();
        relayout(root);

        TextView number = find(root, "1/1");
        assertNotNull(number);
        TextView move = textIn((View) number.getParent(), "Move");
        assertNotNull(move);
        assertTrue(move.performClick());
        idle();
        relayout(root);
        assertNull("Move never shows Archive as a named row", find(root, "Archive"));
        View menuScratch = lastByDescription(root, "Scratchpad");
        assertNotNull(menuScratch);
        assertNotNull(NavClicks.byDescription(root, "Archive"));
        assertTrue(menuScratch.performClick());
        idle();
        idleForPaint();
        assertEquals(pageId, repo.scratchpadPages().get(repo.scratchpadPages().size() - 1).id);
        assertTrue(repo.pages(notes.id()).isEmpty());
        controller.pause().stop().destroy();
    }

    @Test
    public void holdAndDragBeforeASiblingReorders() {
        openSwitcherMenu();
        String before = treeSnapshot();
        drag("notes", "shelf", 0.25f);

        List<String> top = childIds(null);
        assertEquals(notes.id(), top.get(top.indexOf(shelf.id()) - 1));
        assertNotNull("menu stays open showing the new order", last(root, "shelf"));
        assertEquals("every notebook still listed once", before.length(), treeSnapshot().length());
        controller.pause().stop().destroy();
    }

    @Test
    public void dropOnLowerHalfNestsAsLastChild() {
        openSwitcherMenu();
        drag("notes", "shelf", 0.75f);

        assertEquals(List.of(chapter.id(), notes.id()), childIds(shelf.id()));
        // Drag from the Move menu too: the same picker, so the same gesture.
        clickDesc(root, "Scratchpad");
        idleForPaint();
        relayout(root);
        openMoveMenuForPage();
        drag("notes", "chapter", 0.25f);
        assertEquals(List.of(notes.id(), chapter.id()), childIds(shelf.id()));
        // Move still files the page into the tapped notebook afterwards.
        String pageId = repo.scratchpadPages().get(0).id;
        assertTrue(last(root, "notes").performClick());
        idleForPaint();
        assertEquals(pageId, repo.pages(notes.id()).get(0).id);
        controller.pause().stop().destroy();
    }

    @Test
    public void dropOnSelfOrOwnDescendantWritesNothing() {
        openSwitcherMenu();
        String before = treeSnapshot();

        drag("shelf", "shelf", 0.25f);
        assertEquals(before, treeSnapshot());
        drag("shelf", "chapter", 0.75f);
        assertEquals(before, treeSnapshot());
        drag("shelf", "scene", 0.25f);
        assertEquals(before, treeSnapshot());
        assertNull("no refusal hint: an invalid drop is simply not a drop",
                find(root, "Couldn’t move that notebook. It is still where it was."));
        assertNotNull("menu still up", last(root, "scene"));
        controller.pause().stop().destroy();
    }

    @Test
    public void dropOnEmptyPanelMakesTopLevelLast() {
        openSwitcherMenu();
        TextView row = last(root, "scene");
        View panel = panelOf(row);
        int[] at = new int[2];
        panel.getLocationOnScreen(at);
        hold(row);
        release(at[0] + 2f, at[1] + 2f);

        List<String> top = childIds(null);
        assertEquals(scene.id(), top.get(top.size() - 1));
        assertTrue(childIds(chapter.id()).isEmpty());
        controller.pause().stop().destroy();
    }

    @Test
    public void releaseOutsideThePanelOrACancelWritesNothing() {
        openSwitcherMenu();
        String before = treeSnapshot();
        hold(last(root, "notes"));
        release(-5f, -5f);
        assertEquals(before, treeSnapshot());

        hold(last(root, "notes"));
        long t = SystemClock.uptimeMillis();
        assertTrue(root.dispatchTouchEvent(MotionEvent.obtain(downTime, t, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)));
        settle();
        assertEquals(before, treeSnapshot());
        controller.pause().stop().destroy();
    }

    /** Elton, v192: after a drop neither the outside tap nor the chip could close the menu. */
    @Test
    public void oneTapDismissesTheMenuAfterADrop() {
        openSwitcherMenu();
        drag("notes", "shelf", 0.25f);
        int[] at = new int[2];
        panelOf(last(root, "scene")).getLocationOnScreen(at);
        tap(at[0] - 2f, at[1] + 20f);
        assertNull("outside tap closes the menu", find(root, "scene"));

        openSwitcherMenu();
        drag("notes", "shelf", 0.75f);
        assertTrue(NavClicks.byDescription(root, "Switch notebook").performClick());
        idle();
        assertNull("chip tap closes the menu", find(root, "scene"));
        controller.pause().stop().destroy();
    }

    @Test
    public void draggingTheOpenNotebookKeepsItOpenWithItsPages() {
        NavClicks.openNotebook(root, "shelf");
        idleForPaint();
        NavClicks.openNotebook(root, "chapter");
        idleForPaint();
        relayout(root);
        if (repo.pages(chapter.id()).isEmpty()) {
            repo.createPage(chapter.id());
        }
        Board page = repo.pages(chapter.id()).get(0);
        TestInk.appendCovering(page.paper(), TestStrokes.stroke(33f, page.paperOrigin() + 20f), page.id);
        repo.saveInk(page);
        List<String> pagesBefore = ids(repo.pages(chapter.id()));

        openSwitcherMenu();
        drag("chapter", "shelf", 0.25f);

        assertNull(notebookById(chapter.id()).parentId());
        assertEquals(List.of(scene.id()), childIds(chapter.id()));
        TextView chip = (TextView) NavClicks.byDescription(root, "Switch notebook");
        assertEquals("chapter", chip.getText().toString());
        assertTrue(chip.isSelected());
        assertEquals(pagesBefore, ids(repo.pages(chapter.id())));
        assertEquals(33f, repo.pages(chapter.id()).get(0).paper().strokes().get(0).points.get(0).x, 0.01f);
        controller.pause().stop().destroy();
    }

    /** Pointers sync can leave behind: a parent that never arrived, and two notebooks nested under each other. */
    @Test
    public void notebooksWithDanglingOrLoopingParentsAreListedAtTopLevelAndAreValidTargets() throws Exception {
        SyncStore.PullPage page = new SyncStore.PullPage();
        page.notebooks.add(pulled("lost-id", "lost", "ghost-parent", "zx"));
        page.notebooks.add(pulled("ring-a", "ringA", "ring-b", "zy"));
        page.notebooks.add(pulled("ring-b", "ringB", "ring-a", "zz"));
        page.cursor = 9;
        ((RoomBoardRepository) repo).applyPull(page);

        openSwitcherMenu();
        assertNotNull("a dangling parent pointer never hides a notebook", last(root, "lost"));
        assertNotNull("nor does a loop", last(root, "ringA"));
        drag("notes", "lost", 0.25f);
        List<String> top = childIds(null);
        assertEquals("before the dangling notebook, as shown", notes.id(), top.get(top.indexOf("lost-id") - 1));
        drag("shelf", "ringA", 0.75f);
        assertEquals("into a looping notebook, as shown", List.of(shelf.id()), childIds("ring-a"));
        drag("ringB", "ringA", 0.75f);
        assertEquals("a loop member into its loop-mate, as shown", List.of(shelf.id(), "ring-b"), childIds("ring-a"));
        assertTrue("and the mate stays at the top level it showed at", childIds(null).contains("ring-a"));
        assertNull(find(root, "Couldn’t move that notebook. It is still where it was."));
        drag("lost", "notes", 0.25f);
        top = childIds(null);
        assertEquals("and it is draggable itself", "lost-id", top.get(top.indexOf(notes.id()) - 1));
        controller.pause().stop().destroy();
    }

    private static NotebookEntity pulled(String id, String title, String parentId, String position) {
        NotebookEntity remote = new NotebookEntity();
        remote.id = id;
        remote.title = title;
        remote.parentId = parentId;
        remote.position = position;
        remote.createdAt = 1;
        remote.updatedAt = 1;
        remote.rev = 9;
        return remote;
    }

    // region helpers

    /** Chip tap when its notebook is already active toggles the hierarchy menu. */
    private void openSwitcherMenu() {
        openSwitcherMenuExpecting("scene");
    }

    private void openSwitcherMenuExpecting(String rowTitle) {
        View switcher = NavClicks.byDescription(root, "Switch notebook");
        assertNotNull(switcher);
        if (!switcher.isSelected()) {
            assertTrue(switcher.performClick());
            idleForPaint();
        }
        assertTrue(switcher.performClick());
        idle();
        relayout(root);
        assertNotNull("hierarchy menu open", last(root, rowTitle));
    }

    private void openMoveMenuForPage() {
        TextView number = find(root, "1/1");
        assertNotNull("Scratchpad page chrome", number);
        TextView move = textIn((View) number.getParent(), "Move");
        assertNotNull(move);
        assertTrue(move.performClick());
        idle();
        relayout(root);
    }

    /** Hold the {@code from} row, move onto {@code to} at {@code yFraction} of its height, release. */
    private void drag(String from, String to, float yFraction) {
        TextView target = last(root, to);
        hold(last(root, from));
        int[] at = new int[2];
        target.getLocationOnScreen(at);
        release(at[0] + target.getWidth() / 2f, at[1] + target.getHeight() * yFraction);
    }

    /**
     * A finger lands on {@code row} through the window and stays past the
     * long-press timeout, so the row is held the way the framework holds it
     * (touch targets down the whole view chain), not by calling the listener.
     */
    private void hold(TextView row) {
        int[] at = new int[2];
        row.getLocationOnScreen(at);
        downTime = SystemClock.uptimeMillis();
        assertTrue(root.dispatchTouchEvent(MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN,
                at[0] + row.getWidth() / 2f, at[1] + row.getHeight() / 2f, 0)));
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofMillis(ViewConfiguration.getLongPressTimeout() + 50));
        assertEquals("row is held", Typeface.BOLD, row.getTypeface().getStyle() & Typeface.BOLD);
    }

    /** The held finger moves to screen point ({@code x}, {@code y}) and lifts. */
    private void release(float x, float y) {
        long t = SystemClock.uptimeMillis();
        assertTrue(root.dispatchTouchEvent(MotionEvent.obtain(downTime, t, MotionEvent.ACTION_MOVE, x, y, 0)));
        assertTrue(root.dispatchTouchEvent(MotionEvent.obtain(downTime, t + 1, MotionEvent.ACTION_UP, x, y, 0)));
        settle();
    }

    private void tap(float x, float y) {
        long t = SystemClock.uptimeMillis();
        assertTrue(root.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0)));
        assertTrue(root.dispatchTouchEvent(MotionEvent.obtain(t, t + 1, MotionEvent.ACTION_UP, x, y, 0)));
        idle();
    }

    /** After any end of a hold the menu is back exactly once: never a stacked copy nobody can close. */
    private void settle() {
        idle();
        relayout(root);
        ArrayList<TextView> copies = new ArrayList<>();
        collectText(root, "scene", copies);
        assertEquals("menus on screen", 1, copies.size());
    }

    /** The menu frame: parent of the first ScrollView above a row. */
    private static View panelOf(View row) {
        View current = row;
        while (!(current instanceof ScrollView)) {
            current = (View) current.getParent();
        }
        return (View) current.getParent();
    }

    private BoardRepository.NotebookInfo notebookById(String id) {
        for (BoardRepository.NotebookInfo each : repo.notebooks()) {
            if (each.id().equals(id)) {
                return each;
            }
        }
        return null;
    }

    private List<String> childIds(String parentId) {
        ArrayList<String> out = new ArrayList<>();
        for (BoardRepository.NotebookInfo each : repo.notebooks()) {
            if (Objects.equals(each.parentId(), parentId)) {
                out.add(each.id());
            }
        }
        return out;
    }

    private String treeSnapshot() {
        StringBuilder out = new StringBuilder();
        for (BoardRepository.NotebookInfo each : repo.notebooks()) {
            out.append('|').append(each.id()).append(':').append(each.parentId());
        }
        return out.toString();
    }

    private static List<String> ids(List<Board> pages) {
        ArrayList<String> out = new ArrayList<>();
        for (Board page : pages) {
            out.add(page.id);
        }
        return out;
    }

    private static void clickDesc(View root, String description) {
        View view = NavClicks.byDescription(root, description);
        assertNotNull(description, view);
        assertTrue(view.performClick());
        idle();
    }

    private static int countDescription(View view, String description) {
        int n = 0;
        if (view.getVisibility() == View.VISIBLE
                && description.contentEquals(String.valueOf(view.getContentDescription()))) {
            n++;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                n += countDescription(group.getChildAt(i), description);
            }
        }
        return n;
    }

    private static View lastByDescription(View view, String description) {
        ArrayList<View> all = new ArrayList<>();
        collectDescription(view, description, all);
        assertFalse("no view with description " + description, all.isEmpty());
        return all.get(all.size() - 1);
    }

    private static void collectDescription(View view, String description, List<View> out) {
        if (view.getVisibility() != View.VISIBLE) {
            return;
        }
        if (description.contentEquals(String.valueOf(view.getContentDescription()))) {
            out.add(view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectDescription(group.getChildAt(i), description, out);
            }
        }
    }

    private static void relayout(View root) {
        root.measure(
                View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
        root.layout(0, 0, root.getWidth(), root.getHeight());
        idle();
    }

    private static TextView find(View root, String text) {
        return textIn(root, text);
    }

    private static TextView textIn(View view, String text) {
        ArrayList<TextView> all = new ArrayList<>();
        collectText(view, text, all);
        return all.isEmpty() ? null : all.get(0);
    }

    private static TextView last(View root, String text) {
        ArrayList<TextView> all = new ArrayList<>();
        collectText(root, text, all);
        assertFalse("no view with text " + text, all.isEmpty());
        return all.get(all.size() - 1);
    }

    private static void collectText(View view, String text, List<TextView> out) {
        if (view.getVisibility() != View.VISIBLE) {
            return;
        }
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) {
            out.add((TextView) view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectText(group.getChildAt(i), text, out);
            }
        }
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }

    private static void idleForPaint() {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(2));
    }

    // endregion
}

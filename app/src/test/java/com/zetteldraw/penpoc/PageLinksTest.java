package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.TestInk;
import com.zetteldraw.penpoc.data.BoardRepository;
import com.zetteldraw.penpoc.data.TestStrokes;
import com.zetteldraw.penpoc.data.ZettelData;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.time.Duration;
import java.util.List;

/** Link stores the two page ids. The line under the bars and the arrow lines follow the page in front. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class, qualifiers = "w1264dp-h1000dp",
        shadows = IdleSurfaceViewShadow.class)
public class PageLinksTest {
    @Before
    public void freshRepository() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();

        BoardRepository _repo = ZettelData.repository(
                androidx.test.core.app.ApplicationProvider.getApplicationContext());
        _repo.ensureSheet(null, 800);
        if (_repo.scratchpadPages().isEmpty()) {
            _repo.createPage(null);
        }

    }

    @Test
    public void confirmCreatesOneLinkAndBothDirectionsRender() {
        Application app = ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        BoardRepository.NotebookInfo from = repo.createNotebook("frombook");
        ensureNotebookPage(repo, from.id());
        BoardRepository.NotebookInfo to = repo.createNotebook("tobook");
        ensureNotebookPage(repo, to.id());

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        openNotebook(root, "frombook");
        openNotebook(root, "tobook");
        ink(repo, from.id(), 10f);
        ink(repo, to.id(), 10f);
        openNotebook(root, "frombook");

        clickOnPage(root, "1/1", "Link");
        assertNotNull(find(root, "Link"));
        assertNotNull(find(root, "Linking frombook 1"));
        TextView confirmOnSource = find(root, "Confirm");
        assertNotNull("confirm stays visible on the source page", confirmOnSource);
        assertFalse("confirm is disabled on the source page", confirmOnSource.isEnabled());

        PageInkView ink = findInk(root);
        relayout(root);
        assertNotNull("the linking line is a hole in the pen reader", cover(ink, linkingBar(root), ink.penExcludes()));

        openNotebook(root, "tobook");
        assertNotNull(find(root, "Linking frombook 1 to tobook 1"));
        TextView confirm = find(root, "Confirm");
        assertNotNull(confirm);
        assertTrue(confirm.isEnabled());
        click(root, "Confirm");

        String sourceId = repo.pages(from.id()).get(0).id;
        String targetId = repo.pages(to.id()).get(0).id;
        assertEquals(1, repo.linksTouching(sourceId).size());
        assertEquals(targetId, repo.linksTouching(sourceId).get(0).targetId());
        assertNotNull(find(root, "← frombook 1/1"));
        relayout(root);
        assertNotNull("the arrow line is a hole in the pen reader",
                cover(ink, find(root, "← frombook 1/1"), ink.penExcludes()));

        openNotebook(root, "frombook");
        assertNotNull(find(root, "→ tobook 1/1"));
        assertNull(find(root, "← tobook 1/1"));

        controller.pause().stop().destroy();
    }

    @Test
    public void confirmDisabledWhenThePageInFrontIsTheSource() {
        Application app = ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        BoardRepository.NotebookInfo from = repo.createNotebook("frombook");
        ensureNotebookPage(repo, from.id());
        BoardRepository.NotebookInfo to = repo.createNotebook("tobook");
        ensureNotebookPage(repo, to.id());

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        openNotebook(root, "frombook");
        openNotebook(root, "tobook");
        ink(repo, from.id(), 10f);
        openNotebook(root, "frombook");

        clickOnPage(root, "1/1", "Link");
        TextView confirm = find(root, "Confirm");
        assertNotNull(confirm);
        assertFalse(confirm.isEnabled());
        openNotebook(root, "tobook");
        confirm = find(root, "Confirm");
        assertNotNull(confirm);
        assertTrue(confirm.isEnabled());
        openNotebook(root, "frombook");
        assertNotNull(find(root, "Linking frombook 1"));
        confirm = find(root, "Confirm");
        assertNotNull("back on the source, confirm stays visible", confirm);
        assertFalse("back on the source, confirm is disabled", confirm.isEnabled());

        controller.pause().stop().destroy();
    }

    @Test
    public void cancelStoresNothing() {
        Application app = ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        BoardRepository.NotebookInfo from = repo.createNotebook("frombook");
        ensureNotebookPage(repo, from.id());
        BoardRepository.NotebookInfo to = repo.createNotebook("tobook");
        ensureNotebookPage(repo, to.id());

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        openNotebook(root, "frombook");
        openNotebook(root, "tobook");
        ink(repo, from.id(), 10f);
        ink(repo, to.id(), 10f);
        openNotebook(root, "frombook");
        clickOnPage(root, "1/1", "Link");
        openNotebook(root, "tobook");
        assertNotNull(find(root, "Confirm"));
        click(root, "Cancel");

        assertNull(find(root, "Linking frombook 1"));
        assertNull(find(root, "Confirm"));
        assertTrue(repo.linksTouching(repo.pages(from.id()).get(0).id).isEmpty());
        assertTrue(repo.linksTouching(repo.pages(to.id()).get(0).id).isEmpty());

        controller.pause().stop().destroy();
    }

    @Test
    public void displayedNumberChangesWhenAPageAboveTheTargetIsDeleted() {
        Application app = ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        BoardRepository.NotebookInfo from = repo.createNotebook("frombook");
        ensureNotebookPage(repo, from.id());
        BoardRepository.NotebookInfo to = repo.createNotebook("tobook");
        ensureNotebookPage(repo, to.id());

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        openNotebook(root, "frombook");
        openNotebook(root, "tobook");
        int height = repo.pages(to.id()).get(0).slicePx();
        ink(repo, from.id(), 10f);
        ink(repo, to.id(), height + 10f);
        // Extra blank so scroll can park on page 2 as front while linking.
        assertNotNull(repo.createPage(to.id()));
        assertEquals(3, repo.pages(to.id()).size());
        openNotebook(root, "frombook");
        clickOnPage(root, "1/1", "Link");
        openNotebook(root, "tobook");
        pageScroller(root).scrollTo(0, height);
        idle();
        relayout(root);
        assertNotNull(find(root, "Linking frombook 1 to tobook 2"));
        click(root, "Confirm");

        String above = repo.pages(to.id()).get(0).id;
        repo.deletePage(above);
        openNotebook(root, "frombook");
        assertNotNull(find(root, "→ tobook 1/2"));
        assertNull(find(root, "→ tobook 2/3"));

        controller.pause().stop().destroy();
    }

    @Test
    public void deletingEitherPageRemovesItAndDropsTheLinkOnCommit() {
        Application app = ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        BoardRepository.NotebookInfo from = repo.createNotebook("frombook");
        ensureNotebookPage(repo, from.id());
        BoardRepository.NotebookInfo to = repo.createNotebook("tobook");
        ensureNotebookPage(repo, to.id());

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        openNotebook(root, "frombook");
        openNotebook(root, "tobook");
        ink(repo, from.id(), 10f);
        ink(repo, to.id(), 10f);
        String sourceId = repo.pages(from.id()).get(0).id;
        String targetId = repo.pages(to.id()).get(0).id;
        repo.createLink(sourceId, targetId);
        openNotebook(root, "frombook");
        assertNotNull(find(root, "→ tobook 1/1"));

        // Real delete; links stay until commit, then tombstone.
        repo.deletePage(sourceId);
        assertFalse(repo.linksTouching(targetId).isEmpty());
        assertNull(repo.placeOf(sourceId));
        repo.commitPendingDelete();
        assertTrue(repo.linksTouching(targetId).isEmpty());
        openNotebook(root, "tobook");
        assertNull(find(root, "← frombook 1/1"));

        ensureNotebookPage(repo, from.id());
        ink(repo, from.id(), 10f);
        sourceId = repo.pages(from.id()).get(0).id;
        repo.createLink(sourceId, targetId);
        openNotebook(root, "tobook");
        assertNotNull(find(root, "← frombook 1/1"));
        repo.deletePage(targetId);
        repo.commitPendingDelete();
        assertTrue(repo.linksTouching(sourceId).isEmpty());
        assertNull(repo.placeOf(targetId));
        openNotebook(root, "frombook");
        assertNull(find(root, "→ tobook 1/1"));

        controller.pause().stop().destroy();
    }

    @Test
    public void tappingALineOpensThatNotebookAndPage() {
        Application app = ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        BoardRepository.NotebookInfo shelf = repo.createNotebook("shelf");
        ensureNotebookPage(repo, shelf.id());
        BoardRepository.NotebookInfo chapter = repo.createNotebook("chapter", shelf.id());
        ensureNotebookPage(repo, chapter.id());
        BoardRepository.NotebookInfo from = repo.createNotebook("frombook");
        ensureNotebookPage(repo, from.id());

        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        openNotebook(root, "frombook");
        openNotebook(root, "shelf");
        openNotebook(root, "chapter");
        int height = repo.pages(chapter.id()).get(0).slicePx();
        ink(repo, from.id(), 10f);
        ink(repo, chapter.id(), 2f * height + 10f);
        assertNotNull(repo.createPage(chapter.id()));
        assertEquals(4, repo.pages(chapter.id()).size());
        assertEquals(2, repo.pages(chapter.id()).get(0).paper().lastInkedSlice());

        openNotebook(root, "frombook");
        clickOnPage(root, "1/1", "Link");
        openNotebook(root, "shelf");
        openNotebook(root, "chapter");
        View scroller = pageScroller(root);
        // Park on page 1 so the link target banner names chapter 1 (first open after
        // grow may land on last inked until scroll is restored).
        scroller.scrollTo(0, 0);
        idle();
        relayout(root);
        assertNotNull(find(root, "Linking frombook 1 to chapter 1"));
        scroller.scrollTo(0, 2 * height);
        idle();
        relayout(root);
        assertNotNull(find(root, "Linking frombook 1 to chapter 3"));
        assertNull(find(root, "Linking frombook 1 to chapter 1"));
        scroller.scrollTo(0, 0);
        idle();
        relayout(root);
        assertNotNull(find(root, "Linking frombook 1 to chapter 1"));
        click(root, "Confirm");

        openNotebook(root, "frombook");
        click(root, "→ chapter 1/4");
        assertEquals("chapter", ((android.widget.TextView) NavClicks.byDescription(root, "Switch notebook")).getText().toString());
        assertTrue(NavClicks.byDescription(root, "Switch notebook").isSelected());
        assertNull(find(root, "shelf"));
        scroller = pageScroller(root);
        assertEquals("the link opens page 1, not the last inked page", 0, scroller.getScrollY());
        TextView first = find(root, "1/4");
        assertNotNull(first);
        int top = offsetIn(first, scroller);
        assertTrue(top >= scroller.getScrollY() && top < scroller.getScrollY() + scroller.getHeight());

        controller.pause().stop().destroy();
    }

    private static void ink(BoardRepository repo, String notebookId, float y) {
        List<Board> pages = repo.pages(notebookId);
        Board page = pages.get(pages.size() - 1);
        TestInk.appendCovering(page.paper(), TestStrokes.stroke(4f, y), page.id);
        repo.saveInk(page);
    }


    private static void ensureNotebookPage(BoardRepository repo, String notebookId) {
        repo.ensureSheet(notebookId, 800);
        if (repo.pages(notebookId).isEmpty()) {
            repo.createPage(notebookId);
        }
    }

    private static void openNotebook(View root, String title) {
        NavClicks.openNotebook(root, title);
        idleForPaint();
        relayout(root);
    }

    private static View linkingBar(View root) {
        TextView text = find(root, "Linking frombook 1");
        assertNotNull(text);
        return (View) text.getParent();
    }

    private static void clickOnPage(View root, String pageNumber, String label) {
        TextView number = find(root, pageNumber);
        assertNotNull(pageNumber, number);
        TextView control = textIn((View) number.getParent(), label);
        assertNotNull(label, control);
        assertTrue(control.performClick());
        idle();
    }

    private static View pageScroller(View view) {
        if (view instanceof PageScroller) {
            return view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                View found = pageScroller(group.getChildAt(i));
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void relayout(View root) {
        root.measure(
                View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
        root.layout(0, 0, root.getWidth(), root.getHeight());
        idle();
    }

    private static TextView textIn(View view, String text) {
        if (view.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) {
            return (TextView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = textIn(group.getChildAt(i), text);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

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

    private static void click(View root, String text) {
        TextView view = find(root, text);
        assertNotNull("no view with text " + text, view);
        assertTrue(view.performClick());
        idle();
    }

    private static TextView find(View root, String text) {
        return textIn(root, text);
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }

    private static void idleForPaint() {
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(2));
    }

    private static int offsetIn(View view, View ancestor) {
        int top = 0;
        View current = view;
        while (current != null && current != ancestor) {
            top += current.getTop();
            current = current.getParent() instanceof View ? (View) current.getParent() : null;
        }
        return top;
    }
}

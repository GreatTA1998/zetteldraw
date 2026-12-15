package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.data.BoardRepository;
import com.zetteldraw.penpoc.data.ZettelData;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

import java.io.FileOutputStream;
import java.time.Duration;

/**
 * The bottom action bar: which page it serves is a pure function of the scroll
 * position (numbers only), and while it shows, its rectangle is a pen hole.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 33, application = Application.class, qualifiers = "w632dp-h840dp-xhdpi",
        shadows = IdleSurfaceViewShadow.class)
public class StickyBarTest {
    /** Three pages of 1000: tops 0, 1000, 2000, end 3000. */
    private static final int[] TOPS = {0, 1000, 2000, 3000};

    @Test
    public void pickedPageIsTheOneHoldingTheViewportBottomEdge() {
        assertEquals("page 0 fills the view, its row is below", 0, CanvasActivity.stickyIndex(0, 800, TOPS, 48));
        assertEquals("bottom edge inside page 1", 1, CanvasActivity.stickyIndex(600, 800, TOPS, 48));
        assertEquals("page 0's row is exactly on screen", -1, CanvasActivity.stickyIndex(200, 800, TOPS, 48));
        assertEquals("page 1 only peeks in", -1, CanvasActivity.stickyIndex(230, 800, TOPS, 48));
        assertEquals("page 1 has more than 48 showing", 1, CanvasActivity.stickyIndex(260, 800, TOPS, 48));
        assertEquals("last page's row on screen", -1, CanvasActivity.stickyIndex(2200, 800, TOPS, 48));
        assertEquals("past the last page", -1, CanvasActivity.stickyIndex(2900, 800, TOPS, 48));
        assertEquals("no pages", -1, CanvasActivity.stickyIndex(0, 800, new int[]{0}, 48));
    }

    @Before
    public void freshRepository() {
        ZettelData.resetForTest();
        UiExecutors.useSynchronousForTest();
        BoardRepository repo = ZettelData.repository(ApplicationProvider.getApplicationContext());
        repo.ensureSheet(null, 800);
        if (repo.scratchpadPages().isEmpty()) {
            repo.createPage(null);
        }
    }

    @Test
    public void barFollowsScrollOwnsAPenHoleAndYieldsToModes() throws Exception {
        BoardRepository repo = ZettelData.repository(ApplicationProvider.getApplicationContext());
        BoardRepository.NotebookInfo book = repo.createNotebook("sticky");
        repo.ensureSheet(book.id(), 800);
        while (repo.pages(book.id()).size() < 3) {
            repo.createPage(book.id());
        }
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        NavClicks.openNotebook(root, "sticky");
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(2));
        relayout(root);
        PageScroller scroller = find(root, PageScroller.class);
        PageInkView ink = find(root, PageInkView.class);
        ViewGroup bar = (ViewGroup) find(root, "Share", 5).getParent();
        assertNotNull(scroller);

        scroller.scrollTo(0, scroller.getHeight() / 2);
        relayout(root);
        assertEquals("page 1's row is cut off: bar shows", View.VISIBLE, bar.getVisibility());
        assertTrue("pen may not ink over the bar", holeOver(ink, bar));
        String shot = System.getenv("ZD_STICKY_SHOT");
        if (shot != null) {
            Bitmap screen = render(root);
            try (FileOutputStream out = new FileOutputStream(shot)) {
                screen.compress(Bitmap.CompressFormat.PNG, 100, out);
            }
        }

        // Link on the bar starts the mode on that page; the mode chip owns the bottom, so the bar steps aside.
        assertTrue(((TextView) bar.getChildAt(0)).performClick());
        relayout(root);
        assertEquals(View.GONE, bar.getVisibility());
        assertTrue("mode Cancel is visible", findShown(root, "Cancel").performClick());
        relayout(root);
        assertEquals("mode over: bar returns", View.VISIBLE, bar.getVisibility());

        scroller.scrollTo(0, Integer.MAX_VALUE / 2);
        relayout(root);
        assertEquals("end of the notebook, last page's row is on screen: bar gone", View.GONE, bar.getVisibility());
        assertTrue("hole released", !holeOver(ink, bar));
        controller.pause().stop().destroy();
    }

    /** True when the pen has a hole exactly on the bar (its bounds plus the shared pad, ink-surface coordinates). */
    private static boolean holeOver(PageInkView ink, View bar) {
        int[] origin = new int[2];
        int[] at = new int[2];
        ink.getLocationOnScreen(origin);
        bar.getLocationOnScreen(at);
        int pad = 2; // CanvasActivity.MOVE_EXCLUDE_PAD_PX
        Rect box = new Rect(at[0] - origin[0] - pad, at[1] - origin[1] - pad,
                at[0] - origin[0] + bar.getWidth() + pad, at[1] - origin[1] + bar.getHeight() + pad);
        for (Rect hole : ink.penExcludes()) {
            if (hole.equals(box)) {
                return true;
            }
        }
        return false;
    }

    private static <T extends View> T find(View view, Class<T> type) {
        if (type.isInstance(view)) {
            return type.cast(view);
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                T found = find(group.getChildAt(i), type);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static TextView findShown(View view, String text) {
        if (view.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) {
            return (TextView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = findShown(group.getChildAt(i), text);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    /** First view labelled {@code text} whose parent has {@code siblings} children (the bar has 5), shown or not. */
    private static TextView find(View view, String text, int siblings) {
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())
                && view.getParent() instanceof ViewGroup
                && ((ViewGroup) view.getParent()).getChildCount() == siblings) {
            return (TextView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = find(group.getChildAt(i), text, siblings);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static Bitmap render(View view) {
        Bitmap bitmap = Bitmap.createBitmap(view.getWidth(), view.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(Color.WHITE);
        view.draw(canvas);
        return bitmap;
    }

    private static void relayout(View root) {
        root.measure(
                View.MeasureSpec.makeMeasureSpec(root.getWidth(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(root.getHeight(), View.MeasureSpec.EXACTLY));
        root.layout(0, 0, root.getWidth(), root.getHeight());
        idle();
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }
}

package com.zetteldraw.penpoc.nav;

import static org.junit.Assert.assertEquals;

import android.app.Application;
import android.content.Context;

import androidx.test.core.app.ApplicationProvider;

import com.zetteldraw.penpoc.Board;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, application = Application.class)
public class CollectionNavTest {
    private CollectionNav nav;
    private final CollectionNav.PageLayout layout = new CollectionNav.PageLayout() {
        @Override
        public int heightOf(Board page) {
            return 100;
        }

        @Override
        public int gap(List<Board> pages) {
            return 0;
        }

        @Override
        public int lastInkOffset(List<Board> pages) {
            return Math.max(0, (pages.size() - 2) * 100);
        }
    };

    @Before
    public void setUp() {
        nav = new CollectionNav(ApplicationProvider.getApplicationContext()
                .getSharedPreferences("canvas-nav-test", Context.MODE_PRIVATE));
    }

    @Test
    public void restoreUsesFingerprint() {
        List<Board> pages = pages(5);
        nav.rememberScroll("scratchpad", 200, 5, pages.get(2).id);
        int y = nav.resolveTargetY("scratchpad", null, pages, true, layout);
        assertEquals(200, y);
    }

    @Test
    public void fingerprintMismatchFallsBackToFirstOpenLastPage() {
        List<Board> pages = pages(5);
        nav.rememberScroll("scratchpad", 350, 5, pages.get(2).id);
        List<Board> shorter = pages(3);
        int y = nav.resolveTargetY("scratchpad", null, shorter, true, layout);
        assertEquals("count mismatch ⇒ first-open last page, not stale Y", 200, y);
    }

    @Test
    public void createPageScrollYPrefersPageTopWhenPlusStaysBelowFold() {
        // pageTop=400, page 500 tall + gap → plusTop=900; viewport 500 → clamp 400.
        assertEquals(400, CollectionNav.createPageScrollY(400, 900, 500));
    }

    @Test
    public void createPageScrollYClampsWhenPageShorterThanViewport() {
        // pageTop=400, short page → plusTop=550; viewport 500 → max 50.
        assertEquals(50, CollectionNav.createPageScrollY(400, 550, 500));
    }

    @Test
    public void createPageScrollYStaysZeroWhenPlusFitsInViewport() {
        // First page of empty notebook: page at 0, plus below page still on-screen.
        assertEquals(0, CollectionNav.createPageScrollY(0, 400, 500));
    }

    private static List<Board> pages(int n) {
        ArrayList<Board> list = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            list.add(new Board("p" + i, 1L));
        }
        return list;
    }
}

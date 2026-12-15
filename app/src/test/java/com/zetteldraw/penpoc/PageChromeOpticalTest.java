package com.zetteldraw.penpoc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Rect;
import android.view.Gravity;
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

import java.time.Duration;

/**
 * Page chrome contract (Link / Reorder / Move / ⋮): hit ≈ label, one word
 * line, and the ⋮ dots' ink midline on that line — checked on the real layout
 * engine and real AOSP fonts (Robolectric native graphics), including the
 * rendered pixels, not just view boxes.
 */
@RunWith(RobolectricTestRunner.class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = 33, application = Application.class, qualifiers = "w632dp-h840dp-xhdpi",
        shadows = IdleSurfaceViewShadow.class)
public class PageChromeOpticalTest {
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
    public void wordsAndDotsShareOneInkMidline() {
        Application app = ApplicationProvider.getApplicationContext();
        BoardRepository repo = ZettelData.repository(app);
        BoardRepository.NotebookInfo book = repo.createNotebook("chrome");
        repo.ensureSheet(book.id(), 800);
        if (repo.pages(book.id()).isEmpty()) {
            repo.createPage(book.id());
        }
        ActivityController<CanvasActivity> controller = Robolectric.buildActivity(CanvasActivity.class).setup();
        View root = controller.get().getWindow().getDecorView();
        idle();
        NavClicks.openNotebook(root, "chrome");
        ShadowLooper.shadowMainLooper().idleFor(Duration.ofSeconds(2));
        relayout(root);

        TextView link = find(root, "Link");
        TextView reorder = find(root, "Reorder");
        TextView move = find(root, "Move");
        TextView more = find(root, "⋮");
        assertNotNull(link);
        assertNotNull(reorder);
        assertNotNull(move);
        assertNotNull(more);
        assertZeroHitSlop(link);
        assertZeroHitSlop(reorder);
        assertZeroHitSlop(move);
        // ⋮: pad 0 too, but it fills a 40dp finger host (not glyph-only).
        assertEquals(0, more.getPaddingLeft() + more.getPaddingTop()
                + more.getPaddingRight() + more.getPaddingBottom());
        assertEquals("⋮ finger box width", dp(root, 40), more.getWidth());
        assertEquals("⋮ finger box height", dp(root, 40), more.getHeight());
        assertEquals(20f, more.getTextSize() / root.getResources().getDisplayMetrics().scaledDensity, 0.01f);
        assertEquals(Gravity.CENTER_VERTICAL, more.getGravity() & Gravity.VERTICAL_GRAVITY_MASK);

        // The three words keep one bottom line.
        assertEquals("Link/Reorder share bottom", bottomOnScreen(link), bottomOnScreen(reorder));
        assertEquals("Link/Move share bottom", bottomOnScreen(link), bottomOnScreen(move));
        // Ink midlines meet by the text-bounds definition …
        assertEquals("⋮ vs Move ink midline (text bounds)",
                glyphCenterOnScreen(more), glyphCenterOnScreen(move), 1f);

        View pageSlot = (View) link.getParent().getParent().getParent();
        // Header row: number · Link · Reorder · Share … Move · ⋮. Gutters unchanged.
        TextView number = find(root, "1/1");
        assertNotNull(number);
        assertEquals("number leads the header row", number.getParent(), link.getParent());
        assertEquals(dp(root, 10), ((ViewGroup.MarginLayoutParams) number.getLayoutParams()).leftMargin);
        assertEquals(dp(root, 14), ((ViewGroup.MarginLayoutParams) reorder.getLayoutParams()).leftMargin);
        assertEquals(dp(root, 20), ((ViewGroup.MarginLayoutParams) more.getLayoutParams()).leftMargin);

        // … and by the rendered pixels: dark-pixel midline of the dots vs of the
        // word Link, and the rim insets of the first / last ink on the row.
        Bitmap screen = render(root);
        Rect dots = inkPixels(screen, more);
        Rect word = inkPixels(screen, link);
        assertTrue("dots rendered", !dots.isEmpty());
        assertTrue("Link rendered", !word.isEmpty());
        assertEquals("⋮ vs Link ink midline (pixels)", dots.exactCenterY(), word.exactCenterY(), dp(root, 1));
        int[] slotLoc = new int[2];
        pageSlot.getLocationOnScreen(slotLoc);
        Rect num = inkPixels(screen, number);
        int leftInset = num.left - slotLoc[0];
        int rightInset = slotLoc[0] + pageSlot.getWidth() - dots.right;
        assertEquals("number ink ≈ 10dp from the left rim", dp(root, 10), leftInset, dp(root, 2));
        assertEquals("⋮ ink ≈ 22dp from the right rim", dp(root, 22), rightInset, dp(root, 2));
        // The header sits at the top of the page: the row is within the first 60dp.
        assertTrue("header at top", dots.bottom - slotLoc[1] <= dp(root, 60));
        // The number shares the row's midline with the words.
        assertEquals("number vs Link ink midline (pixels)", num.exactCenterY(), word.exactCenterY(), dp(root, 2));

        controller.pause().stop().destroy();
    }

    /** Prefs: page chrome padding 0; no 48dp min / secret hit expansion. */
    private static void assertZeroHitSlop(TextView chrome) {
        assertTrue(chrome.getPaddingLeft() == 0
                && chrome.getPaddingTop() == 0
                && chrome.getPaddingRight() == 0
                && chrome.getPaddingBottom() == 0);
        assertTrue(chrome.getMinWidth() == 0 && chrome.getMinimumWidth() == 0);
        assertTrue(chrome.getMinHeight() == 0 && chrome.getMinimumHeight() == 0);
    }

    private static int dp(View any, int value) {
        return Math.round(value * any.getResources().getDisplayMetrics().density);
    }

    private static int bottomOnScreen(View view) {
        int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        return loc[1] + view.getHeight();
    }

    /** Glyph visual center Y on screen (text-bounds midline at baseline). */
    private static float glyphCenterOnScreen(TextView tv) {
        Rect bounds = new Rect();
        String text = tv.getText().toString();
        tv.getPaint().getTextBounds(text, 0, text.length(), bounds);
        int[] loc = new int[2];
        tv.getLocationOnScreen(loc);
        return loc[1] + tv.getBaseline() + (bounds.top + bounds.bottom) / 2f;
    }

    /** Bounds of the dark pixels inside a label's box on the rendered screen (empty if none). */
    private static Rect inkPixels(Bitmap screen, TextView tv) {
        int[] loc = new int[2];
        tv.getLocationOnScreen(loc);
        Rect ink = new Rect();
        for (int y = Math.max(0, loc[1]); y < Math.min(screen.getHeight(), loc[1] + tv.getHeight()); y++) {
            for (int x = Math.max(0, loc[0]); x < Math.min(screen.getWidth(), loc[0] + tv.getWidth()); x++) {
                int c = screen.getPixel(x, y);
                if (Color.red(c) + Color.green(c) + Color.blue(c) < 3 * 128) {
                    ink.union(x, y, x + 1, y + 1);
                }
            }
        }
        return ink;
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

    private static TextView find(View view, String text) {
        if (view.getVisibility() != View.VISIBLE) {
            return null;
        }
        if (view instanceof TextView && text.contentEquals(((TextView) view).getText())) {
            return (TextView) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                TextView found = find(group.getChildAt(i), text);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static void idle() {
        ShadowLooper.idleMainLooper();
    }
}

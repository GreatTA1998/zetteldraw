package android.graphics;

/** Browser edge. Page pixels live in the canvas; this only satisfies the Boox snapshot signature. */
public class Bitmap {
    public enum Config { ARGB_8888 }

    public static Bitmap createBitmap(int width, int height, Config config) {
        return new Bitmap();
    }

    public void eraseColor(int color) {}
}

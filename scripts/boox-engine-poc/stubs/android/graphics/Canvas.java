package android.graphics;

import java.util.ArrayList;

/**
 * Browser edge for InkRenderer. Records the same drawPoint/drawLines calls
 * the Boox makes, after the canvas transform PageInkView applies.
 */
public class Canvas {
    public static final class Batch {
        public final float width;
        public final float[] xy;
        Batch(float width, float[] xy) {
            this.width = width;
            this.xy = xy;
        }
    }

    private final ArrayList<Batch> batches = new ArrayList<>();
    private float scale = 1f;
    private float dx = 0f;
    private float dy = 0f;
    private float savedScale = 1f;
    private float savedDx = 0f;
    private float savedDy = 0f;

    public Canvas() {}

    public Canvas(Bitmap bitmap) {}

    public void save() {
        savedScale = scale;
        savedDx = dx;
        savedDy = dy;
    }

    public void restore() {
        scale = savedScale;
        dx = savedDx;
        dy = savedDy;
    }

    public void clipRect(float left, float top, float right, float bottom) {}

    public void scale(float sx, float sy) {
        scale *= sx;
    }

    public void translate(float x, float y) {
        dx += x * scale;
        dy += y * scale;
    }

    public void drawPoint(float x, float y, Paint paint) {
        batches.add(new Batch(paint.getStrokeWidth() * scale, new float[] { mapX(x), mapY(y) }));
    }

    public void drawLines(float[] pts, int offset, int count, Paint paint) {
        float[] xy = new float[count];
        for (int i = 0; i < count; i += 2) {
            xy[i] = mapX(pts[offset + i]);
            xy[i + 1] = mapY(pts[offset + i + 1]);
        }
        batches.add(new Batch(paint.getStrokeWidth() * scale, xy));
    }

    public ArrayList<Batch> batches() {
        return batches;
    }

    private float mapX(float x) {
        return x * scale + dx;
    }

    private float mapY(float y) {
        return y * scale + dy;
    }
}

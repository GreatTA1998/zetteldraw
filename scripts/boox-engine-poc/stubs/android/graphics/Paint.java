package android.graphics;

/** Browser edge for the Boox canvas. Width and color come from InkRenderer. */
public class Paint {
    public static final int ANTI_ALIAS_FLAG = 1;
    float strokeWidth = 1f;
    int color = Color.BLACK;

    public Paint() {}

    public Paint(int flags) {}

    public void setColor(int color) {
        this.color = color;
    }

    public void setStrokeWidth(float width) {
        this.strokeWidth = width;
    }

    public void setStyle(Style style) {}

    public void setStrokeCap(Cap cap) {}

    public void setStrokeJoin(Join join) {}

    public float getStrokeWidth() {
        return strokeWidth;
    }

    public enum Style { FILL, STROKE, FILL_AND_STROKE }
    public enum Cap { BUTT, ROUND, SQUARE }
    public enum Join { MITER, ROUND, BEVEL }
}

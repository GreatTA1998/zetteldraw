package android.graphics;

/** Desktop stand-in so PaperCli can replay ink without the Android SDK. */
public class RectF {
  public float left;
  public float top;
  public float right;
  public float bottom;

  public RectF() {}

  public RectF(float left, float top, float right, float bottom) {
    set(left, top, right, bottom);
  }

  public RectF(RectF other) {
    if (other != null) set(other.left, other.top, other.right, other.bottom);
  }

  public void set(float left, float top, float right, float bottom) {
    this.left = left;
    this.top = top;
    this.right = right;
    this.bottom = bottom;
  }

  public void inset(float dx, float dy) {
    left += dx;
    top += dy;
    right -= dx;
    bottom -= dy;
  }

  public boolean contains(float x, float y) {
    return left < right && top < bottom && x >= left && x < right && y >= top && y < bottom;
  }
}

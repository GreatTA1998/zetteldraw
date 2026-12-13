package com.onyx.android.sdk.data.note;

/** PoC stub. Field names and the constructors NotebookPaper/InkRenderer call. Not the Onyx SDK. */
public class TouchPoint {
    public float x;
    public float y;
    public float pressure;
    public float size;
    public int tiltX;
    public int tiltY;
    public long timestamp;

    public TouchPoint() {}

    public TouchPoint(float x, float y, float pressure, float size, int tiltX, int tiltY, long timestamp) {
        this.x = x;
        this.y = y;
        this.pressure = pressure;
        this.size = size;
        this.tiltX = tiltX;
        this.tiltY = tiltY;
        this.timestamp = timestamp;
    }

    public TouchPoint(TouchPoint other) {
        this(other.x, other.y, other.pressure, other.size, other.tiltX, other.tiltY, other.timestamp);
    }
}

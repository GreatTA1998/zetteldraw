package com.onyx.android.sdk.data.note;
public class TouchPoint {
    public float x, y, pressure, size; public int tiltX, tiltY; public long timestamp;
    public TouchPoint() {}
    public TouchPoint(TouchPoint p) { this(p.x, p.y, p.pressure, p.size, p.tiltX, p.tiltY, p.timestamp); }
    public TouchPoint(float x, float y, float pressure, float size, int tiltX, int tiltY, long timestamp) { this.x = x; this.y = y; this.pressure = pressure; this.size = size; this.tiltX = tiltX; this.tiltY = tiltY; this.timestamp = timestamp; }
    public float getX() { return x; } public float getY() { return y; } public float getPressure() { return pressure; } public long getTimestamp() { return timestamp; }
}

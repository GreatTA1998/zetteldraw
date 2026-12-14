package com.zetteldraw.penpoc;

import com.onyx.android.sdk.data.note.TouchPoint;

import android.graphics.RectF;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.ListIterator;
import java.util.NoSuchElementException;

/**
 * Points of one stroke, stored as primitive columns.
 * The list still behaves as the stroke's {@link ArrayList}: {@code get}
 * returns a point with those fields, and {@code add(null)} keeps a null slot.
 */
public final class StrokePoints extends ArrayList<TouchPoint> {
    private float[] x = new float[0];
    private float[] y = new float[0];
    private float[] pressure = new float[0];
    private float[] size = new float[0];
    private short[] tiltX = new short[0];
    private short[] tiltY = new short[0];
    /** Milliseconds after {@link #t0}, the same int delta the log stores. */
    private int[] time = new int[0];
    private long t0;
    private boolean timed;
    private boolean[] hole;
    private int n;
    /** Oldest-first shift chain. Each read adds in that order, matching a fresh copy per move. */
    private Shift shift;
    private boolean shared;

    private static final class Shift {
        final float dx;
        final float dy;
        final Shift prev;
        final int depth;

        Shift(float dx, float dy, Shift prev) {
            this.dx = dx;
            this.dy = dy;
            this.prev = prev;
            this.depth = prev == null ? 1 : prev.depth + 1;
        }
    }

    static StrokePoints own(List<TouchPoint> points) {
        if (points instanceof StrokePoints packed) {
            return packed;
        }
        StrokePoints out = new StrokePoints(points.size());
        for (int i = 0; i < points.size(); i++) {
            out.add(points.get(i));
        }
        return out;
    }

    public StrokePoints(int cap) {
        super(0);
        grow(Math.max(cap, 0));
    }

    private StrokePoints() {
        super(0);
    }

    StrokePoints copy() {
        StrokePoints out = new StrokePoints(n);
        out.n = n;
        out.x = new float[n];
        out.y = new float[n];
        for (int i = 0; i < n; i++) {
            boolean holed = hole != null && hole[i];
            out.x[i] = holed ? x[i] : shiftedX(i);
            out.y[i] = holed ? y[i] : shiftedY(i);
        }
        out.pressure = Arrays.copyOf(pressure, n);
        out.size = Arrays.copyOf(size, n);
        out.tiltX = Arrays.copyOf(tiltX, n);
        out.tiltY = Arrays.copyOf(tiltY, n);
        out.time = Arrays.copyOf(time, n);
        out.t0 = t0;
        out.timed = timed;
        out.hole = hole == null ? null : Arrays.copyOf(hole, n);
        return out;
    }

    /** Every read walks the chain, so past 8 links the stroke is copied out with the same sums. */
    StrokePoints shifted(float dx, float dy) {
        if (shift != null && shift.depth >= 8) {
            return copy().shifted(dx, dy);
        }
        StrokePoints out = new StrokePoints();
        out.x = x;
        out.y = y;
        out.pressure = pressure;
        out.size = size;
        out.tiltX = tiltX;
        out.tiltY = tiltY;
        out.time = time;
        out.t0 = t0;
        out.timed = timed;
        out.hole = hole;
        out.n = n;
        out.shift = new Shift(dx, dy, shift);
        out.shared = true;
        shared = true;
        return out;
    }

    private float shiftedX(int i) {
        return addShifts(shift, x[i], true);
    }

    private float shiftedY(int i) {
        return addShifts(shift, y[i], false);
    }

    private static float addShifts(Shift shift, float v, boolean xAxis) {
        if (shift == null) {
            return v;
        }
        v = addShifts(shift.prev, v, xAxis);
        return v + (xAxis ? shift.dx : shift.dy);
    }

    private void detach() {
        if (!shared && shift == null) {
            return;
        }
        float[] nx = new float[n];
        float[] ny = new float[n];
        for (int i = 0; i < n; i++) {
            if (hole != null && hole[i]) {
                nx[i] = x[i];
                ny[i] = y[i];
            } else {
                nx[i] = shiftedX(i);
                ny[i] = shiftedY(i);
            }
        }
        x = nx;
        y = ny;
        pressure = Arrays.copyOf(pressure, n);
        size = Arrays.copyOf(size, n);
        tiltX = Arrays.copyOf(tiltX, n);
        tiltY = Arrays.copyOf(tiltY, n);
        time = Arrays.copyOf(time, n);
        hole = hole == null ? null : Arrays.copyOf(hole, n);
        shift = null;
        shared = false;
    }

    public void addRaw(float px, float py, float p, float s, int tx, int ty, long t) {
        grow(n + 1);
        x[n] = px;
        y[n] = py;
        pressure[n] = p;
        size[n] = s;
        tiltX[n] = (short) tx;
        tiltY[n] = (short) ty;
        time[n] = delta(t);
        n++;
        modCount++;
    }

    float xAt(int i) {
        live(i);
        return shiftedX(i);
    }

    float yAt(int i) {
        live(i);
        return shiftedY(i);
    }

    float pressureAt(int i) {
        live(i);
        return pressure[i];
    }

    float sizeAt(int i) {
        live(i);
        return size[i];
    }

    int tiltXAt(int i) {
        live(i);
        return tiltX[i];
    }

    int tiltYAt(int i) {
        live(i);
        return tiltY[i];
    }

    long timeAt(int i) {
        live(i);
        return t0 + time[i];
    }

    RectF bounds(float pad) {
        RectF bounds = new RectF();
        if (n == 0) {
            return bounds;
        }
        float left = xAt(0);
        float top = yAt(0);
        float right = left;
        float bottom = top;
        for (int i = 1; i < n; i++) {
            float px = xAt(i);
            float py = yAt(i);
            if (px < left) left = px;
            if (py < top) top = py;
            if (px > right) right = px;
            if (py > bottom) bottom = py;
        }
        bounds.set(left - pad, top - pad, right + pad, bottom + pad);
        return bounds;
    }

    private void live(int i) {
        if (i < 0 || i >= n) {
            throw new IndexOutOfBoundsException("index " + i + " size " + n);
        }
        if (hole != null && hole[i]) {
            throw new NullPointerException();
        }
    }

    private void grow(int want) {
        if (shared || shift != null) {
            detach();
        }
        if (want <= x.length) {
            return;
        }
        int cap = Math.max(want, Math.max(4, x.length * 2));
        x = Arrays.copyOf(x, cap);
        y = Arrays.copyOf(y, cap);
        pressure = Arrays.copyOf(pressure, cap);
        size = Arrays.copyOf(size, cap);
        tiltX = Arrays.copyOf(tiltX, cap);
        tiltY = Arrays.copyOf(tiltY, cap);
        time = Arrays.copyOf(time, cap);
        if (hole != null) {
            hole = Arrays.copyOf(hole, cap);
        }
    }

    @Override
    public int size() {
        return n;
    }

    @Override
    public boolean isEmpty() {
        return n == 0;
    }

    @Override
    public TouchPoint get(int i) {
        if (i < 0 || i >= n) {
            throw new IndexOutOfBoundsException("index " + i + " size " + n);
        }
        if (hole != null && hole[i]) {
            return null;
        }
        return new TouchPoint(shiftedX(i), shiftedY(i), pressure[i], size[i], tiltX[i], tiltY[i], t0 + time[i]);
    }

    @Override
    public boolean add(TouchPoint point) {
        grow(n + 1);
        write(n, point);
        n++;
        modCount++;
        return true;
    }

    @Override
    public void add(int i, TouchPoint point) {
        if (i < 0 || i > n) {
            throw new IndexOutOfBoundsException("index " + i + " size " + n);
        }
        grow(n + 1);
        shiftRight(i);
        write(i, point);
        n++;
        modCount++;
    }

    @Override
    public TouchPoint set(int i, TouchPoint point) {
        TouchPoint prev = get(i);
        write(i, point);
        modCount++;
        return prev;
    }

    @Override
    public TouchPoint remove(int i) {
        TouchPoint prev = get(i);
        detach();
        int moved = n - i - 1;
        if (moved > 0) {
            System.arraycopy(x, i + 1, x, i, moved);
            System.arraycopy(y, i + 1, y, i, moved);
            System.arraycopy(pressure, i + 1, pressure, i, moved);
            System.arraycopy(size, i + 1, size, i, moved);
            System.arraycopy(tiltX, i + 1, tiltX, i, moved);
            System.arraycopy(tiltY, i + 1, tiltY, i, moved);
            System.arraycopy(time, i + 1, time, i, moved);
            if (hole != null) {
                System.arraycopy(hole, i + 1, hole, i, moved);
            }
        }
        n--;
        modCount++;
        return prev;
    }

    @Override
    public boolean remove(Object value) {
        int at = indexOf(value);
        if (at < 0) {
            return false;
        }
        remove(at);
        return true;
    }

    @Override
    public void clear() {
        detach();
        n = 0;
        hole = null;
        timed = false;
        modCount++;
    }

    @Override
    public boolean addAll(Collection<? extends TouchPoint> more) {
        boolean changed = false;
        for (TouchPoint point : more) {
            add(point);
            changed = true;
        }
        return changed;
    }

    @Override
    public int indexOf(Object value) {
        for (int i = 0; i < n; i++) {
            TouchPoint point = get(i);
            if (value == null ? point == null : value.equals(point)) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public int lastIndexOf(Object value) {
        for (int i = n - 1; i >= 0; i--) {
            TouchPoint point = get(i);
            if (value == null ? point == null : value.equals(point)) {
                return i;
            }
        }
        return -1;
    }

    @Override
    public boolean contains(Object value) {
        return indexOf(value) >= 0;
    }

    @Override
    public Object[] toArray() {
        Object[] out = new Object[n];
        for (int i = 0; i < n; i++) {
            out[i] = get(i);
        }
        return out;
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T[] toArray(T[] dest) {
        if (dest.length < n) {
            dest = (T[]) java.lang.reflect.Array.newInstance(dest.getClass().getComponentType(), n);
        }
        for (int i = 0; i < n; i++) {
            dest[i] = (T) get(i);
        }
        if (dest.length > n) {
            dest[n] = null;
        }
        return dest;
    }

    @Override
    public boolean equals(Object other) {
        if (other == this) {
            return true;
        }
        if (!(other instanceof List<?> list) || list.size() != n) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            TouchPoint a = get(i);
            Object b = list.get(i);
            if (a == null ? b != null : !a.equals(b)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        int hash = 1;
        for (int i = 0; i < n; i++) {
            TouchPoint point = get(i);
            hash = 31 * hash + (point == null ? 0 : point.hashCode());
        }
        return hash;
    }

    @Override
    public Object clone() {
        return copy();
    }

    @Override
    public Iterator<TouchPoint> iterator() {
        return listIterator();
    }

    @Override
    public ListIterator<TouchPoint> listIterator() {
        return listIterator(0);
    }

    @Override
    public ListIterator<TouchPoint> listIterator(int index) {
        if (index < 0 || index > n) {
            throw new IndexOutOfBoundsException("index " + index);
        }
        return new Walk(index);
    }

    @Override
    public List<TouchPoint> subList(int from, int to) {
        if (from < 0 || to > n || from > to) {
            throw new IndexOutOfBoundsException();
        }
        return new AbstractList<>() {
            @Override
            public TouchPoint get(int i) {
                return StrokePoints.this.get(from + i);
            }

            @Override
            public int size() {
                return to - from;
            }
        };
    }

    private void write(int i, TouchPoint point) {
        detach();
        if (point == null) {
            if (hole == null) {
                hole = new boolean[x.length];
            }
            hole[i] = true;
            return;
        }
        if (hole != null) {
            hole[i] = false;
        }
        x[i] = point.x;
        y[i] = point.y;
        pressure[i] = point.pressure;
        size[i] = point.size;
        tiltX[i] = (short) point.tiltX;
        tiltY[i] = (short) point.tiltY;
        time[i] = delta(point.timestamp);
    }

    private int delta(long t) {
        if (!timed) {
            t0 = t;
            timed = true;
        }
        return (int) (t - t0);
    }

    private void shiftRight(int i) {
        detach();
        int moved = n - i;
        if (moved <= 0) {
            return;
        }
        System.arraycopy(x, i, x, i + 1, moved);
        System.arraycopy(y, i, y, i + 1, moved);
        System.arraycopy(pressure, i, pressure, i + 1, moved);
        System.arraycopy(size, i, size, i + 1, moved);
        System.arraycopy(tiltX, i, tiltX, i + 1, moved);
        System.arraycopy(tiltY, i, tiltY, i + 1, moved);
        System.arraycopy(time, i, time, i + 1, moved);
        if (hole != null) {
            System.arraycopy(hole, i, hole, i + 1, moved);
            hole[i] = false;
        }
    }

    private final class Walk implements ListIterator<TouchPoint> {
        private int at;
        private int last = -1;
        private int seen = modCount;

        Walk(int index) {
            at = index;
        }

        @Override
        public boolean hasNext() {
            return at < n;
        }

        @Override
        public TouchPoint next() {
            check();
            if (at >= n) {
                throw new NoSuchElementException();
            }
            last = at;
            return get(at++);
        }

        @Override
        public boolean hasPrevious() {
            return at > 0;
        }

        @Override
        public TouchPoint previous() {
            check();
            if (at <= 0) {
                throw new NoSuchElementException();
            }
            last = --at;
            return get(at);
        }

        @Override
        public int nextIndex() {
            return at;
        }

        @Override
        public int previousIndex() {
            return at - 1;
        }

        @Override
        public void remove() {
            check();
            if (last < 0) {
                throw new IllegalStateException();
            }
            StrokePoints.this.remove(last);
            at = last;
            last = -1;
            seen = modCount;
        }

        @Override
        public void set(TouchPoint point) {
            check();
            if (last < 0) {
                throw new IllegalStateException();
            }
            StrokePoints.this.set(last, point);
            seen = modCount;
        }

        @Override
        public void add(TouchPoint point) {
            check();
            StrokePoints.this.add(at++, point);
            last = -1;
            seen = modCount;
        }

        private void check() {
            if (seen != modCount) {
                throw new java.util.ConcurrentModificationException();
            }
        }
    }
}

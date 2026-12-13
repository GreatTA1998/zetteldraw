package com.zetteldraw.penpoc;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;

import com.zetteldraw.penpoc.data.NotebookPaper;

import java.util.ArrayList;
import java.util.List;

/**
 * Same-package edge so the browser can call InkRenderer.drawAll without
 * changing its visibility. Geometry and widths stay inside InkRenderer.
 */
public final class SliceDraw {
    private SliceDraw() {}

    public static float[] render(NotebookPaper paper, int slice, float scale) {
        Canvas canvas = new Canvas();
        canvas.save();
        canvas.scale(scale, scale);
        canvas.translate(0f, -paper.origin(slice));
        Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
        ink.setStyle(Paint.Style.STROKE);
        ink.setColor(Color.BLACK);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeJoin(Paint.Join.ROUND);
        List<InkRenderer.InkStroke> strokes = paper.touching(slice);
        InkRenderer.drawAll(canvas, ink, strokes);
        canvas.restore();
        return pack(canvas.batches());
    }

    private static float[] pack(ArrayList<Canvas.Batch> batches) {
        int n = 0;
        for (Canvas.Batch batch : batches) n += 2 + batch.xy.length;
        float[] out = new float[n];
        int at = 0;
        for (Canvas.Batch batch : batches) {
            out[at++] = batch.width;
            out[at++] = batch.xy.length;
            System.arraycopy(batch.xy, 0, out, at, batch.xy.length);
            at += batch.xy.length;
        }
        return out;
    }
}

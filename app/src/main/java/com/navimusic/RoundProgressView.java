package com.navimusic;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

public class RoundProgressView extends View {
    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float progress = 0f;

    public RoundProgressView(Context c) {
        this(c, null);
    }

    public RoundProgressView(Context c, AttributeSet a) {
        super(c, a);
        track.setStyle(Paint.Style.STROKE);
        track.setColor(0x4D9AB0C9);
        bar.setStyle(Paint.Style.STROKE);
        bar.setStrokeCap(Paint.Cap.ROUND);
        bar.setColor(0xFFFFC24A);
    }

    public void setProgress(float p) {
        float v = Math.max(0f, Math.min(1f, p));
        if (Math.abs(v - progress) > 0.002f) {
            progress = v;
            invalidate();
        }
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        float stroke = Math.max(3f, Math.min(w, h) * 0.032f);
        track.setStrokeWidth(stroke);
        bar.setStrokeWidth(stroke);
        float pad = stroke;
        RectF rect = new RectF(pad, pad, w - pad, h - pad);
        canvas.drawArc(rect, -90f, 360f, false, track);
        if (progress > 0f) {
            canvas.drawArc(rect, -90f, 360f * progress, false, bar);
        }
    }
}

package com.navimusic;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

public class RoundProgressView extends View {
    public interface OnSeekListener {
        void onSeekStart();
        void onSeek(float progress);
        void onSeekEnd(float progress);
    }

    private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
    private float progress = 0f;
    private boolean scrubbing = false;
    private OnSeekListener seekListener;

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
        setClickable(true);
    }

    public void setOnSeekListener(OnSeekListener l) {
        seekListener = l;
    }

    public boolean isScrubbing() {
        return scrubbing;
    }

    public void setProgress(float p) {
        float v = Math.max(0f, Math.min(1f, p));
        if (Math.abs(v - progress) > 0.002f) {
            progress = v;
            invalidate();
        }
    }

    /** 12 点为 0%，顺时针一整圈为 100%；只有环带区域响应，中心播放键仍可正常点击。 */
    private float progressAt(float x, float y) {
        float dx = x - getWidth() / 2f;
        float dy = y - getHeight() / 2f;
        double deg = Math.toDegrees(Math.atan2(dy, dx)) + 90.0;
        return (float) (((deg % 360.0) + 360.0) % 360.0) / 360f;
    }

    private boolean onRing(float x, float y) {
        float dx = x - getWidth() / 2f;
        float dy = y - getHeight() / 2f;
        double dist = Math.hypot(dx, dy);
        float size = Math.min(getWidth(), getHeight());
        return dist >= size * 0.30f && dist <= size * 0.62f;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX();
        float y = e.getY();
        if (e.getAction() == MotionEvent.ACTION_DOWN) {
            if (!onRing(x, y)) return false;
            Api.log("ring touch down: " + x + "," + y + " p=" + progressAt(x, y));
            scrubbing = true;
            setProgress(progressAt(x, y));
            if (seekListener != null) seekListener.onSeekStart();
            if (seekListener != null) seekListener.onSeek(progress);
            return true;
        }
        if (!scrubbing) return false;
        if (e.getAction() == MotionEvent.ACTION_MOVE) {
            setProgress(progressAt(x, y));
            if (seekListener != null) seekListener.onSeek(progress);
            return true;
        }
        if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
            scrubbing = false;
            if (seekListener != null) seekListener.onSeekEnd(progress);
            return true;
        }
        return false;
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

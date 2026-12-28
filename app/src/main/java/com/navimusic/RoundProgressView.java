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
    private boolean active = false;
    private boolean scrubbing = false;
    private float lastAngle = 0f;
    private float accumDeg = 0f;
    private float anchorProgress = 0f;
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

    /** 仅小红点激活后接收划圈手势；未激活时外圈不响应，避免误触。 */
    public void setActive(boolean v) {
        active = v;
        if (!v) scrubbing = false;
    }

    public boolean isScrubbing() {
        return scrubbing;
    }

    public void setProgress(float p) {
        float v = Math.max(0f, Math.min(1f, p));
        if (Math.abs(v - progress) > 0.001f) {
            progress = v;
            invalidate();
        }
    }

    private float angleAt(float x, float y) {
        float deg = (float) Math.toDegrees(Math.atan2(y - getHeight() / 2f, x - getWidth() / 2f));
        return (deg % 360f + 360f) % 360f;
    }

    private boolean onRing(float x, float y) {
        double dist = Math.hypot(x - getWidth() / 2f, y - getHeight() / 2f);
        float size = Math.min(getWidth(), getHeight());
        return dist >= size * 0.18f && dist <= size * 0.75f;
    }

    /** 以按下时的歌曲进度为基准，按手指沿圆转过的角度增量顺/逆时针调整，跨 12 点不跳变。 */
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!active) return false;
        float x = e.getX();
        float y = e.getY();
        if (e.getAction() == MotionEvent.ACTION_DOWN) {
            if (!onRing(x, y)) return false;
            beginScrubAt(x, y);
            return true;
        }
        if (!scrubbing) return false;
        if (e.getAction() == MotionEvent.ACTION_MOVE) {
            moveScrubTo(x, y);
            return true;
        }
        if (e.getAction() == MotionEvent.ACTION_UP || e.getAction() == MotionEvent.ACTION_CANCEL) {
            endScrub();
            return true;
        }
        return false;
    }

    /** 供播放键长按激活后，用同一根手指从播放键位置直接启动划圈。坐标为相对本 View 的像素。 */
    public void beginScrubAt(float x, float y) {
        if (!active || scrubbing) return;
        scrubbing = true;
        anchorProgress = progress;
        accumDeg = 0f;
        lastAngle = angleAt(x, y);
        if (seekListener != null) seekListener.onSeekStart();
    }

    public void moveScrubTo(float x, float y) {
        if (!scrubbing) return;
        float size = Math.min(getWidth(), getHeight());
        double dist = Math.hypot(x - getWidth() / 2f, y - getHeight() / 2f);
        if (dist < size * 0.1f) return; // 圆心附近角度抖动大，移到外圈后再开始累计
        float cur = angleAt(x, y);
        float delta = ((cur - lastAngle + 540f) % 360f) - 180f;
        lastAngle = cur;
        accumDeg += delta;
        setProgress(anchorProgress + accumDeg / 360f);
        if (seekListener != null) seekListener.onSeek(progress);
    }

    public void endScrub() {
        if (!scrubbing) return;
        scrubbing = false;
        if (seekListener != null) seekListener.onSeekEnd(progress);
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

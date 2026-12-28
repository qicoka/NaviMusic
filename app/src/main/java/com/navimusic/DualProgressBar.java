package com.navimusic;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.util.AttributeSet;
import android.view.View;

/** 时间行下方的双色进度条：深色底轨 + 手机本地保存进度 + 琥珀色播放进度。 */
public class DualProgressBar extends View {
    private static final int COLOR_TRACK = 0x33222E3C;
    private static final int COLOR_DOWNLOADED = 0xFF5B9CD6;
    private static final int COLOR_PLAYED = 0xFFFFC24A;

    private float playProgress = 0f;
    private float downloadProgress = 0f;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    public DualProgressBar(Context c) {
        super(c);
    }

    public DualProgressBar(Context c, AttributeSet attrs) {
        super(c, attrs);
    }

    public void setProgress(float play, float download) {
        playProgress = clamp(play);
        downloadProgress = Math.max(playProgress, clamp(download));
        invalidate();
    }

    private static float clamp(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        float h = getHeight();
        if (w <= 0 || h <= 0) return;
        float r = h / 2f;

        rect.set(0f, 0f, w, h);
        paint.setColor(COLOR_TRACK);
        canvas.drawRoundRect(rect, r, r, paint);

        float dw = w * downloadProgress;
        if (dw > 0.5f) {
            rect.set(0f, 0f, dw, h);
            paint.setColor(COLOR_DOWNLOADED);
            canvas.drawRoundRect(rect, Math.min(r, dw / 2f), r, paint);
        }

        float pw = w * playProgress;
        if (pw > 0.5f) {
            rect.set(0f, 0f, pw, h);
            paint.setColor(COLOR_PLAYED);
            canvas.drawRoundRect(rect, Math.min(r, pw / 2f), r, paint);
        }
    }
}

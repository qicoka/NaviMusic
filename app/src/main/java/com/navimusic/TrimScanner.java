package com.navimusic;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.net.Uri;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** 扫描已下载 MP3 的头尾静音/淡出位置，返回可裁剪的 {startMs, endMs}；结果由 LocalMusic 缓存复用。 */
public final class TrimScanner {
    private static final int WINDOW_MS = 20;
    private static final int SCAN_MS = 8000;
    private static final int THRESHOLD = 250; // 约 -42 dBFS 的 16bit PCM RMS
    private static final int MARGIN_MS = 40;

    private TrimScanner() {}

    /** 头部取第一个超过阈值的窗口，尾部取最后一个超过阈值的窗口。 */
    public static int[] scan(Context c, String uri) {
        int duration = durationMs(c, uri);
        int[] fallback = {0, Math.max(0, duration)};
        if (duration < 4000) return fallback;
        int span = Math.min(SCAN_MS, duration / 3);
        int head = scanRange(c, uri, 0, span, true);
        int tail = scanRange(c, uri, Math.max(0, duration - span), duration, false);
        if (head < 0 || tail < 0) return fallback;
        int start = Math.max(0, head - MARGIN_MS);
        int end = Math.min(duration, tail + MARGIN_MS);
        if (end - start < duration * 0.5f) return fallback;
        Api.log("trim scanned: " + start + ".." + end + " / " + duration);
        return new int[]{start, end};
    }

    private static int durationMs(Context c, String uri) {
        MediaMetadataRetriever mr = new MediaMetadataRetriever();
        try {
            mr.setDataSource(c, Uri.parse(uri));
            String v = mr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
            return v == null ? 0 : Integer.parseInt(v);
        } catch (Exception e) {
            return 0;
        } finally {
            try { mr.release(); } catch (Exception ignored) {}
        }
    }

    /** 解码 [fromMs, toMs] 的 PCM，按 20ms 窗口计算 RMS；firstHit 为 true 取首个超阈值窗口，否则取末个，返回绝对毫秒。 */
    private static int scanRange(Context c, String uri, long fromMs, long toMs, boolean firstHit) {
        MediaExtractor ex = new MediaExtractor();
        MediaCodec codec = null;
        try {
            ex.setDataSource(c, Uri.parse(uri), null);
            int track = -1;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                String mime = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; break; }
            }
            if (track < 0) return -1;
            ex.selectTrack(track);
            MediaFormat fmt = ex.getTrackFormat(track);
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            codec.configure(fmt, null, null, 0);
            codec.start();
            ex.seekTo(fromMs * 1000L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);

            long endUs = toMs * 1000L;
            long originUs = fromMs * 1000L;
            long startUs = Math.max(0, originUs - 150000L);
            double[] sums = new double[(SCAN_MS + 400) / WINDOW_MS + 8];
            int[] counts = new int[sums.length];
            boolean inputDone = false;
            boolean eos = false;
            long deadline = System.nanoTime() + 6_000_000_000L;

            while (!eos && System.nanoTime() < deadline) {
                while (!inputDone) {
                    int inIdx = codec.dequeueInputBuffer(0);
                    if (inIdx < 0) break;
                    ByteBuffer in = codec.getInputBuffer(inIdx);
                    int size = ex.readSampleData(in, 0);
                    long pts = ex.getSampleTime();
                    if (size < 0 || pts > endUs + 200000L) {
                        codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        inputDone = true;
                        break;
                    }
                    codec.queueInputBuffer(inIdx, 0, size, pts, 0);
                    ex.advance();
                }
                boolean drained = false;
                while (true) {
                    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                    int outIdx = codec.dequeueOutputBuffer(info, 0);
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        MediaFormat outFmt = codec.getOutputFormat();
                        if (outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)
                                && outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT) {
                            return -1;
                        }
                        continue;
                    }
                    if (outIdx < 0) break;
                    drained = true;
                    ByteBuffer out = codec.getOutputBuffer(outIdx);
                    if (out != null && info.size >= 2 && info.presentationTimeUs >= startUs) {
                        int win = (int) ((info.presentationTimeUs - originUs) / (WINDOW_MS * 1000L));
                        if (win >= 0 && win < sums.length) {
                            out.order(ByteOrder.LITTLE_ENDIAN);
                            int shorts = info.size / 2;
                            double sum = 0;
                            for (int i = 0; i < shorts; i++) {
                                double v = out.getShort(i * 2);
                                sum += v * v;
                            }
                            sums[win] += sum;
                            counts[win] += shorts;
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        eos = true;
                        break;
                    }
                }
                if (inputDone && !drained) break;
            }
            int hit = -1;
            for (int i = 0; i < sums.length; i++) {
                if (counts[i] > 0 && Math.sqrt(sums[i] / counts[i]) > THRESHOLD) {
                    hit = i;
                    if (firstHit) break;
                }
            }
            return hit < 0 ? -1 : (int) (originUs / 1000L) + hit * WINDOW_MS + (firstHit ? 0 : WINDOW_MS);
        } catch (Exception e) {
            Api.log("trim scan failed: " + e.getMessage());
            return -1;
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) {}
                try { codec.release(); } catch (Exception ignored) {}
            }
            ex.release();
        }
    }
}

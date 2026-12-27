package com.navimusic;

import android.media.audiofx.Equalizer;
import android.util.Log;

public final class EqPresets {
    private static final String TAG = "EqPresets";
    /** 对齐常见 Android / 高通 offload 5 段均衡器的中心频率（Hz）。 */
    private static final double[] ANCHOR_HZ = {75, 290, 1120, 2850, 10000};

    public static final String[] NAMES = {
            "关闭",
            "手机外放 · 清晰（推荐）",
            "车载 · 路噪补偿",
            "手机低音增强",
            "人声清晰",
            "流行",
            "摇滚",
            "电子",
            "柔和夜间"
    };

    /** 每段目标增益（dB），依次对应 ANCHOR_HZ 的 5 个锚点，幅度做到切换可听。 */
    private static final double[][] GAINS = {
            {0, 0, 0, 0, 0},
            {0, -2, 2, 4, 1},
            {3, 4, 3, 5, 2},
            {6, 8, 1, -1, 1},
            {-5, -3, 3, 6, 2},
            {3, 3, 1, 3, 1},
            {6, 2, -1, 4, 2},
            {8, 4, -2, 5, 2},
            {-2, 0, 1, -4, -5}
    };

    private EqPresets() {}

    public static boolean exists(String name) {
        for (String n : NAMES) if (n.equals(name)) return true;
        return false;
    }

    public static void apply(Equalizer eq, String name) {
        int idx = 0;
        for (int i = 0; i < NAMES.length; i++) {
            if (NAMES[i].equals(name)) { idx = i; break; }
        }
        double[] gains = GAINS[idx];
        short bands = eq.getNumberOfBands();
        short[] range = eq.getBandLevelRange();
        int minDb = range[0] / 100;
        int maxDb = range[1] / 100;
        StringBuilder freqs = new StringBuilder();
        StringBuilder levels = new StringBuilder();
        for (short i = 0; i < bands; i++) {
            double freqHz = eq.getCenterFreq(i) / 1000.0;
            double db = gainAt(freqHz, gains);
            db = Math.max(minDb, Math.min(maxDb, db));
            eq.setBandLevel(i, (short) Math.round(db * 100));
            if (i > 0) { freqs.append(','); levels.append(','); }
            freqs.append(Math.round(freqHz));
            levels.append(Math.round(db));
        }
        eq.setEnabled(idx != 0);
        Log.i(TAG, "preset=" + name + " enabled=" + (idx != 0)
                + " range=[" + minDb + "," + maxDb + "]dB"
                + " centers=[" + freqs + "]Hz applied=[" + levels + "]dB");
    }

    /** 按对数频率在 5 个锚点之间插值，兼容 5 段及更多段的设备。 */
    private static double gainAt(double freqHz, double[] gains) {
        if (freqHz <= ANCHOR_HZ[0]) return gains[0];
        if (freqHz >= ANCHOR_HZ[ANCHOR_HZ.length - 1]) return gains[gains.length - 1];
        for (int i = 1; i < ANCHOR_HZ.length; i++) {
            if (freqHz <= ANCHOR_HZ[i]) {
                double t = Math.log(freqHz / ANCHOR_HZ[i - 1])
                        / Math.log(ANCHOR_HZ[i] / ANCHOR_HZ[i - 1]);
                return gains[i - 1] + t * (gains[i] - gains[i - 1]);
            }
        }
        return 0;
    }
}

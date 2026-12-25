package com.navimusic;

import android.media.audiofx.Equalizer;

public final class EqPresets {
    private static final double[] FREQ = {60, 150, 230, 400, 910, 1500, 3600, 8000, 14000};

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

    private static final double[][] GAINS = {
            {0, 0, 0, 0, 0, 0, 0, 0, 0},
            {0, 0, 0, -1, 0, 1, -2, -1, -1},
            {0, 1, 2, 1, 2, 1, 0, 0, 0},
            {1, 2, 3, -1, 0, 0, 0, 0, 0},
            {-3, -2, -2, -1, 1, 2, 3, 0, 0},
            {1, 2, 2, 0, 1, 2, 1, 1, 0},
            {3, 2, -2, -2, 0, 2, 2, 1, 1},
            {3, 3, -1, -2, 0, 1, 3, 2, 1},
            {0, 0, 1, 0, 0, 0, -3, -2, -2}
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
        for (short i = 0; i < bands; i++) {
            double freqHz = eq.getCenterFreq(i) / 1000.0;
            double db = gainAt(freqHz, gains);
            db = Math.max(minDb, Math.min(maxDb, db));
            eq.setBandLevel(i, (short) Math.round(db * 100));
        }
        eq.setEnabled(idx != 0);
    }

    private static double gainAt(double freqHz, double[] gains) {
        if (freqHz <= FREQ[0]) return gains[0];
        if (freqHz >= FREQ[FREQ.length - 1]) return gains[gains.length - 1];
        for (int i = 1; i < FREQ.length; i++) {
            if (freqHz <= FREQ[i]) {
                double t = (freqHz - FREQ[i - 1]) / (FREQ[i] - FREQ[i - 1]);
                return gains[i - 1] + t * (gains[i] - gains[i - 1]);
            }
        }
        return 0;
    }
}

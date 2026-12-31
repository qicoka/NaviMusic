package com.navimusic;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

public final class Prefs {
    private static final String NAME = "navimusic_prefs";
    public static final String DEFAULT_URL = "http://example.com:30488/";
    private static final String KEY_QUEUE = "playback_queue";
    private static final String KEY_INDEX = "playback_index";
    private static final String KEY_POSITION = "playback_position";
    private static final String KEY_QUEUE_TITLE = "playback_queue_title";
    private static final String KEY_EQ = "eq_preset";
    private static final String KEY_PLAY_MODE = "play_mode";
    private static final String KEY_SLEEP_ENABLED = "sleep_enabled";
    private static final String KEY_SLEEP_MINUTES = "sleep_minutes";
    private static final String KEY_SLEEP_DEADLINE = "sleep_deadline";
    public static final String DEFAULT_EQ = "手机外放 · 清晰（推荐）";
    public static final String DEFAULT_QUALITY = "higher";
    public static final String[] QUALITY_LEVELS = {"standard", "higher", "exhigh", "lossless"};
    public static final String[] QUALITY_LABELS = {
            "标准 128k MP3", "较高 192k MP3", "极高 320k MP3", "无损 FLAC"
    };
    public static final int MODE_ORDER = 0;
    public static final int MODE_SINGLE = 1;
    public static final int MODE_SHUFFLE = 2;

    private Prefs() {}

    private static SharedPreferences sp(Context c) {
        return c.getApplicationContext().getSharedPreferences(NAME, Context.MODE_PRIVATE);
    }

    public static String baseUrl(Context c) {
        String v = sp(c).getString("base_url", DEFAULT_URL);
        return (v == null || v.trim().isEmpty()) ? DEFAULT_URL : v.trim();
    }

    public static void baseUrl(Context c, String v) {
        sp(c).edit().putString("base_url", v == null ? "" : v.trim()).apply();
    }

    public static String token(Context c) {
        String v = sp(c).getString("token", "");
        return v == null ? "" : v.trim();
    }

    public static void token(Context c, String v) {
        sp(c).edit().putString("token", v == null ? "" : v.trim()).apply();
    }

    public static boolean autoSave(Context c) {
        return sp(c).getBoolean("auto_save", true);
    }

    public static void autoSave(Context c, boolean v) {
        sp(c).edit().putBoolean("auto_save", v).apply();
    }

    public static boolean wifiOnly(Context c) {
        return sp(c).getBoolean("wifi_only", false);
    }

    public static void wifiOnly(Context c, boolean v) {
        sp(c).edit().putBoolean("wifi_only", v).apply();
    }

    /** 无缝播放三档：关闭（不裁剪、保留预载）/ 跳过空白（静音 trim）/ 跳过前奏尾奏（按歌词时间）。 */
    public static final int GAPLESS_OFF = 0;
    public static final int GAPLESS_TRIM = 1;
    public static final int GAPLESS_LYRICS = 2;
    public static final String[] GAPLESS_LABELS = {
            "关闭", "跳过空白", "跳过前奏 尾奏（按歌词，无歌词则跳过空白）"
    };

    public static int gaplessMode(Context c) {
        int v = sp(c).getInt("gapless_mode", -1);
        if (v >= GAPLESS_OFF && v <= GAPLESS_LYRICS) return v;
        // 兼容旧版布尔开关
        return sp(c).getBoolean("gapless", true) ? GAPLESS_TRIM : GAPLESS_OFF;
    }

    public static void gaplessMode(Context c, int v) {
        sp(c).edit()
                .putInt("gapless_mode", Math.max(GAPLESS_OFF, Math.min(GAPLESS_LYRICS, v)))
                .putBoolean("gapless", v != GAPLESS_OFF)
                .apply();
    }

    /** 是否启用头尾裁剪（不含「关闭」档）。 */
    public static boolean gapless(Context c) {
        return gaplessMode(c) != GAPLESS_OFF;
    }

    /** 头尾淡出淡进（交叉淡化）：当前歌尾部淡出秒数、下一首开头淡进秒数，0–10 秒，默认各 3 秒。 */
    public static int fadeOutSec(Context c) {
        return Math.max(0, Math.min(10, sp(c).getInt("fade_out_sec", 3)));
    }

    public static void fadeOutSec(Context c, int v) {
        sp(c).edit().putInt("fade_out_sec", Math.max(0, Math.min(10, v))).apply();
    }

    public static int fadeInSec(Context c) {
        return Math.max(0, Math.min(10, sp(c).getInt("fade_in_sec", 3)));
    }

    public static void fadeInSec(Context c, int v) {
        sp(c).edit().putInt("fade_in_sec", Math.max(0, Math.min(10, v))).apply();
    }

    /** 车载蓝牙歌词：把当前歌词行写入 AVRCP TITLE 字段，供车机首行显示单行字幕。 */
    public static boolean btLyrics(Context c) {
        return sp(c).getBoolean("bt_lyrics", true);
    }

    public static void btLyrics(Context c, boolean v) {
        sp(c).edit().putBoolean("bt_lyrics", v).apply();
    }

    /** 首页当前时间：默认显示，24 小时制。 */
    public static boolean showClock(Context c) {
        return sp(c).getBoolean("show_clock", true);
    }

    public static void showClock(Context c, boolean v) {
        sp(c).edit().putBoolean("show_clock", v).apply();
    }

    public static boolean clock24(Context c) {
        return sp(c).getBoolean("clock_24", true);
    }

    public static void clock24(Context c, boolean v) {
        sp(c).edit().putBoolean("clock_24", v).apply();
    }

    /** 音质档位：standard/higher/exhigh 为 MP3，lossless 为 FLAC；两端按此分目录缓存。 */
    public static String quality(Context c) {
        String v = sp(c).getString("quality", DEFAULT_QUALITY);
        if (v == null) return DEFAULT_QUALITY;
        v = v.trim().toLowerCase();
        for (String q : QUALITY_LEVELS) {
            if (q.equals(v)) return q;
        }
        return DEFAULT_QUALITY;
    }

    public static void quality(Context c, String v) {
        String q = v == null ? "" : v.trim().toLowerCase();
        for (String item : QUALITY_LEVELS) {
            if (item.equals(q)) {
                sp(c).edit().putString("quality", q).apply();
                return;
            }
        }
    }

    public static String qualityExt(Context c) {
        return "lossless".equals(quality(c)) ? ".flac" : ".mp3";
    }

    public static int qualityIndex(Context c) {
        String q = quality(c);
        for (int i = 0; i < QUALITY_LEVELS.length; i++) {
            if (QUALITY_LEVELS[i].equals(q)) return i;
        }
        return 1;
    }

    /** 本地保存标记按音质区分：MP3 三档文件名相同，不能共用同一个标记。 */
    private static String localKey(Context c, String key) {
        return quality(c) + "_" + safeKey(key);
    }

    public static boolean hasLocal(Context c, String key) {
        if (sp(c).getBoolean("local_" + localKey(c, key), false)) return true;
        // higher 兼容历史版本的保存标记
        return "higher".equals(quality(c))
                && sp(c).getBoolean("local_" + safeKey(key), false);
    }

    public static void markLocal(Context c, String key) {
        sp(c).edit().putBoolean("local_" + localKey(c, key), true).apply();
    }

    public static String localSongId(Context c, String key) {
        String v = sp(c).getString("local_song_id_" + safeKey(key), "");
        return v == null ? "" : v.trim();
    }

    public static void localSongId(Context c, String key, String id) {
        sp(c).edit().putString("local_song_id_" + safeKey(key), id == null ? "" : id.trim()).apply();
    }

    public static void savePlayback(Context c, List<Song> queue, int index, int positionMs) {
        savePlayback(c, queue, index, positionMs, queueTitle(c));
    }

    public static void savePlayback(Context c, List<Song> queue, int index, int positionMs, String title) {
        JSONArray arr = new JSONArray();
        if (queue != null) {
            // 保存完整播放队列（如「我的喜欢」700+ 首），避免重启后只剩前 100 首
            int n = Math.min(queue.size(), 2000);
            for (int i = 0; i < n; i++) {
                Song s = queue.get(i);
                if (s == null) continue;
                try {
                    JSONObject o = new JSONObject();
                    o.put("id", s.id == null ? "" : s.id);
                    o.put("name", s.name == null ? "" : s.name);
                    o.put("artist", s.artist == null ? "" : s.artist);
                    if (s.isLocal()) o.put("localUri", s.localUri);
                    arr.put(o);
                } catch (Exception ignored) {}
            }
        }
        sp(c).edit()
                .putString(KEY_QUEUE, arr.toString())
                .putInt(KEY_INDEX, Math.max(0, index))
                .putInt(KEY_POSITION, Math.max(0, positionMs))
                .putString(KEY_QUEUE_TITLE, title == null ? "" : title)
                .apply();
    }

    public static String queueTitle(Context c) {
        String v = sp(c).getString(KEY_QUEUE_TITLE, "");
        return v == null ? "" : v;
    }

    public static void queueTitle(Context c, String v) {
        sp(c).edit().putString(KEY_QUEUE_TITLE, v == null ? "" : v).apply();
    }

    public static List<Song> loadQueue(Context c) {
        List<Song> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(sp(c).getString(KEY_QUEUE, "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null) out.add(new Song(o.optString("id"), o.optString("name"),
                        o.optString("artist"), o.optString("localUri", "")));
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static int playbackIndex(Context c) {
        return Math.max(0, sp(c).getInt(KEY_INDEX, 0));
    }

    public static int playbackPosition(Context c) {
        return Math.max(0, sp(c).getInt(KEY_POSITION, 0));
    }

    public static String eqPreset(Context c) {
        String v = sp(c).getString(KEY_EQ, DEFAULT_EQ);
        return v == null || !EqPresets.exists(v) ? DEFAULT_EQ : v;
    }

    public static void eqPreset(Context c, String v) {
        sp(c).edit().putString(KEY_EQ, v == null || !EqPresets.exists(v) ? "关闭" : v).apply();
    }

    public static int playMode(Context c) {
        int v = sp(c).getInt(KEY_PLAY_MODE, MODE_ORDER);
        return (v >= MODE_ORDER && v <= MODE_SHUFFLE) ? v : MODE_ORDER;
    }

    public static void playMode(Context c, int mode) {
        int v = (mode >= MODE_ORDER && mode <= MODE_SHUFFLE) ? mode : MODE_ORDER;
        sp(c).edit().putInt(KEY_PLAY_MODE, v).apply();
    }

    public static boolean sleepEnabled(Context c) {
        return sp(c).getBoolean(KEY_SLEEP_ENABLED, false);
    }

    public static void sleepEnabled(Context c, boolean v) {
        sp(c).edit().putBoolean(KEY_SLEEP_ENABLED, v).apply();
    }

    public static int sleepMinutes(Context c) {
        int v = sp(c).getInt(KEY_SLEEP_MINUTES, 30);
        return (v >= 1 && v <= 180) ? v : 30;
    }

    public static void sleepMinutes(Context c, int minutes) {
        int v = Math.max(1, Math.min(180, minutes));
        sp(c).edit().putInt(KEY_SLEEP_MINUTES, v).apply();
    }

    public static long sleepDeadline(Context c) {
        return sp(c).getLong(KEY_SLEEP_DEADLINE, 0L);
    }

    public static void sleepDeadline(Context c, long deadlineMs) {
        sp(c).edit().putLong(KEY_SLEEP_DEADLINE, Math.max(0L, deadlineMs)).apply();
    }

    private static String safeKey(String key) {
        return key == null ? "" : key.replaceAll("[^A-Za-z0-9_\\-]", "_");
    }
}

package com.navimusic;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 手机端本地优先资源：按音质分目录的已下载音频索引 + 歌词/封面缓存。 */
public final class LocalMusic {
    private static final String DIR = "Music/NaviMusic";

    private LocalMusic() {}

    /** API 22 兼容的文件读取：File.toPath()/Files.readAllBytes 需要 API 26。 */
    private static byte[] readAllBytes(File f) throws Exception {
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /** 当前音质在手机存储中的相对目录：Music/NaviMusic/<quality>。 */
    public static String mediaStoreRelativePath(Context c) {
        return DIR + "/" + Prefs.quality(c);
    }

    public static String audioMime(Context c) {
        return ".flac".equals(Prefs.qualityExt(c)) ? "audio/flac" : "audio/mpeg";
    }

    /** 仅当前所选档位的本地歌曲，用于在线播放时按文件名优先命中本地缓存。 */
    public static List<Song> load(Context c) {
        return load(c, Prefs.qualityIndex(c), false);
    }

    /** 不低于所选档位的全部本地歌曲（如选「较高」则较高/极高/无损都播），供离线与本地音乐入口使用。 */
    public static List<Song> loadAtLeast(Context c) {
        return load(c, Prefs.qualityIndex(c), true);
    }

    private static List<Song> load(Context c, int minQuality, boolean atLeast) {
        List<Song> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (Build.VERSION.SDK_INT >= 29) {
            try (Cursor cur = c.getContentResolver().query(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    new String[]{
                            MediaStore.Audio.Media._ID,
                            MediaStore.Audio.Media.DISPLAY_NAME,
                            MediaStore.Audio.Media.RELATIVE_PATH
                    },
                    MediaStore.Audio.Media.IS_MUSIC + "=1", null,
                    MediaStore.Audio.Media.DATE_ADDED + " DESC")) {
                if (cur != null) {
                    while (cur.moveToNext()) {
                        String name = cur.getString(1);
                        String rel = cur.getString(2);
                        if (rel == null) continue;
                        int q = dirQuality(rel, name);
                        if (q < 0 || (atLeast ? q < minQuality : q != minQuality)) continue;
                        if (!seen.add(name)) continue;
                        long id = cur.getLong(0);
                        Uri uri = Uri.withAppendedPath(
                                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, String.valueOf(id));
                        out.add(fromFile(name, uri.toString()));
                    }
                }
            } catch (Exception e) {
                Api.log("local media query failed: " + e.getMessage());
            }
        }
        if (out.isEmpty()) {
            try {
                File root = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_MUSIC), "NaviMusic");
                int start = atLeast ? minQuality : Prefs.qualityIndex(c);
                for (int i = start; i < Prefs.QUALITY_LEVELS.length; i++) {
                    String level = Prefs.QUALITY_LEVELS[i];
                    String ext = "lossless".equals(level) ? ".flac" : ".mp3";
                    File qDir = new File(root, level);
                    File[] files = qDir.listFiles();
                    if (files != null) {
                        for (File f : files) {
                            if (f.isFile() && f.getName().toLowerCase().endsWith(ext)
                                    && seen.add(f.getName())) {
                                out.add(fromFile(f.getName(), Uri.fromFile(f).toString()));
                            }
                        }
                    }
                }
                // higher 兼容旧根目录 MP3，避免升级后重复下载历史缓存
                if (start <= 1) {
                    File[] legacy = root.listFiles();
                    if (legacy != null) {
                        for (File f : legacy) {
                            if (f.isFile() && f.getName().toLowerCase().endsWith(".mp3")
                                    && seen.add(f.getName())) {
                                out.add(fromFile(f.getName(), Uri.fromFile(f).toString()));
                            }
                        }
                    }
                }
            } catch (Exception e) {
                Api.log("local dir scan failed: " + e.getMessage());
            }
        }
        return out;
    }

    /** 返回文件所属档位下标；不匹配返回 -1。旧根目录 MP3 归为 higher。 */
    private static int dirQuality(String rel, String name) {
        if (name == null) return -1;
        String r = rel.replace('\\', '/');
        for (int i = 0; i < Prefs.QUALITY_LEVELS.length; i++) {
            String level = Prefs.QUALITY_LEVELS[i];
            String sub = DIR + "/" + level;
            if (r.equals(sub) || r.startsWith(sub + "/")) {
                String ext = "lossless".equals(level) ? ".flac" : ".mp3";
                return name.toLowerCase().endsWith(ext) ? i : -1;
            }
        }
        if ((r.equals(DIR) || r.startsWith(DIR + "/")) && name.toLowerCase().endsWith(".mp3")) {
            return 1;
        }
        return -1;
    }

    /** 返回「歌曲名 - 作者.mp3 文件名 → content:// Uri」映射，用于按歌名优先命中本地音频。 */
    public static Map<String, String> index(Context c) {
        Map<String, String> out = new HashMap<>();
        for (Song s : load(c)) {
            if (s.id.startsWith("local:")) out.put(s.id.substring(6), s.localUri);
        }
        return out;
    }

    public static String readLyrics(Context c, Song s) {
        File f = new File(cacheDir(c, "lyrics"), key(s) + ".lrc");
        try {
            return new String(readAllBytes(f), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    public static void saveLyrics(Context c, Song s, String text) {
        if (text == null || text.trim().isEmpty()) return;
        File dir = cacheDir(c, "lyrics");
        File f = new File(dir, key(s) + ".lrc");
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Api.log("save lyrics failed: " + e.getMessage());
        }
    }

    public static byte[] readCover(Context c, Song s) {
        File f = new File(cacheDir(c, "covers"), key(s) + ".jpg");
        try {
            byte[] data = readAllBytes(f);
            return data.length >= 100 ? data : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static void saveCover(Context c, Song s, byte[] data) {
        if (data == null || data.length < 100) return;
        File dir = cacheDir(c, "covers");
        File f = new File(dir, key(s) + ".jpg");
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write(data);
        } catch (Exception e) {
            Api.log("save cover failed: " + e.getMessage());
        }
    }

    /** 头尾裁剪元数据（毫秒）：{startMs, endMs}，不存在返回 null。 */
    public static int[] readTrim(Context c, Song s) {
        File f = new File(cacheDir(c, "trim"), key(s) + "_" + Prefs.quality(c) + ".txt");
        try {
            String[] p = new String(readAllBytes(f), StandardCharsets.UTF_8)
                    .trim().split(",");
            if (p.length == 2) {
                int a = Integer.parseInt(p[0]);
                int b = Integer.parseInt(p[1]);
                if (a >= 0 && b > a) return new int[]{a, b};
            }
        } catch (Exception ignored) {}
        return null;
    }

    public static void saveTrim(Context c, Song s, int startMs, int endMs) {
        if (startMs < 0 || endMs <= startMs) return;
        File dir = cacheDir(c, "trim");
        File f = new File(dir, key(s) + "_" + Prefs.quality(c) + ".txt");
        try (FileOutputStream out = new FileOutputStream(f)) {
            out.write((startMs + "," + endMs).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Api.log("save trim failed: " + e.getMessage());
        }
    }

    /** 纯本地歌曲通过 /car/search 反查网易云数字 ID，并缓存映射供离线复用。 */
    public static String resolveSongId(Context c, Song s) {
        if (s == null || s.id.isEmpty()) return "";
        if (!s.id.startsWith("local:")) return s.id;
        String key = key(s);
        String cached = Prefs.localSongId(c, key);
        if (!cached.isEmpty()) return cached;
        String[] queries = {s.name, s.artist + " " + s.name};
        for (String kw : queries) {
            if (kw.trim().isEmpty()) continue;
            try {
                Map<String, String> p = new HashMap<>();
                p.put("keywords", kw);
                p.put("size", "50");
                JSONObject o = Api.getJson(c, "car/search", p);
                JSONArray arr = Api.array(o, "items");
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    String name = item.optString("name", "");
                    String artist = item.optString("artist", "");
                    if (!norm(name).equals(norm(s.name))) continue;
                    if (artistMatch(artist, s.artist)) {
                        String id = item.optString("id", "");
                        if (!id.isEmpty()) {
                            Prefs.localSongId(c, key, id);
                            return id;
                        }
                    }
                }
            } catch (Exception e) {
                Api.log("resolve local song id failed: " + e.getMessage());
            }
        }
        Api.log("resolve local song id no match: " + s.artist + " - " + s.name);
        return "";
    }

    private static String norm(String v) {
        if (v == null) return "";
        return v.trim().replaceAll("\\s+", " ").replaceAll("[.。]+$", "").toLowerCase();
    }

    private static boolean artistMatch(String a, String b) {
        String na = norm(a);
        String nb = norm(b);
        if (na.isEmpty() || nb.isEmpty()) return false;
        if (na.equals(nb)) return true;
        if (na.startsWith(nb + " / ") || nb.startsWith(na + " / ")) return true;
        String[] parts = na.split(" / ");
        for (String part : parts) {
            if (norm(part).equals(nb)) return true;
        }
        return false;
    }

    private static File cacheDir(Context c, String name) {
        File dir = new File(c.getFilesDir(), name);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private static String key(Song s) {
        String raw = s == null ? "" : s.id;
        if (raw.startsWith("local:")) raw = raw.substring(6);
        String safe = raw.replaceAll("[^A-Za-z0-9_\\-]", "_");
        return safe.isEmpty() ? "unknown" : safe;
    }

    /** 解析「歌曲名 - 作者.mp3」，兼容无分隔符或旧格式文件名。 */
    private static Song fromFile(String fileName, String uri) {
        String base = fileName.length() > 4 ? fileName.substring(0, fileName.length() - 4) : fileName;
        int sep = base.lastIndexOf(" - ");
        String name;
        String artist;
        if (sep > 0) {
            name = base.substring(0, sep).trim();
            artist = base.substring(sep + 3).trim();
        } else {
            int dash = base.indexOf('-');
            artist = dash > 0 ? base.substring(0, dash).trim() : "未知歌手";
            name = dash > 0 ? base.substring(dash + 1).trim() : base.trim();
        }
        if (artist.isEmpty()) artist = "未知歌手";
        if (name.isEmpty()) name = "未知歌曲";
        return new Song("local:" + fileName, name, artist, uri);
    }
}

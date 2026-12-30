package com.navimusic;

import org.json.JSONArray;
import org.json.JSONObject;

public class Song {
    public String id;
    public String name;
    public String artist;
    public String localUri;

    public Song(String id, String name, String artist) {
        this(id, name, artist, "");
    }

    public Song(String id, String name, String artist, String localUri) {
        this.id = id;
        this.name = name;
        this.artist = artist;
        this.localUri = localUri == null ? "" : localUri;
    }

    public boolean isLocal() {
        return !localUri.isEmpty();
    }

    public static Song fromJson(JSONObject o) {
        try {
            String id = o.optString("id", "");
            String name = o.optString("name", o.optString("title", "未知歌曲"));
            String artist = "未知歌手";
            JSONArray ar = o.optJSONArray("ar");
            if (ar == null) ar = o.optJSONArray("artists");
            if (ar != null && ar.length() > 0) {
                JSONObject a = ar.optJSONObject(0);
                if (a != null) artist = a.optString("name", artist);
            } else if (o.has("artist")) {
                Object obj = o.opt("artist");
                if (obj instanceof String) artist = (String) obj;
                else if (obj instanceof JSONObject) artist = ((JSONObject) obj).optString("name", artist);
            }
            return new Song(id, name, artist, o.optString("localUri", ""));
        } catch (Exception e) {
            return new Song("", "未知歌曲", "未知歌手");
        }
    }

    public String display() {
        return artist + " - " + name;
    }

    /** 新命名规则：歌曲名 - 作者（不含扩展名），两端保持一致。 */
    public String safeBaseName() {
        String a = clean(artist, "未知歌手");
        String n = clean(name, "未知歌曲");
        return n + " - " + a;
    }

    /** 默认 MP3 文件名，兼容历史调用。 */
    public String safeFileName() {
        return safeBaseName() + ".mp3";
    }

    private static String clean(String s, String fallback) {
        if (s == null) return fallback;
        s = s.replaceAll("[\\\\/:*?\"<>|\\x00-\\x1f]", "_").trim();
        s = s.replaceAll("\\s+", " ").replaceAll("\\.+$", "");
        while (s.startsWith(".")) s = s.substring(1);
        if (s.length() > 60) s = s.substring(0, 60);
        return s.isEmpty() ? fallback : s;
    }
}

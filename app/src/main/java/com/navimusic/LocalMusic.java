package com.navimusic;

import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** 读取手机端「Music/NaviMusic/」下已经下载的 MP3，用于服务器断连时穿插播放。 */
public final class LocalMusic {
    private static final String DIR = "Music/NaviMusic";

    private LocalMusic() {}

    public static List<Song> load(Context c) {
        List<Song> out = new ArrayList<>();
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
                        if (name == null || !name.toLowerCase().endsWith(".mp3")) continue;
                        if (rel == null || !isOurDir(rel)) continue;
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
                File dir = new File(Environment.getExternalStoragePublicDirectory(
                        Environment.DIRECTORY_MUSIC), "NaviMusic");
                File[] files = dir.listFiles();
                if (files != null) {
                    for (File f : files) {
                        if (f.isFile() && f.getName().toLowerCase().endsWith(".mp3")) {
                            out.add(fromFile(f.getName(), Uri.fromFile(f).toString()));
                        }
                    }
                }
            } catch (Exception e) {
                Api.log("local dir scan failed: " + e.getMessage());
            }
        }
        return out;
    }

    private static boolean isOurDir(String rel) {
        String r = rel.replace('\\', '/');
        return r.equals(DIR) || r.startsWith(DIR + "/");
    }

    private static Song fromFile(String fileName, String uri) {
        String base = fileName.length() > 4 ? fileName.substring(0, fileName.length() - 4) : fileName;
        int dash = base.indexOf('-');
        String artist = dash > 0 ? base.substring(0, dash).trim() : "未知歌手";
        String name = dash > 0 ? base.substring(dash + 1).trim() : base.trim();
        if (artist.isEmpty()) artist = "未知歌手";
        if (name.isEmpty()) name = "未知歌曲";
        return new Song("local:" + fileName, name, artist, uri);
    }
}

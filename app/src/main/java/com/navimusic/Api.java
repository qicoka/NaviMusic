package com.navimusic;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public final class Api {
    private static final String TAG = "Api";
    private static OkHttpClient client;

    private Api() {}

    private static synchronized OkHttpClient client(final Context c) {
        if (client == null) {
            client = new OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    .addInterceptor(chain -> {
                        Request orig = chain.request();
                        String token = Prefs.token(c);
                        Request.Builder b = orig.newBuilder();
                        if (!token.isEmpty()) b.header("X-Player-Token", token);
                        return chain.proceed(b.build());
                    })
                    .build();
        }
        return client;
    }

    public static OkHttpClient clientForSave(Context c) {
        return client(c);
    }

    public static String url(Context c, String path) {
        String base = Prefs.baseUrl(c);
        if (!base.endsWith("/")) base += "/";
        if (path.startsWith("/")) path = path.substring(1);
        return base + path;
    }

    public static JSONObject getJson(Context c, String path, Map<String, String> params) throws Exception {
        StringBuilder sb = new StringBuilder(url(c, path));
        sb.append(sb.indexOf("?") >= 0 ? "&" : "?").append("timestamp=").append(System.currentTimeMillis());
        if (params != null) {
            for (Map.Entry<String, String> e : params.entrySet()) {
                if (e.getValue() != null) {
                    sb.append("&").append(e.getKey()).append("=")
                            .append(java.net.URLEncoder.encode(e.getValue(), "UTF-8"));
                }
            }
        }
        Request req = new Request.Builder().url(sb.toString()).get().build();
        try (Response resp = client(c).newCall(req).execute()) {
            ResponseBody body = resp.body();
            String text = body == null ? "" : body.string();
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code() + ": " + text);
            }
            return new JSONObject(text);
        }
    }

    public static String string(JSONObject o, String path) {
        if (o == null) return "";
        String[] parts = path.split("\\.");
        Object cur = o;
        for (String p : parts) {
            if (cur instanceof JSONObject) cur = ((JSONObject) cur).opt(p);
            else return "";
        }
        return cur == null ? "" : String.valueOf(cur);
    }

    public static JSONArray array(JSONObject o, String path) {
        if (o == null) return new JSONArray();
        String[] parts = path.split("\\.");
        Object cur = o;
        for (String p : parts) {
            if (cur instanceof JSONObject) cur = ((JSONObject) cur).opt(p);
            else return new JSONArray();
        }
        return cur instanceof JSONArray ? (JSONArray) cur : new JSONArray();
    }

    public static List<Song> songs(JSONArray arr) {
        List<Song> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null) out.add(Song.fromJson(o));
        }
        return out;
    }

    public static void log(String msg) {
        Log.d(TAG, msg);
    }
}

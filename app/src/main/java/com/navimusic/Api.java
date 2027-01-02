package com.navimusic;

import android.content.Context;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public final class Api {
    private static final String TAG = "Api";
    private static final Object DNS_LOCK = new Object();
    private static final Object REFRESH_LOCK = new Object();
    private static final long DNS_REFRESH_MS = 60_000L;
    private static final String DOH_URL = "https://dns.alidns.com/resolve";
    private static final OkHttpClient DOH_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build();
    private static String dnsHost = "";
    private static String dnsIp = "";
    private static long dnsAt = 0L;
    private static OkHttpClient client;
    private static final OkHttpClient PROBE_CLIENT = new OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build();

    private Api() {}

    /** 仅对明文 HTTP 域名做 IP 缓存；IP 字面量、localhost 与 HTTPS 原样返回。 */
    private static String domainHost(String base) {
        try {
            URI u = new URI(base);
            if (!"http".equalsIgnoreCase(u.getScheme())) return "";
            String h = u.getHost();
            if (h == null || h.isEmpty() || "localhost".equalsIgnoreCase(h)) return "";
            if (h.matches("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+") || h.contains(":")) return "";
            return h;
        } catch (Exception e) {
            return "";
        }
    }

    /** 阿里 DoH 直取最新 A 记录，绕开手机系统 DNS 缓存；与网页版 /web 的解析源保持一致。 */
    private static String resolveDoH(String host) {
        try {
            Request req = new Request.Builder()
                    .url(DOH_URL + "?name=" + host + "&type=A")
                    .header("Cache-Control", "no-cache")
                    .get().build();
            try (Response resp = DOH_CLIENT.newCall(req).execute()) {
                if (!resp.isSuccessful() || resp.body() == null) return "";
                JSONObject d = new JSONObject(resp.body().string());
                JSONArray ans = d.optJSONArray("Answer");
                if (ans == null) return "";
                for (int i = 0; i < ans.length(); i++) {
                    JSONObject a = ans.optJSONObject(i);
                    if (a == null || a.optInt("type") != 1) continue;
                    String data = a.optString("data", "");
                    if (data.matches("[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+")) return data;
                }
            }
        } catch (Exception e) {
            Api.log("dns doh failed: " + host + " · " + e.getMessage());
        }
        return "";
    }

    private static String resolveHost(String host) {
        String ip = resolveDoH(host);
        if (!ip.isEmpty()) return ip;
        try {
            return InetAddress.getByName(host).getHostAddress();
        } catch (Exception e) {
            Api.log("dns resolve failed: " + host + " · " + e.getMessage());
            return "";
        }
    }

    private static String replaceHost(String base, String host, String ip) {
        return base.replaceFirst("(?i)://" + Pattern.quote(host), "://" + ip);
    }

    /** 返回把域名替换为缓存 IP 的 baseUrl；首次解析后复用 IP，动态域名定期后台刷新。 */
    public static String resolvedBaseUrl(Context c) {
        String base = Prefs.baseUrl(c);
        if (base == null) return "";
        base = base.trim();
        if (!base.endsWith("/")) base += "/";
        final String host = domainHost(base);
        if (host.isEmpty()) return base;
        String ip;
        boolean needResolve;
        long age;
        synchronized (DNS_LOCK) {
            if (!host.equals(dnsHost)) {
                dnsHost = host;
                dnsIp = "";
                dnsAt = 0L;
            }
            ip = dnsIp;
            age = System.currentTimeMillis() - dnsAt;
            needResolve = ip.isEmpty();
        }
        if (needResolve) {
            String fresh = resolveHost(host);
            synchronized (DNS_LOCK) {
                if (host.equals(dnsHost) && dnsIp.isEmpty() && !fresh.isEmpty()) {
                    dnsIp = fresh;
                    dnsAt = System.currentTimeMillis();
                }
                ip = dnsIp;
            }
            if (!ip.isEmpty()) Api.log("dns cached: " + host + " -> " + ip);
        } else if (age >= DNS_REFRESH_MS) {
            new Thread(() -> refreshHost(c, null), "dns-refresh").start();
        }
        return ip.isEmpty() ? base : replaceHost(base, host, ip);
    }

    public static String currentIp() {
        synchronized (DNS_LOCK) { return dnsIp; }
    }

    /** 连接目标 IP 异常时经 DoH 立即重新解析域名；并发调用合并为一次刷新，避免旧结果覆盖新 IP。 */
    public static boolean refreshHost(Context c, Throwable e) {
        String base = Prefs.baseUrl(c);
        final String host = domainHost(base == null ? "" : base.trim());
        if (host.isEmpty()) return false;
        synchronized (REFRESH_LOCK) {
            String before = currentIp();
            String fresh = resolveHost(host);
            synchronized (DNS_LOCK) {
                if (host.equals(dnsHost) || dnsHost.isEmpty()) {
                    dnsHost = host;
                    dnsIp = fresh;
                    dnsAt = fresh.isEmpty() ? 0L : System.currentTimeMillis();
                }
            }
            boolean changed = !fresh.isEmpty() && !fresh.equals(before);
            Api.log("dns refresh " + host + " -> " + (fresh.isEmpty() ? "failed" : fresh)
                    + (changed ? " · ip changed" : "")
                    + (e == null ? "" : " · " + e.getMessage()));
            return !fresh.isEmpty();
        }
    }

    private static synchronized OkHttpClient client(final Context c) {
        if (client == null) {
            client = new OkHttpClient.Builder()
                    .connectTimeout(10, TimeUnit.SECONDS)
                    .readTimeout(20, TimeUnit.SECONDS)
                    // 单次请求（含音频 HEAD 预检）超过 15 秒视为 PC Agent 超时，触发本地播放
                    .callTimeout(15, TimeUnit.SECONDS)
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

    /** 轻量探测 PC Agent 是否恢复；超时 timeoutMs 毫秒返回 false，失败时刷新一次域名 IP 重试。 */
    public static boolean reachable(Context c, long timeoutMs) {
        String token = Prefs.token(c);
        for (int attempt = 0; attempt < 2; attempt++) {
            Exception last = null;
            try {
                String target = url(c, "car/status") + "?timestamp=" + System.currentTimeMillis();
                Request.Builder b = new Request.Builder().url(target).get();
                if (!token.isEmpty()) b.header("X-Player-Token", token);
                okhttp3.Call call = PROBE_CLIENT.newCall(b.build());
                call.timeout().timeout(timeoutMs, TimeUnit.MILLISECONDS);
                try (Response resp = call.execute()) {
                    if (resp.isSuccessful()) return true;
                }
            } catch (Exception e) {
                last = e;
            }
            if (attempt == 0 && refreshHost(c, last)) continue;
            break;
        }
        return false;
    }

    public static String url(Context c, String path) {
        String base = resolvedBaseUrl(c);
        if (!base.endsWith("/")) base += "/";
        if (path.startsWith("/")) path = path.substring(1);
        return base + path;
    }

    private static String jsonUrl(Context c, String path, Map<String, String> params) throws Exception {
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
        return sb.toString();
    }

    private static JSONObject getJsonOnce(Context c, String target) throws Exception {
        Request req = new Request.Builder().url(target).get().build();
        try (Response resp = client(c).newCall(req).execute()) {
            ResponseBody body = resp.body();
            String text = body == null ? "" : body.string();
            if (!resp.isSuccessful()) {
                throw new IOException("HTTP " + resp.code() + ": " + text);
            }
            return new JSONObject(text);
        }
    }

    public static JSONObject getJson(Context c, String path, Map<String, String> params) throws Exception {
        String target = jsonUrl(c, path, params);
        try {
            return getJsonOnce(c, target);
        } catch (Exception e) {
            String msg = e.getMessage();
            if (e instanceof IOException && msg != null && msg.startsWith("HTTP ")) throw e;
            if (refreshHost(c, e)) {
                return getJsonOnce(c, jsonUrl(c, path, params));
            }
            throw e;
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

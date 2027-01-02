package com.navimusic;

import android.content.Intent;
import android.os.Bundle;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

public class CategoryActivity extends android.app.Activity {
    private final List<JSONObject> playlists = new ArrayList<>();
    private final List<JSONObject> myPlaylists = new ArrayList<>();
    private final List<String> labels = new ArrayList<>();
    private int page = 1;
    private int pages = 5;
    private ListView list;
    private TextView pageText;
    private ArrayAdapter<String> adapter;
    private Button btnDailyRecommend;
    private Button btnIntelligence;
    private Button btnLocalMusic;
    private Button btnMyLiked;
    private Button btnSubscribed;
    private Button btnCreated;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_category);
        SystemBars.apply(this);
        list = findViewById(R.id.grid);
        pageText = findViewById(R.id.pageText);
        btnDailyRecommend = findViewById(R.id.btnDailyRecommend);
        btnIntelligence = findViewById(R.id.btnIntelligence);
        btnLocalMusic = findViewById(R.id.btnLocalMusic);
        btnMyLiked = findViewById(R.id.btnMyLiked);
        btnSubscribed = findViewById(R.id.btnSubscribed);
        btnCreated = findViewById(R.id.btnCreated);
        adapter = new ArrayAdapter<>(this, R.layout.item_text, R.id.itemText, labels);
        list.setAdapter(adapter);

        list.setOnItemClickListener((parent, view, position, id) -> {
            JSONObject pl = playlists.get(position);
            openPlaylist(pl.optString("id"), pl.optString("name"));
        });

        btnDailyRecommend.setOnClickListener(v -> openRecommend("daily_recommend", "每日推荐"));
        btnIntelligence.setOnClickListener(v -> openRecommend("intelligence", "心动模式"));
        btnLocalMusic.setOnClickListener(v -> openRecommend("local", "本地音乐"));
        btnMyLiked.setOnClickListener(v -> openSavedEntry("我的喜欢"));
        btnSubscribed.setOnClickListener(v -> openMyGroup("subscribed", "我收藏的歌单"));
        btnCreated.setOnClickListener(v -> openMyGroup("created", "我创建的歌单"));

        Button refreshBtn = findViewById(R.id.refreshBtn);
        refreshBtn.setOnClickListener(v -> {
            refreshBtn.setEnabled(false);
            refreshBtn.setText("刷新中…");
            loadMyPlaylists(true, () -> load(true, () -> {
                refreshBtn.setEnabled(true);
                refreshBtn.setText("刷新");
                Toast.makeText(this, "已刷新歌单（绕过 PC 缓存）", Toast.LENGTH_SHORT).show();
            }));
        });

        findViewById(R.id.prevPage).setOnClickListener(v -> { if (page > 1) { page--; load(false, null); } });
        findViewById(R.id.nextPage).setOnClickListener(v -> { if (page < pages) { page++; load(false, null); } });
        loadMyPlaylists(false, null);
        load(false, null);
    }

    private void openPlaylist(String id, String name) {
        Intent i = new Intent(this, ListActivity.class);
        i.putExtra("mode", "songs");
        i.putExtra("playlistId", id);
        i.putExtra("title", name);
        startActivity(i);
    }

    private void openRecommend(String mode, String title) {
        Intent i = new Intent(this, ListActivity.class);
        i.putExtra("mode", mode);
        i.putExtra("title", title);
        startActivity(i);
    }

    private void openMyGroup(String group, String title) {
        Intent i = new Intent(this, ListActivity.class);
        i.putExtra("mode", "my_playlists");
        i.putExtra("group", group);
        i.putExtra("title", title);
        startActivity(i);
    }

    private void openSavedEntry(String name) {
        for (JSONObject pl : myPlaylists) {
            if (name.equals(pl.optString("name"))) {
                openPlaylist(pl.optString("id"), pl.optString("name"));
                return;
            }
        }
        if ("我的喜欢".equals(name) && !likedId.isEmpty()) {
            String likedName = "";
            for (JSONObject pl : myPlaylists) {
                if (pl.optBoolean("isLiked")) {
                    likedName = pl.optString("name");
                    break;
                }
            }
            openPlaylist(likedId, likedName.isEmpty() ? "我喜欢的音乐" : likedName);
            return;
        }
        Intent i = new Intent(this, ListActivity.class);
        i.putExtra("mode", "favorites");
        i.putExtra("title", name);
        startActivity(i);
    }

    private String likedId = "";
    private int likedTracks = 0;

    private void loadMyPlaylists(boolean force, Runnable onDone) {
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                Map<String, String> p = new HashMap<>();
                p.put("group", "all");
                p.put("size", "100");
                p.put("force", force ? "1" : "0");
                JSONObject o = Api.getJson(this, "car/my_playlists", p);
                JSONArray arr = Api.array(o, "items");
                List<JSONObject> items = new ArrayList<>();
                String likeId = o.optString("likedId", "");
                int likeCount = 0;
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject pl = arr.optJSONObject(i);
                    if (pl == null) continue;
                    items.add(pl);
                    if (pl.optBoolean("isLiked")) {
                        likeCount = pl.optInt("trackCount", 0);
                    }
                }
                JSONObject counts = o.optJSONObject("counts");
                final int createdCount = counts == null ? 0 : counts.optInt("created", 0);
                final int subscribedCount = counts == null ? 0 : counts.optInt("subscribed", 0);
                final String likeIdFinal = likeId;
                final int likeCountFinal = likeCount;
                runOnUiThread(() -> {
                    myPlaylists.clear();
                    myPlaylists.addAll(items);
                    likedId = likeIdFinal;
                    likedTracks = likeCountFinal;
                    btnMyLiked.setText("我的喜欢"
                            + (likedTracks > 0 ? "（" + likedTracks + "）" : ""));
                    btnSubscribed.setText("我收藏的歌单（" + subscribedCount + "）");
                    btnCreated.setText("我创建的歌单（" + createdCount + "）");
                    if (onDone != null) onDone.run();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    Toast.makeText(this, "加载我的歌单失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    if (onDone != null) onDone.run();
                });
            }
        });
    }

    private static String countText(long n) {
        if (n >= 100000000L) return String.format("%.1f亿", n / 100000000.0);
        if (n >= 10000L) return String.format("%.1f万", n / 10000.0);
        return String.valueOf(n);
    }

    private void load(boolean force, Runnable onDone) {
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                Map<String, String> p = new HashMap<>();
                p.put("page", String.valueOf(page));
                p.put("size", "20");
                p.put("force", force ? "1" : "0");
                JSONObject o = Api.getJson(this, "car/hot_playlists", p);
                JSONArray arr = Api.array(o, "items");
                List<JSONObject> items = new ArrayList<>();
                List<String> texts = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject pl = arr.optJSONObject(i);
                    if (pl == null) continue;
                    items.add(pl);
                    texts.add(String.format("%02d.  %s  (点播 %s)",
                            (page - 1) * 20 + i + 1,
                            pl.optString("name"),
                            countText(pl.optLong("playCount"))));
                }
                int total = o.optInt("total", items.size());
                int size = Math.max(1, o.optInt("size", 20));
                int totalPages = Math.max(1, (total + size - 1) / size);
                runOnUiThread(() -> {
                    playlists.clear();
                    playlists.addAll(items);
                    labels.clear();
                    labels.addAll(texts);
                    pages = totalPages;
                    pageText.setText(page + " / " + pages);
                    adapter.notifyDataSetChanged();
                    if (onDone != null) onDone.run();
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    Toast.makeText(this, "加载歌单失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    if (onDone != null) onDone.run();
                });
            }
        });
    }
}

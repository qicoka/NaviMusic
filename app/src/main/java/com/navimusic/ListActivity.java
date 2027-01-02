package com.navimusic;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;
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

public class ListActivity extends android.app.Activity {
    private String mode = "top100";
    private String cat = "全部";
    private String group = "all";
    private String playlistId = "";
    private int page = 1;
    private int pages = 1;

    private final List<Song> songs = new ArrayList<>();
    private final List<JSONObject> playlists = new ArrayList<>();
    private final List<String> labels = new ArrayList<>();
    private ListView list;
    private TextView pageText;
    private ArrayAdapter<String> adapter;
    private Button playAllBtn;
    private Button refreshBtn;
    private boolean forceReload = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_list);
        SystemBars.apply(this);

        mode = getIntent().getStringExtra("mode");
        if (mode == null) mode = "top100";
        cat = getIntent().getStringExtra("cat");
        if (cat == null) cat = "全部";
        playlistId = getIntent().getStringExtra("playlistId");
        if (playlistId == null) playlistId = "";
        group = getIntent().getStringExtra("group");
        if (group == null) group = "all";
        String title = getIntent().getStringExtra("title");
        ((TextView) findViewById(R.id.titleText)).setText(title == null ? "曲库" : title);
        page = getIntent().getIntExtra("page", 1);

        boolean allSongs = "songs".equals(mode) || "daily_recommend".equals(mode)
                || "intelligence".equals(mode) || "local".equals(mode);
        playAllBtn = findViewById(R.id.playAllBtn);
        playAllBtn.setVisibility(allSongs ? View.VISIBLE : View.GONE);
        findViewById(R.id.pagerRow).setVisibility(allSongs ? View.GONE : View.VISIBLE);

        list = findViewById(R.id.list);
        pageText = findViewById(R.id.pageText);
        adapter = new ArrayAdapter<>(this, R.layout.item_text, R.id.itemText, labels);
        list.setAdapter(adapter);

        playAllBtn.setOnClickListener(v -> playQueue(new ArrayList<>(songs), 0));
        refreshBtn = findViewById(R.id.refreshBtn);
        refreshBtn.setOnClickListener(v -> {
            forceReload = true;
            refreshBtn.setEnabled(false);
            refreshBtn.setText("刷新中…");
            load();
        });

        list.setOnItemClickListener((parent, view, pos, id) -> {
            if ("playlists".equals(mode) || "my_playlists".equals(mode)) {
                JSONObject pl = playlists.get(pos);
                Intent i = new Intent(this, ListActivity.class);
                i.putExtra("mode", "songs");
                i.putExtra("playlistId", pl.optString("id"));
                i.putExtra("title", pl.optString("name"));
                i.putExtra("page", 1);
                startActivity(i);
            } else if (pos < songs.size()) {
                playQueue(new ArrayList<>(songs), pos);
            }
        });

        findViewById(R.id.prevPage).setOnClickListener(v -> { if (page > 1) { page--; load(); } });
        findViewById(R.id.nextPage).setOnClickListener(v -> { if (page < pages) { page++; load(); } });
        load();
    }

    private void playQueue(final List<Song> queue, final int pos) {
        if (queue.isEmpty()) {
            Toast.makeText(this, "该歌单暂无歌曲", Toast.LENGTH_SHORT).show();
            return;
        }
        PlaybackService.start(this);
        bindService(new Intent(this, PlaybackService.class), new ServiceConnection() {
            @Override public void onServiceConnected(ComponentName name, IBinder b) {
                String source = getIntent().getStringExtra("title");
                ((PlaybackService.LocalBinder) b).service().setQueue(queue, pos, source);
                unbindService(this);
                finish();
            }
            @Override public void onServiceDisconnected(ComponentName name) {}
        }, Context.BIND_AUTO_CREATE);
    }

    private void load() {
        final boolean force = forceReload;
        forceReload = false;
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                if ("local".equals(mode)) {
                    List<Song> found = LocalMusic.loadAtLeast(this);
                    List<String> newLabels = new ArrayList<>();
                    for (int i = 0; i < found.size(); i++) {
                        newLabels.add(String.format("%02d  %s", i + 1, found.get(i).display()));
                    }
                    runOnUiThread(() -> {
                        songs.clear(); songs.addAll(found);
                        playlists.clear();
                        labels.clear(); labels.addAll(newLabels);
                        pages = 1;
                        pageText.setText("1 / 1");
                        playAllBtn.setText("播放全部（" + songs.size() + " 首）");
                        adapter.notifyDataSetChanged();
                        if (songs.isEmpty()) {
                            Toast.makeText(this, "手机暂无已下载音乐", Toast.LENGTH_SHORT).show();
                        }
                        finishRefresh(force);
                    });
                    return;
                }
                Map<String, String> p = new HashMap<>();
                p.put("page", String.valueOf(page));
                p.put("size", "20");
                p.put("force", force ? "1" : "0");
                String path;
                switch (mode) {
                    case "favorites": path = "car/favorites"; break;
                    case "playlists":
                        path = "car/playlists";
                        p.put("cat", cat);
                        break;
                    case "my_playlists":
                        path = "car/my_playlists";
                        p.put("group", group);
                        break;
                    case "songs":
                        path = "car/playlist_songs";
                        p.put("id", playlistId);
                        break;
                    case "daily_recommend":
                        path = "car/daily_recommend";
                        break;
                    case "intelligence":
                        path = "car/intelligence_songs";
                        break;
                    default:
                        path = "car/top100";
                        break;
                }
                JSONObject o = Api.getJson(this, path, p);
                JSONArray arr = Api.array(o, "items");
                List<String> newLabels = new ArrayList<>();
                List<Song> newSongs = new ArrayList<>();
                List<JSONObject> newPlaylists = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    if ("playlists".equals(mode) || "my_playlists".equals(mode)) {
                        newPlaylists.add(item);
                        long subs = item.optLong("subscribedCount");
                        String extra = subs > 0
                                ? "收藏 " + subs / 10000 + "w"
                                : item.optInt("trackCount") + " 首";
                        newLabels.add((i + 1) + ".  " + item.optString("name") + "  (" + extra + ")");
                    } else {
                        Song s = Song.fromJson(item);
                        newSongs.add(s);
                        newLabels.add(String.format("%02d  %s", (page - 1) * 20 + i + 1, s.display()));
                    }
                }
                int total = o.optInt("total", arr.length());
                int size = Math.max(1, o.optInt("size", 20));
                int totalPages = Math.max(1, (total + size - 1) / size);
                runOnUiThread(() -> {
                    songs.clear(); songs.addAll(newSongs);
                    playlists.clear(); playlists.addAll(newPlaylists);
                    labels.clear(); labels.addAll(newLabels);
                    pages = Math.max(totalPages, o.optInt("pages", totalPages));
                    pageText.setText(page + " / " + pages);
                    playAllBtn.setText("播放全部（" + songs.size() + " 首）");
                    adapter.notifyDataSetChanged();
                    finishRefresh(force);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    Toast.makeText(this, "加载失败: " + e.getMessage(), Toast.LENGTH_SHORT).show();
                    finishRefresh(force);
                });
            }
        });
    }

    private void finishRefresh(boolean force) {
        if (!force || refreshBtn == null) return;
        refreshBtn.setEnabled(true);
        refreshBtn.setText("刷新");
        Toast.makeText(this, "已刷新列表（绕过 PC 缓存）", Toast.LENGTH_SHORT).show();
    }
}

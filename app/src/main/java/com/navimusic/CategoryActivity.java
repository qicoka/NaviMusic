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
    private final List<String> labels = new ArrayList<>();
    private int page = 1;
    private int pages = 5;
    private ListView list;
    private TextView pageText;
    private ArrayAdapter<String> adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_category);
        list = findViewById(R.id.grid);
        pageText = findViewById(R.id.pageText);
        adapter = new ArrayAdapter<>(this, R.layout.item_text, R.id.itemText, labels);
        list.setAdapter(adapter);

        list.setOnItemClickListener((parent, view, position, id) -> {
            JSONObject pl = playlists.get(position);
            Intent i = new Intent(this, ListActivity.class);
            i.putExtra("mode", "songs");
            i.putExtra("playlistId", pl.optString("id"));
            i.putExtra("title", pl.optString("name"));
            startActivity(i);
        });

        findViewById(R.id.prevPage).setOnClickListener(v -> { if (page > 1) { page--; load(); } });
        findViewById(R.id.nextPage).setOnClickListener(v -> { if (page < pages) { page++; load(); } });
        load();
    }

    private static String countText(long n) {
        if (n >= 100000000L) return String.format("%.1f亿", n / 100000000.0);
        if (n >= 10000L) return String.format("%.1f万", n / 10000.0);
        return String.valueOf(n);
    }

    private void load() {
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                Map<String, String> p = new HashMap<>();
                p.put("page", String.valueOf(page));
                p.put("size", "20");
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
                });
            } catch (Exception e) {
                runOnUiThread(() -> Toast.makeText(this, "加载歌单失败: " + e.getMessage(), Toast.LENGTH_SHORT).show());
            }
        });
    }
}

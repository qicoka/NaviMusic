package com.navimusic;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

public class QueueActivity extends android.app.Activity {
    private PlaybackService service;
    private boolean bound = false;
    private final List<String> labels = new ArrayList<>();
    private final List<Song> songs = new ArrayList<>();
    private ArrayAdapter<String> adapter;
    private ListView list;

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder b) {
            service = ((PlaybackService.LocalBinder) b).service();
            bound = true;
            render();
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_queue);
        list = findViewById(R.id.list);
        adapter = new ArrayAdapter<>(this, R.layout.item_text, R.id.itemText, labels);
        list.setAdapter(adapter);
        list.setOnItemClickListener((parent, view, pos, id) -> {
            if (service == null || pos >= songs.size()) return;
            service.playAt(pos);
            Toast.makeText(this, "正在播放：" + songs.get(pos).display(), Toast.LENGTH_SHORT).show();
            finish();
        });
        bindService(new Intent(this, PlaybackService.class), conn, Context.BIND_AUTO_CREATE);
    }

    private void render() {
        if (service == null) return;
        int cur = service.getIndex();
        List<Song> q = service.getQueue();
        songs.clear();
        songs.addAll(q);
        labels.clear();
        for (int i = 0; i < q.size(); i++) {
            Song s = q.get(i);
            labels.add(String.format("%s%02d  %s", i == cur ? "▶ " : "   ", i + 1, s.display()));
        }
        ((TextView) findViewById(R.id.titleText))
                .setText("当前播放列表（" + q.size() + " 首）");
        adapter.notifyDataSetChanged();
        if (cur >= 0 && cur < q.size()) list.setSelection(cur);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (bound && service != null) unbindService(conn);
    }
}

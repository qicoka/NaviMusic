package com.navimusic;

import android.Manifest;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.FrameLayout;

import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import okhttp3.Request;
import okhttp3.Response;

public class MainActivity extends android.app.Activity {
    private static final int REQ_PERMISSIONS = 1001;

    private PlaybackService service;
    private boolean bound = false;
    private final Handler ticker = new Handler();

    private TextView songTitle;
    private TextView songArtist;
    private TextView clockText;
    private TextView sleepCountdownText;
    private long lastClockMinute = -1;
    private long lastCountdownSec = -1;
    private boolean ringActive = false;
    private boolean playBtnPressed = false;
    private boolean longPressFired = false;
    private float playDownX = 0f;
    private float playDownY = 0f;
    private boolean suppressPlayClick = false;
    private final Runnable longPressActivate = this::onPlayLongPress;
    private ScrollView lyricScroll;
    private LinearLayout lyricBox;
    private DualProgressBar songProgress;
    private TextView remainingText;
    private final List<TextView> lyricRowViews = new ArrayList<>();
    private Lyrics currentLyrics = Lyrics.empty();
    private int currentLyricIndex = -1;
    private int lyricRowHeight = 0;
    private float lyricMainSp = 26f;
    private boolean lyricFollowing = true;
    private boolean lyricProgrammaticScroll = false;
    private long lastLyricTapMs = 0L;
    private int lastLyricTapIndex = -1;
    private final Runnable clearLyricProgrammatic = () -> lyricProgrammaticScroll = false;
    private final Runnable resumeLyricFollow = () -> {
        lyricFollowing = true;
        renderLyrics(service == null ? null : service.lyrics());
    };
    private int downloadPercent = 0;
    private View content;
    private ImageButton searchBtn;
    private ImageButton likeBtn;
    private ImageButton settingsBtn;
    private TextView qualityBadge;
    private ImageButton queueBtn;
    private ImageButton modeBtn;
    private ImageButton prevBtn;
    private FrameLayout playWrap;
    private RoundProgressView playProgress;
    private ImageButton playBtn;
    private ImageButton nextBtn;
    private View root;
    private ImageView coverBg;
    private View coverScrim;
    private Bitmap currentCover;
    private String coverSongId = "";
    private int coverGeneration = 0;
    private final ExecutorService coverIo = Executors.newSingleThreadExecutor();
    private int lastHeight = 0;

    private FrameLayout searchOverlay;
    private EditText searchInput;
    private ImageButton searchGoBtn;
    private ImageButton searchCloseBtn;
    private Button searchPlayAllBtn;
    private TextView searchHint;
    private View searchTabs;
    private Button tabSongs;
    private Button tabPlaylists;
    private ListView searchList;
    private ArrayAdapter<String> searchAdapter;
    private final List<String> searchLabels = new ArrayList<>();
    private final List<Song> searchSongs = new ArrayList<>();
    private ListView searchPlaylistList;
    private ArrayAdapter<String> searchPlaylistAdapter;
    private final List<String> searchPlaylistLabels = new ArrayList<>();
    private final List<JSONObject> searchPlaylists = new ArrayList<>();
    private int searchTab = 0;
    private volatile int searchGeneration = 0;

    private final PlaybackService.Callback callback = new PlaybackService.Callback() {
        @Override public void onSongChanged(Song song) {
            songTitle.setText(song == null ? getString(R.string.unknown_song) : song.name);
            songArtist.setText(song == null ? getString(R.string.unknown_artist) : song.artist);
            lyricFollowing = true;
            lyricScroll.removeCallbacks(resumeLyricFollow);
            downloadPercent = service == null ? 0 : service.localSavePercent();
            updateSongProgress();
            coverSongId = "";
            clearCover();
            loadCover(song);
        }
        @Override public void onPlayStateChanged(boolean playing) {
            playBtn.setImageResource(playing ? R.drawable.ic_pause : R.drawable.ic_play);
            if (playing) loadCover(service == null ? null : service.current());
        }
        @Override public void onLyricsChanged(Lyrics l) {
            renderLyrics(l);
        }
        @Override public void onLikeChanged(boolean liked) {
            likeBtn.setImageResource(liked ? R.drawable.ic_heart_filled : R.drawable.ic_heart);
        }
        @Override public void onDownloadProgress(int percent) {
            downloadPercent = percent;
            updateSongProgress();
        }
        @Override public void onError(String message) {
            if (message != null && !message.isEmpty()) Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
        }
    };

    private final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName name, IBinder b) {
            service = ((PlaybackService.LocalBinder) b).service();
            bound = true;
            service.register(callback);
            service.refreshBadIds();
            renderLyrics(service.lyrics());
            if (service.current() == null) {
                List<Song> q = Prefs.loadQueue(MainActivity.this);
                if (!q.isEmpty()) {
                    service.restore(q, Prefs.playbackIndex(MainActivity.this),
                            Prefs.playbackPosition(MainActivity.this));
                }
            }
        }
        @Override public void onServiceDisconnected(ComponentName name) {
            bound = false;
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        SystemBars.apply(this);

        root = findViewById(R.id.root);
        coverBg = findViewById(R.id.coverBg);
        coverScrim = findViewById(R.id.coverScrim);
        songTitle = findViewById(R.id.songTitle);
        songArtist = findViewById(R.id.songArtist);
        songArtist.setOnClickListener(v -> {
            Song cur = service == null ? null : service.current();
            String artist = cur == null ? "" : cur.artist;
            if (artist == null) artist = "";
            artist = artist.trim();
            if (artist.isEmpty() || getString(R.string.unknown_artist).equals(artist)) return;
            openSearchForArtist(artist);
        });
        clockText = findViewById(R.id.clockText);
        sleepCountdownText = findViewById(R.id.sleepCountdownText);
        content = findViewById(R.id.content);
        songProgress = findViewById(R.id.songProgress);
        remainingText = findViewById(R.id.remainingText);
        lyricScroll = findViewById(R.id.lyricScroll);
        lyricBox = findViewById(R.id.lyricBox);
        lyricScroll.setOnTouchListener((v, e) -> {
            int action = e.getAction();
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                lyricFollowing = false;
                lyricScroll.removeCallbacks(resumeLyricFollow);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                lyricScroll.removeCallbacks(resumeLyricFollow);
                lyricScroll.postDelayed(resumeLyricFollow, 5000L);
            }
            return false;
        });
        lyricScroll.setOnScrollChangeListener((v, x, y, oldX, oldY) -> {
            if (lyricProgrammaticScroll) return;
            lyricFollowing = false;
            lyricScroll.removeCallbacks(resumeLyricFollow);
            lyricScroll.postDelayed(resumeLyricFollow, 5000L);
        });
        lyricScroll.addOnLayoutChangeListener((v, left, top, right, bottom,
                                               oldLeft, oldTop, oldRight, oldBottom) -> {
            if (bottom - top != oldBottom - oldTop) {
                applyLyricPadding();
                scrollToLyric(currentLyricIndex, false);
            }
        });
        searchBtn = findViewById(R.id.searchBtn);
        likeBtn = findViewById(R.id.likeBtn);
        settingsBtn = findViewById(R.id.settingsBtn);
        qualityBadge = findViewById(R.id.qualityBadge);
        updateQualityBadge();
        queueBtn = findViewById(R.id.queueBtn);
        modeBtn = findViewById(R.id.modeBtn);
        prevBtn = findViewById(R.id.prevBtn);
        playWrap = findViewById(R.id.playWrap);
        playProgress = findViewById(R.id.playProgress);
        playBtn = findViewById(R.id.playBtn);
        nextBtn = findViewById(R.id.nextBtn);
        playProgress.setOnSeekListener(ringSeekListener);
        deactivateRing();

        searchOverlay = findViewById(R.id.searchOverlay);
        searchInput = findViewById(R.id.searchInput);
        searchGoBtn = findViewById(R.id.searchGoBtn);
        searchCloseBtn = findViewById(R.id.searchCloseBtn);
        searchPlayAllBtn = findViewById(R.id.searchPlayAllBtn);
        searchHint = findViewById(R.id.searchHint);
        searchTabs = findViewById(R.id.searchTabs);
        tabSongs = findViewById(R.id.tabSongs);
        tabPlaylists = findViewById(R.id.tabPlaylists);
        searchList = findViewById(R.id.searchList);
        searchAdapter = new ArrayAdapter<>(this, R.layout.item_text, R.id.itemText, searchLabels);
        searchList.setAdapter(searchAdapter);
        searchPlaylistList = findViewById(R.id.searchPlaylistList);
        searchPlaylistAdapter = new ArrayAdapter<>(this, R.layout.item_text, R.id.itemText, searchPlaylistLabels);
        searchPlaylistList.setAdapter(searchPlaylistAdapter);

        applyModeIcon();
        modeBtn.setOnClickListener(v -> {
            int nextMode = (Prefs.playMode(this) + 1) % 3;
            Prefs.playMode(this, nextMode);
            applyModeIcon();
            if (service != null) service.setPlayMode(nextMode);
        });
        likeBtn.setOnClickListener(v -> { if (service != null) service.toggleLike(); });
        settingsBtn.setOnClickListener(v -> startActivity(new Intent(this, SettingsActivity.class)));
        queueBtn.setOnClickListener(v -> startActivity(new Intent(this, QueueActivity.class)));
        prevBtn.setOnClickListener(v -> { if (service != null) service.prev(); });
        playBtn.setOnTouchListener((v, e) -> {
            int action = e.getAction();
            float x = e.getX();
            float y = e.getY();
            if (action == MotionEvent.ACTION_DOWN) {
                playBtnPressed = true;
                longPressFired = false;
                suppressPlayClick = false;
                playDownX = x;
                playDownY = y;
                playBtn.removeCallbacks(longPressActivate);
                playBtn.postDelayed(longPressActivate, 1000L);
            } else if (action == MotionEvent.ACTION_MOVE) {
                if (!longPressFired && playBtnPressed
                        && Math.hypot(x - playDownX, y - playDownY) > dp(8)) {
                    playBtnPressed = false;
                    playBtn.removeCallbacks(longPressActivate);
                }
                if (longPressFired) {
                    float[] p = playBtnToProgress(x, y);
                    playProgress.moveScrubTo(p[0], p[1]);
                }
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                playBtnPressed = false;
                playBtn.removeCallbacks(longPressActivate);
                if (longPressFired) {
                    longPressFired = false;
                    suppressPlayClick = true;
                    playProgress.endScrub();
                }
            }
            return false;
        });
        playBtn.setOnClickListener(v -> {
            if (ringActive || suppressPlayClick) {
                suppressPlayClick = false;
                return;
            }
            if (service != null) service.playPause();
        });
        nextBtn.setOnClickListener(v -> { if (service != null) service.next(); });

        searchBtn.setOnClickListener(v -> openSearch());
        searchCloseBtn.setOnClickListener(v -> closeSearch());
        searchGoBtn.setOnClickListener(v -> doSearch());
        searchInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                doSearch();
                return true;
            }
            return false;
        });
        searchPlayAllBtn.setOnClickListener(v -> playSearchQueue(0));
        searchList.setOnItemClickListener((parent, view, pos, id) -> playSearchQueue(pos));
        tabSongs.setOnClickListener(v -> setSearchTab(0));
        tabPlaylists.setOnClickListener(v -> setSearchTab(1));
        searchPlaylistList.setOnItemClickListener((parent, view, pos, id) -> openSearchPlaylist(pos));

        root.getViewTreeObserver().addOnGlobalLayoutListener(new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override public void onGlobalLayout() {
                int h = root.getHeight();
                if (h > 0 && h != lastHeight) {
                    lastHeight = h;
                    applyDynamicLayout(h);
                }
            }
        });

        requestPermissions();
        PlaybackService.start(this);
        bindService(new Intent(this, PlaybackService.class), conn, Context.BIND_AUTO_CREATE);
        ticker.postDelayed(lyricLoop, 200);
    }

    private void openSearch() {
        searchOverlay.setVisibility(View.VISIBLE);
        searchOverlay.animate().cancel();
        searchOverlay.setAlpha(0f);
        searchOverlay.setTranslationY(-dp(28));
        searchOverlay.animate().alpha(1f).translationY(0f).setDuration(220).start();
        searchInput.postDelayed(() -> {
            searchInput.requestFocus();
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT);
        }, 120);
    }

    /** 从播放页歌手名进入搜索：直接填入歌手并自动搜索，不弹软键盘。 */
    private void openSearchForArtist(String artist) {
        searchOverlay.setVisibility(View.VISIBLE);
        searchOverlay.animate().cancel();
        searchOverlay.setAlpha(0f);
        searchOverlay.setTranslationY(-dp(28));
        searchOverlay.animate().alpha(1f).translationY(0f).setDuration(220).start();
        searchInput.setText(artist);
        searchInput.setSelection(artist.length());
        doSearch();
    }

    private void closeSearch() {
        hideKeyboard();
        searchOverlay.animate().cancel();
        searchOverlay.animate().alpha(0f).translationY(-dp(20)).setDuration(160)
                .withEndAction(() -> searchOverlay.setVisibility(View.GONE)).start();
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(searchInput.getWindowToken(), 0);
    }

    private void doSearch() {
        final String kw = searchInput.getText().toString().trim();
        if (kw.isEmpty()) {
            Toast.makeText(this, "请输入歌名或歌手", Toast.LENGTH_SHORT).show();
            return;
        }
        hideKeyboard();
        setSearchTab(0);
        searchHint.setText("搜索中…");
        searchHint.setVisibility(View.VISIBLE);
        searchTabs.setVisibility(View.GONE);
        searchList.setVisibility(View.GONE);
        searchPlaylistList.setVisibility(View.GONE);
        searchPlayAllBtn.setVisibility(View.GONE);
        final int gen = ++searchGeneration;
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                Map<String, String> p = new HashMap<>();
                p.put("keywords", kw);
                p.put("size", "50");
                JSONObject o = Api.getJson(this, "car/search", p);
                JSONArray arr = Api.array(o, "items");
                List<Song> found = new ArrayList<>();
                List<String> texts = new ArrayList<>();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject item = arr.optJSONObject(i);
                    if (item == null) continue;
                    Song s = Song.fromJson(item);
                    if (s.id.isEmpty()) continue;
                    found.add(s);
                    texts.add(String.format("%02d  %s", i + 1, s.display()));
                }
                JSONArray plArr = Api.array(o, "playlists");
                List<JSONObject> foundPl = new ArrayList<>();
                List<String> plTexts = new ArrayList<>();
                for (int i = 0; i < plArr.length(); i++) {
                    JSONObject item = plArr.optJSONObject(i);
                    if (item == null || item.optString("id").isEmpty()) continue;
                    foundPl.add(item);
                    plTexts.add(String.format("%02d  %s  (%d 首)", i + 1,
                            item.optString("name"), item.optInt("trackCount")));
                }
                runOnUiThread(() -> {
                    if (gen != searchGeneration) return;
                    searchSongs.clear();
                    searchSongs.addAll(found);
                    searchLabels.clear();
                    searchLabels.addAll(texts);
                    searchAdapter.notifyDataSetChanged();
                    searchPlaylists.clear();
                    searchPlaylists.addAll(foundPl);
                    searchPlaylistLabels.clear();
                    searchPlaylistLabels.addAll(plTexts);
                    searchPlaylistAdapter.notifyDataSetChanged();
                    if (found.isEmpty() && foundPl.isEmpty()) {
                        searchHint.setText("没有找到相关歌曲或歌单");
                        searchHint.setVisibility(View.VISIBLE);
                        searchTabs.setVisibility(View.GONE);
                        searchList.setVisibility(View.GONE);
                        searchPlaylistList.setVisibility(View.GONE);
                        searchPlayAllBtn.setVisibility(View.GONE);
                    } else {
                        searchHint.setVisibility(View.GONE);
                        searchTabs.setVisibility(View.VISIBLE);
                        tabSongs.setText("歌曲（" + found.size() + "）");
                        tabPlaylists.setText("歌单（" + foundPl.size() + "）");
                        setSearchTab(searchSongs.isEmpty() ? 1 : searchTab);
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (gen != searchGeneration) return;
                    searchHint.setText("搜索失败：" + e.getMessage());
                    searchHint.setVisibility(View.VISIBLE);
                    searchTabs.setVisibility(View.GONE);
                    searchList.setVisibility(View.GONE);
                    searchPlaylistList.setVisibility(View.GONE);
                    searchPlayAllBtn.setVisibility(View.GONE);
                });
            }
        });
    }

    private void setSearchTab(int tab) {
        searchTab = tab;
        boolean songsTab = tab == 0;
        int amber = ContextCompat.getColor(this, R.color.amber);
        int panel = ContextCompat.getColor(this, R.color.panel);
        int textMain = ContextCompat.getColor(this, R.color.text_main);
        tabSongs.setBackgroundTintList(android.content.res.ColorStateList.valueOf(songsTab ? amber : panel));
        tabSongs.setTextColor(songsTab ? 0xFF14181F : textMain);
        tabPlaylists.setBackgroundTintList(android.content.res.ColorStateList.valueOf(songsTab ? panel : amber));
        tabPlaylists.setTextColor(songsTab ? textMain : 0xFF14181F);
        searchList.setVisibility(songsTab && !searchSongs.isEmpty() ? View.VISIBLE : View.GONE);
        searchPlaylistList.setVisibility(!songsTab && !searchPlaylists.isEmpty() ? View.VISIBLE : View.GONE);
        searchPlayAllBtn.setText("播放全部（" + searchSongs.size() + " 首）");
        searchPlayAllBtn.setVisibility(songsTab && !searchSongs.isEmpty() ? View.VISIBLE : View.GONE);
    }

    private void openSearchPlaylist(int pos) {
        if (pos < 0 || pos >= searchPlaylists.size()) return;
        JSONObject pl = searchPlaylists.get(pos);
        Intent i = new Intent(this, ListActivity.class);
        i.putExtra("mode", "songs");
        i.putExtra("playlistId", pl.optString("id"));
        i.putExtra("title", pl.optString("name"));
        startActivity(i);
    }

    private void playSearchQueue(int pos) {
        if (searchSongs.isEmpty()) return;
        if (service != null) {
            service.setQueue(new ArrayList<>(searchSongs), pos);
            closeSearch();
        } else {
            PlaybackService.start(this);
            bindService(new Intent(this, PlaybackService.class), new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName name, IBinder b) {
                    ((PlaybackService.LocalBinder) b).service()
                            .setQueue(new ArrayList<>(searchSongs), pos);
                    unbindService(this);
                    closeSearch();
                }
                @Override public void onServiceDisconnected(ComponentName name) {}
            }, Context.BIND_AUTO_CREATE);
        }
    }

    private void applyModeIcon() {
        int[] icons = {R.drawable.ic_mode_order, R.drawable.ic_mode_single, R.drawable.ic_mode_shuffle};
        modeBtn.setImageResource(icons[Prefs.playMode(this)]);
    }

    private void loadCover(final Song song) {
        if (coverBg == null || song == null || song.id.isEmpty()) {
            clearCover();
            return;
        }
        final String id = song.id;
        if (coverSongId.equals(id) && coverBg.getVisibility() == View.VISIBLE) return;
        final int gen = ++coverGeneration;
        coverIo.execute(() -> {
            byte[] image = LocalMusic.readCover(MainActivity.this, song);
            if (image == null) {
                String serverId = LocalMusic.resolveSongId(MainActivity.this, song);
                if (!serverId.isEmpty()) {
                    try {
                        String url = Api.url(MainActivity.this, "car/cover?id=" + serverId);
                        String token = Prefs.token(MainActivity.this);
                        if (!token.isEmpty()) url += "&token=" + android.net.Uri.encode(token);
                        try (Response resp = Api.clientForSave(MainActivity.this).newCall(
                                new Request.Builder().url(url).build()).execute()) {
                            String ct = resp.header("Content-Type", "");
                            if (resp.isSuccessful() && ct != null && ct.startsWith("image/")
                                    && resp.body() != null) {
                                image = resp.body().bytes();
                                LocalMusic.saveCover(MainActivity.this, song, image);
                            }
                        }
                    } catch (Exception ignored) {}
                }
            }
            final byte[] data = image;
            ticker.post(() -> {
                if (gen != coverGeneration) return;
                if (data == null || data.length < 100) { clearCover(); return; }
                Bitmap bmp = decodeCover(data);
                if (bmp == null) { clearCover(); return; }
                Bitmap old = currentCover;
                currentCover = bmp;
                coverBg.setImageBitmap(bmp);
                coverBg.setVisibility(View.VISIBLE);
                coverScrim.setVisibility(View.VISIBLE);
                coverSongId = id;
                if (old != null && old != bmp) old.recycle();
            });
        });
    }

    private Bitmap decodeCover(byte[] data) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int max = Math.min(getResources().getDisplayMetrics().widthPixels, 1440);
            int sample = 1;
            while (bounds.outWidth / sample > max || bounds.outHeight / sample > max) sample *= 2;
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inSampleSize = sample;
            return BitmapFactory.decodeByteArray(data, 0, data.length, opt);
        } catch (Exception e) {
            return null;
        }
    }

    private void clearCover() {
        coverGeneration++;
        coverSongId = "";
        coverBg.setImageBitmap(null);
        coverBg.setVisibility(View.GONE);
        coverScrim.setVisibility(View.GONE);
        if (currentCover != null) {
            try { currentCover.recycle(); } catch (Exception ignored) {}
            currentCover = null;
        }
    }

    /** 按窗口高度/宽度自适应歌词行数、字号与底部控件安全区，覆盖竖屏、横屏与 30% 分屏。 */
    private void applyDynamicLayout(int heightPx) {
        float hDp = heightPx / getResources().getDisplayMetrics().density;
        boolean compact = hDp < 320;
        songTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 20 : 26);
        songArtist.setTextSize(TypedValue.COMPLEX_UNIT_SP, compact ? 12 : 14);

        float wDp = root.getWidth() / getResources().getDisplayMetrics().density;
        boolean narrow = wDp < 420;
        boolean landscape = wDp > hDp;
        boolean smallScreen = compact || narrow;
        int side = dp(smallScreen ? 52 : 68);
        int playDp = compact ? 72 : (narrow ? 76 : 88);
        int play = dp(playDp);
        int margin = dp(smallScreen ? 8 : 14);
        int small = dp(smallScreen ? 40 : 52);
        int edgeMargin = dp(smallScreen ? 10 : 16);
        setSquare(prevBtn, side);
        setSquare(playWrap, play + dp(10));
        setSquare(playBtn, play);
        setSquare(nextBtn, side);
        setSquare(queueBtn, small);
        setSquare(modeBtn, small);
        LinearLayout.LayoutParams pm = new LinearLayout.LayoutParams(side, side);
        pm.rightMargin = margin;
        prevBtn.setLayoutParams(pm);
        LinearLayout.LayoutParams nm = new LinearLayout.LayoutParams(side, side);
        nm.leftMargin = margin;
        nextBtn.setLayoutParams(nm);
        FrameLayout.LayoutParams qm = new FrameLayout.LayoutParams(small, small, Gravity.BOTTOM | Gravity.START);
        qm.leftMargin = edgeMargin;
        qm.bottomMargin = dp(12);
        queueBtn.setLayoutParams(qm);
        FrameLayout.LayoutParams mm = new FrameLayout.LayoutParams(small, small, Gravity.BOTTOM | Gravity.END);
        mm.rightMargin = edgeMargin;
        mm.bottomMargin = dp(12);
        modeBtn.setLayoutParams(mm);
        setSquare(searchBtn, dp(compact ? 38 : 44));
        setSquare(likeBtn, dp(compact ? 38 : 44));
        setSquare(settingsBtn, dp(compact ? 38 : 44));
        // 底部控制浮层高度约为 playWrap + 10dp，歌词区留出安全边距，避免任何尺寸下重叠
        content.setPadding(dp(16), dp(6), dp(16), play + dp(26));
        applyLyricStyles(compact, landscape || narrow);
    }

    /** 竖屏、横屏、30% 分屏统一行高与字号，滚动区域高度由 lyricScroll 决定。 */
    private void applyLyricStyles(boolean compact, boolean wideShort) {
        lyricMainSp = compact ? 20 : (wideShort ? 22 : 26);
        lyricRowHeight = dp(compact ? 40 : (wideShort ? 44 : 52));
        for (TextView v : lyricRowViews) {
            v.setTextSize(TypedValue.COMPLEX_UNIT_SP, lyricMainSp);
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) v.getLayoutParams();
            if (lp != null) lp.height = lyricRowHeight;
        }
        lyricBox.requestLayout();
        applyLyricPadding();
        highlightLyric(currentLyricIndex);
        scrollToLyric(currentLyricIndex, false);
    }

    /** 上下留白为半个视口减去半行，使当前行滚动到视口正中。 */
    private void applyLyricPadding() {
        if (lyricBox == null || lyricScroll == null || lyricRowHeight <= 0) return;
        int pad = Math.max(0, (lyricScroll.getHeight() - lyricRowHeight) / 2);
        if (lyricBox.getPaddingTop() != pad || lyricBox.getPaddingBottom() != pad) {
            lyricBox.setPadding(0, pad, 0, pad);
        }
    }

    private void styleLyricRow(TextView v, boolean active) {
        v.setTextColor(active ? 0xFFFFC24A : 0xFFB8C6D8);
        v.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
    }

    private void rebuildLyrics(Lyrics l) {
        currentLyrics = l == null ? Lyrics.empty() : l;
        currentLyricIndex = -1;
        lyricBox.removeAllViews();
        lyricRowViews.clear();
        for (int i = 0; i < currentLyrics.size(); i++) {
            TextView v = new TextView(this);
            v.setText(currentLyrics.at(i));
            v.setTag(i);
            v.setGravity(Gravity.CENTER_VERTICAL);
            v.setSingleLine(true);
            v.setEllipsize(TextUtils.TruncateAt.END);
            v.setTextSize(TypedValue.COMPLEX_UNIT_SP, lyricMainSp);
            v.setPadding(dp(4), 0, dp(4), 0);
            v.setShadowLayer(6f, 0f, 2f, 0xA6000000);
            styleLyricRow(v, false);
            v.setOnClickListener(lyricRowClick);
            lyricBox.addView(v, new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, lyricRowHeight));
            lyricRowViews.add(v);
        }
        applyLyricPadding();
    }

    private void highlightLyric(int idx) {
        if (idx == currentLyricIndex) return;
        if (currentLyricIndex >= 0 && currentLyricIndex < lyricRowViews.size()) {
            styleLyricRow(lyricRowViews.get(currentLyricIndex), false);
        }
        currentLyricIndex = idx;
        if (idx >= 0 && idx < lyricRowViews.size()) {
            styleLyricRow(lyricRowViews.get(idx), true);
        }
    }

    private void scrollToLyric(int idx, boolean smooth) {
        if (idx < 0 || idx >= lyricRowViews.size() || lyricRowHeight <= 0) return;
        int maxY = Math.max(0, lyricBox.getHeight() - lyricScroll.getHeight());
        int target = Math.max(0, Math.min(idx * lyricRowHeight, maxY));
        lyricProgrammaticScroll = true;
        if (smooth) lyricScroll.smoothScrollTo(0, target);
        else lyricScroll.scrollTo(0, target);
        lyricScroll.removeCallbacks(clearLyricProgrammatic);
        lyricScroll.postDelayed(clearLyricProgrammatic, smooth ? 700L : 120L);
    }

    private final View.OnClickListener lyricRowClick = v -> {
        int idx = (Integer) v.getTag();
        long now = System.currentTimeMillis();
        if (now - lastLyricTapMs <= 300L && idx == lastLyricTapIndex) {
            lastLyricTapMs = 0L;
            onLyricDoubleTap(idx);
        } else {
            lastLyricTapMs = now;
            lastLyricTapIndex = idx;
        }
    };

    /** 双击歌词行：定位到该行时间；原本暂停则直接起播，并恢复自动跟随。 */
    private void onLyricDoubleTap(int idx) {
        if (service == null || idx < 0 || idx >= currentLyrics.size()) return;
        long timeMs = currentLyrics.timeAt(idx);
        boolean wasPaused = !service.isPlaying();
        service.seekTo((int) timeMs);
        if (wasPaused) service.resume();
        lyricFollowing = true;
        lyricScroll.removeCallbacks(resumeLyricFollow);
        highlightLyric(idx);
        scrollToLyric(idx, true);
        updateSongProgress();
    }

    private void setSquare(View v, int size) {
        v.getLayoutParams().width = size;
        v.getLayoutParams().height = size;
        v.requestLayout();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private final RoundProgressView.OnSeekListener ringSeekListener = new RoundProgressView.OnSeekListener() {
        @Override public void onSeekStart() {}
        @Override public void onSeek(float p) {
            if (service == null) return;
            int duration = service.durationMs();
            if (duration > 0) {
                renderLyricsAt(service.lyrics(), (int) (duration * p));
                songProgress.setProgress(p, downloadPercent / 100f);
                remainingText.setText(formatRemaining((int) ((duration * (1f - p) + 999) / 1000)));
            }
        }
        @Override public void onSeekEnd(float p) {
            if (service != null) {
                int duration = service.durationMs();
                if (duration > 0) {
                    boolean wasPaused = !service.isPlaying();
                    service.seekTo((int) (duration * p));
                    if (wasPaused) service.resume();
                }
            }
            lyricFollowing = true;
            lyricScroll.removeCallbacks(resumeLyricFollow);
            deactivateRing();
        }
    };

    private void onPlayLongPress() {
        if (!playBtnPressed || ringActive) return;
        playBtnPressed = false;
        longPressFired = true;
        suppressPlayClick = true;
        activateRing();
        float[] p = playBtnToProgress(playDownX, playDownY);
        playProgress.beginScrubAt(p[0], p[1]);
    }

    private float[] playBtnToProgress(float x, float y) {
        return new float[]{
                x + playBtn.getLeft() - playProgress.getLeft(),
                y + playBtn.getTop() - playProgress.getTop()
        };
    }

    private void vibrateShort() {
        try {
            android.os.Vibrator v = (android.os.Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || !v.hasVibrator()) return;
            if (Build.VERSION.SDK_INT >= 26) {
                v.vibrate(android.os.VibrationEffect.createOneShot(
                        45, android.os.VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                v.vibrate(45);
            }
        } catch (Exception ignored) {
        }
    }

    private void activateRing() {
        ringActive = true;
        lyricFollowing = true;
        lyricScroll.removeCallbacks(resumeLyricFollow);
        // 播放键关闭点击但保留触摸监听，以承接长按那一根手指的后续划动
        playBtn.setClickable(false);
        if (service != null) {
            int duration = service.durationMs();
            playProgress.setProgress(duration > 0 ? (float) service.positionMs() / duration : 0f);
        }
        playProgress.setActive(true);
        vibrateShort();
    }

    private void deactivateRing() {
        ringActive = false;
        playBtnPressed = false;
        longPressFired = false;
        playBtn.removeCallbacks(longPressActivate);
        playProgress.setActive(false);
        playBtn.setClickable(true);
    }

    /** 首页设置图标下方的音质标识，与设置页音质选择同步。 */
    private void updateQualityBadge() {
        if (qualityBadge == null) return;
        String q = Prefs.quality(this);
        for (int i = 0; i < Prefs.QUALITY_LEVELS.length; i++) {
            if (Prefs.QUALITY_LEVELS[i].equals(q)) {
                qualityBadge.setText(Prefs.QUALITY_LABELS[i]);
                return;
            }
        }
        qualityBadge.setText(Prefs.QUALITY_LABELS[1]);
    }

    private void updateClock() {
        if (clockText == null) return;
        if (!Prefs.showClock(this)) {
            clockText.setVisibility(View.GONE);
            sleepCountdownText.setVisibility(View.GONE);
            return;
        }
        long now = System.currentTimeMillis();
        long minute = now / 60000L;
        if (minute != lastClockMinute || clockText.getVisibility() != View.VISIBLE) {
            lastClockMinute = minute;
            clockText.setVisibility(View.VISIBLE);
            String pattern = Prefs.clock24(this) ? "HH:mm" : "h:mm a";
            clockText.setText(new java.text.SimpleDateFormat(pattern, java.util.Locale.getDefault())
                    .format(new java.util.Date(now)));
        }
        updateCountdown(now);
    }

    /** 定时停止开启时，在时间后显示剩余倒计时（10 分钟显示「倒计时：10:00」）。 */
    private void updateCountdown(long now) {
        long deadline = Prefs.sleepDeadline(this);
        long left = Prefs.sleepEnabled(this) && deadline > now ? deadline - now : 0L;
        long totalSec = left > 0 ? (left + 999L) / 1000L : -1L;
        if (totalSec == lastCountdownSec) return;
        lastCountdownSec = totalSec;
        if (totalSec < 0) {
            sleepCountdownText.setVisibility(View.GONE);
            return;
        }
        long h = totalSec / 3600L;
        long m = (totalSec % 3600L) / 60L;
        long s = totalSec % 60L;
        String text = h > 0
                ? String.format(java.util.Locale.getDefault(), "倒计时：%d:%02d:%02d", h, m, s)
                : String.format(java.util.Locale.getDefault(), "倒计时：%02d:%02d", m, s);
        sleepCountdownText.setText(text);
        sleepCountdownText.setVisibility(View.VISIBLE);
    }

    private final Runnable lyricLoop = new Runnable() {
        @Override public void run() {
            updateClock();
            if (service != null && !playProgress.isScrubbing()) {
                renderLyrics(service.lyrics());
                updateSongProgress();
            }
            ticker.postDelayed(this, 200);
        }
    };

    private void updateSongProgress() {
        if (songProgress == null || remainingText == null) return;
        int duration = service == null ? 0 : service.durationMs();
        int pos = service == null ? 0 : service.positionMs();
        float p = duration > 0 ? Math.max(0f, Math.min(1f, (float) pos / duration)) : 0f;
        songProgress.setProgress(p, downloadPercent / 100f);
        int leftSec = duration > 0 ? Math.max(0, (duration - pos + 999) / 1000) : -1;
        remainingText.setText(leftSec < 0 ? "--:--" : formatRemaining(leftSec));
    }

    private static String formatRemaining(int totalSec) {
        int h = totalSec / 3600;
        int m = (totalSec % 3600) / 60;
        int s = totalSec % 60;
        return h > 0
                ? String.format(java.util.Locale.getDefault(), "-%d:%02d:%02d", h, m, s)
                : String.format(java.util.Locale.getDefault(), "-%02d:%02d", m, s);
    }

    private void renderLyrics(Lyrics l) {
        renderLyricsAt(l, service == null ? 0 : service.positionMs());
    }

    private void renderLyricsAt(Lyrics l, int posMs) {
        if (l != currentLyrics) rebuildLyrics(l);
        int idx = (currentLyrics.size() == 0) ? -1 : Math.max(0, currentLyrics.indexAt(posMs));
        highlightLyric(idx);
        if (lyricFollowing || playProgress.isScrubbing()) {
            scrollToLyric(idx, !playProgress.isScrubbing());
        }
    }

    private void requestPermissions() {
        java.util.List<String> need = new java.util.ArrayList<>();
        if (Build.VERSION.SDK_INT <= 28
                && ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (Build.VERSION.SDK_INT >= 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.READ_MEDIA_AUDIO);
        } else if (Build.VERSION.SDK_INT >= 29 && Build.VERSION.SDK_INT < 33
                && ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.READ_EXTERNAL_STORAGE);
        }
        if (Build.VERSION.SDK_INT >= 31
                && ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        // API 23 以下无运行时权限申请机制，权限在安装时已授予
        if (!need.isEmpty() && Build.VERSION.SDK_INT >= 23) {
            requestPermissions(need.toArray(new String[0]), REQ_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS) PlaybackService.start(this);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) SystemBars.apply(this);
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        SystemBars.apply(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        SystemBars.apply(this);
        lastClockMinute = -1;
        lastCountdownSec = -1;
        updateClock();
        updateQualityBadge();
        if (service != null) service.refreshBadIds();
    }

    @Override
    public void onBackPressed() {
        if (searchOverlay.getVisibility() == View.VISIBLE) {
            closeSearch();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        ticker.removeCallbacksAndMessages(null);
        coverGeneration++;
        coverIo.shutdownNow();
        if (currentCover != null) {
            try { currentCover.recycle(); } catch (Exception ignored) {}
            currentCover = null;
        }
        if (bound && service != null) {
            service.unregister(callback);
            unbindService(conn);
        }
    }
}

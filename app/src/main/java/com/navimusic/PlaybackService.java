package com.navimusic;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.audiofx.Equalizer;
import android.media.MediaPlayer;
import android.media.MediaScannerConnection;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.widget.Toast;

import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.media.app.NotificationCompat.MediaStyle;
import androidx.media.session.MediaButtonReceiver;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

public class PlaybackService extends Service {
    public static final String ACTION_BT_CONNECTED = "com.navimusic.BT_CONNECTED";
    public static final String ACTION_BT_DISCONNECTED = "com.navimusic.BT_DISCONNECTED";
    private static final String CHANNEL = "alger_car_playback";
    private static final int NOTIFY_ID = 1;
    private static final int MEDIA_ERR_ABORTED = -38;
    private static final int SERVER_FAIL_INTERLEAVE = 3;
    private static final int SERVER_SONGS_PER_LOCAL = 3;
    private static final int SERVER_RECOVERY_STREAK = 6;
    // 无缝播放：距曲尾 6 秒开始预载下一首，距有效终点 80ms 时切换，避免自然 EOF 造成缝隙
    private static final int GAPLESS_PRELOAD_LEAD_MS = 6000;
    private static final int GAPLESS_CUT_LEAD_MS = 80;
    // 没有 trim 元数据时提前 2 秒切歌，不等 MP3 尾部的静音播完
    private static final int NO_TRIM_CUT_LEAD_MS = 2000;
    // 「跳过前奏 尾奏」按歌词时间裁剪：首行歌词前 2 秒起播、末行歌词后 3 秒切歌
    private static final int LYRIC_INTRO_LEAD_MS = 2000;
    private static final int LYRIC_OUTRO_TAIL_MS = 3000;

    public interface Callback {
        void onSongChanged(Song song);
        void onPlayStateChanged(boolean playing);
        void onLyricsChanged(Lyrics lyrics);
        void onLikeChanged(boolean liked);
        void onError(String message);
        default void onBadChanged() {}
        default void onDownloadProgress(int percent) {}
    }

    private final IBinder binder = new LocalBinder();
    private final List<Callback> callbacks = new ArrayList<>();
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    // 预下载独立线程：不影响当前歌曲起播与无缝预载
    private final ExecutorService prefetchIo = Executors.newSingleThreadExecutor();
    private final Set<String> savingLocalKeys = Collections.synchronizedSet(new HashSet<>());
    private final Object prefetchLock = new Object();
    private int prefetchFailStreak = 0;
    private static final int PREFETCH_FAIL_LIMIT = 5;
    private static final long NET_FAIL_COOLDOWN_MS = 5000L;
    private long lastNetFailToastAt = 0L;
    private final Handler main = new Handler(Looper.getMainLooper());

    private MediaPlayer player;
    private MediaPlayer nextPlayer;
    // 下一个播放器是否已完成 prepare 并绑定到主播放器，只有就绪才允许手动切歌直接复用
    private boolean nextPrepared = false;
    // 当前曲目保存到手机本地的进度（0-100），100 表示已完整保存
    private volatile int localSavePercent = 0;
    // 当前曲目的有效播放区间（毫秒），trimEndMs <= trimStartMs 表示不做裁剪
    private int trimStartMs = 0;
    private int trimEndMs = 0;
    private Runnable preloadTimer = null;
    private Runnable endTimer = null;
    private int nextIndex = -1;
    private Song nextSong = null;
    private int nextTrimStartMs = 0;
    private int nextTrimEndMs = 0;
    private MediaPlayer.OnCompletionListener completionListener;
    private MediaPlayer.OnErrorListener errorListener;
    private MediaPlayer.OnPreparedListener preparedListener;
    private int consecutiveSetupFails = 0;
    private String lastBtTitle = "";
    private final Runnable btLyricLoop = new Runnable() {
        @Override public void run() {
            updateBtLyricTitle();
            main.postDelayed(this, 300);
        }
    };
    private Equalizer equalizer;
    private MediaSessionCompat session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean pausedByFocus = false;
    private boolean duckedByFocus = false;
    private boolean fadeInRunning = false;
    private long fadeInStart = 0L;
    private long fadeInDurationMs = 1200L;
    private static final long FADE_IN_MS = 1200L;
    private final Runnable fadeInTick = new Runnable() {
        @Override public void run() {
            if (!fadeInRunning) return;
            float v = Math.min(1f, (float) (SystemClock.uptimeMillis() - fadeInStart) / fadeInDurationMs);
            applyPlaybackVolume(v);
            if (v >= 1f) fadeInRunning = false;
            else main.postDelayed(this, 40);
        }
    };
    // 头尾淡出淡进：以切歌点为唯一终点，一路线性淡出到 0、一路线性淡入到 1 后才切歌，杜绝音量跳变爆音
    private static final long MAX_OVERLAP_MS = 2000L;
    private boolean crossfadeRunning = false;
    private boolean uiSwitchedToNext = false;
    private boolean fadeOutActive = false;
    private boolean fadeInActive = false;
    private long fadeOutStartAt = 0L;
    private long fadeOutEndAt = 0L;
    private long fadeInStartAt = 0L;
    private long fadeInEndAt = 0L;
    private long cutAt = 0L;
    private float masterVolume = 1f;
    private Runnable crossfadeTimer = null;
    private Runnable fadeStartTimer = null;
    private Runnable prewarmTimer = null;
    private Runnable waitNextTimer = null;
    private Runnable restoreVolumeTick = null;
    private float playerVolume = 1f;
    private long cutDeadlineAt = 0L;
    private final Runnable fadeVolumeTick = new Runnable() {
        @Override public void run() {
            if (!crossfadeRunning) return;
            long now = SystemClock.uptimeMillis();
            if (fadeOutActive) {
                float p = clamp01((float) (now - fadeOutStartAt) / Math.max(1L, fadeOutEndAt - fadeOutStartAt));
                setPlayerVolume(player, (1f - p) * masterVolume);
                if (now >= fadeOutEndAt) fadeOutActive = false;
            }
            if (fadeInActive) {
                float p = clamp01((float) (now - fadeInStartAt) / Math.max(1L, fadeInEndAt - fadeInStartAt));
                MediaPlayer mp = uiSwitchedToNext && nextPlayer != null ? nextPlayer : player;
                setPlayerVolume(mp, p * masterVolume);
                if (now >= fadeInEndAt) fadeInActive = false;
            }
            if (now >= cutAt) {
                // 接棒播放器未就绪时不复位已淡下的音量，直接走常规切歌，由下一首起播淡入承接
                if (nextPlayer == null || !nextPrepared || !uiSwitchedToNext) {
                    Api.log("cut fallback: next preload not ready");
                    cancelCrossfade();
                    releaseNextPlayerOnly();
                    next();
                    return;
                }
                // 接棒播放器尚未真正出声时短暂延后释放旧歌，最多 600ms，避免自动切歌出现空档
                if (!nextPlayer.isPlaying() && now < cutDeadlineAt) {
                    main.postDelayed(this, 40);
                    return;
                }
                Api.log("cut reached: npPlaying=" + nextPlayer.isPlaying()
                        + " · late=" + Math.max(0L, now - cutAt) + "ms");
                crossfadeRunning = false;
                fadeOutActive = false;
                fadeInActive = false;
                setPlayerVolume(nextPlayer, 1f);
                promoteNext(playGeneration);
                return;
            }
            main.postDelayed(this, 40);
        }
    };
    private AudioManager.OnAudioFocusChangeListener focusListener;

    private AudioManager.OnAudioFocusChangeListener newFocusListener() {
        return focus -> {
        switch (focus) {
            case AudioManager.AUDIOFOCUS_LOSS:
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
                if (playing) {
                    pause();
                    pausedByFocus = true;
                    Api.log("audio focus lost, paused: " + focus);
                }
                break;
            case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
                if (playing && !duckedByFocus) {
                    duckedByFocus = true;
                    cancelFadeIn();
                    applyPlaybackVolume(0.12f);
                    Api.log("audio focus duck: volume 0.12");
                }
                break;
            case AudioManager.AUDIOFOCUS_GAIN:
            case AudioManager.AUDIOFOCUS_GAIN_TRANSIENT:
            case AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK:
                if (pausedByFocus) {
                    pausedByFocus = false;
                    duckedByFocus = false;
                    resumeWithFadeIn();
                } else if (duckedByFocus) {
                    duckedByFocus = false;
                    startFadeIn();
                    Api.log("audio focus gained, fade-in volume");
                }
                break;
            default:
                break;
        }
        };
    }
    private BroadcastReceiver btReceiver = null;
    private boolean btReceiverRegistered = false;
    // 车机断电时蓝牙广播可能丢失，用 1 秒 A2DP 状态轮询兜底检测断开
    private boolean lastA2dpConnected = false;
    private boolean a2dpPolledOnce = false;
    private final Runnable a2dpPoller = new Runnable() {
        @Override public void run() {
            boolean now = isA2dpConnected();
            if (a2dpPolledOnce && lastA2dpConnected && !now) {
                Api.log("a2dp poll detected disconnect");
                handleBtTransition(false, true, "a2dp_poll");
            }
            lastA2dpConnected = now;
            a2dpPolledOnce = true;
            main.postDelayed(this, 1000L);
        }
    };

    private List<Song> queue = new ArrayList<>();
    // 导入当前播放列表时的来源歌单名称，随队列一起持久化
    private String queueTitle = "";
    private int index = -1;
    private boolean playing = false;
    private boolean ready = false;
    private boolean liked = false;
    private Lyrics lyrics = Lyrics.empty();
    private int pendingSeek = 0;
    private int playGeneration = 0;
    private int activePlaybackGen = 0;
    private int ipSwitchRetries = 0;
    private long lastErrorToast = 0L;
    private int skipStreak = 0;
    private int serverFailStreak = 0;
    private int serverSuccessStreak = 0;
    private boolean localInterleave = false;
    private volatile List<Song> localSongs = new ArrayList<>();
    private volatile Map<String, String> localFileMap = new HashMap<>();
    // 无网络或 PC Agent 15 秒超时：切到不低于所选档位的本地音乐，每 30 秒后台探测恢复
    private static final long OFFLINE_PROBE_MS = 30000L;
    private boolean offlineMode = false;
    private List<Song> onlineQueueBackup = new ArrayList<>();
    private int onlineIndexBackup = 0;
    private String onlineTitleBackup = "";
    private boolean hasOnlineBackup = false;
    private Runnable offlineProbe = null;
    /** 乱序模式：进入时先洗牌生成固定播放顺序，使下一首在预载前就已确定。 */
    private final List<Integer> shuffleOrder = new ArrayList<>();
    private int shuffleCursor = -1;
    private Runnable watchdog = null;
    private final Set<String> badIds = new HashSet<>();
    private volatile boolean badLoaded = false;
    private Future<?> badFetch = null;
    private long sleepDeadline = 0L;
    private final Runnable sleepChecker = new Runnable() {
        @Override public void run() {
            checkSleepTimer();
            main.postDelayed(this, 1000);
        }
    };
    private final Runnable stateSaver = new Runnable() {
        @Override public void run() {
            saveState();
            main.postDelayed(this, 5000);
        }
    };

    public class LocalBinder extends Binder {
        public PlaybackService service() {
            return PlaybackService.this;
        }
    }

    public static void start(Context c) {
        Intent i = new Intent(c, PlaybackService.class);
        if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
        else c.startService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        audioManager = (AudioManager) getSystemService(AUDIO_SERVICE);
        focusListener = newFocusListener();
        completionListener = mp -> {
            if (mp != player) return;
            if (Prefs.playMode(this) == Prefs.MODE_SINGLE && ready) {
                try {
                    mp.seekTo(Math.max(0, trimStartMs));
                    mp.start();
                    playing = true;
                    updateSession();
                    notifyPlayState();
                    return;
                } catch (Exception ignored) {}
            }
            next();
        };
        errorListener = (mp, what, extra) -> {
            if (mp != player || activePlaybackGen != playGeneration) return true;
            if (what == MEDIA_ERR_ABORTED) return true;
            if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED) {
                Api.log("media server died: " + what + "/" + extra);
                recreatePlayer();
            }
            // 仅 IO/超时归为连接失败；解码类错误按歌曲不可用处理，避免误报「服务器连接失败」
            boolean ioError = extra == -1004 || extra == -110;
            handlePlaybackFailure(playGeneration, current(),
                    "播放异常（" + what + "/" + extra + "）", false, ioError);
            return true;
        };
        preparedListener = mp -> {
            if (activePlaybackGen != playGeneration) return;
            ready = true;
            consecutiveSetupFails = 0;
            skipStreak = 0;
            cancelWatchdog();
            Song playingSong = current();
            if (playingSong != null && badIds.remove(playingSong.id)) {
                unmarkBadOnAgent(playingSong);
            }
            applyEq();
            requestFocus();
            cancelFadeIn();
            uiSwitchedToNext = false;
            applyPlaybackVolume(1f);
            if (pendingSeek > 0) {
                try { mp.seekTo(pendingSeek); } catch (Exception ignored) {}
                pendingSeek = 0;
            }
            mp.start();
            playing = true;
            updateSession();
            notifyPlayState();
            Song s = current();
            if (s != null) {
                if (trimEndMs > trimStartMs) {
                    try {
                        int dur = mp.getDuration();
                        if (dur > 0 && trimEndMs > dur) trimEndMs = dur;
                    } catch (Exception ignored) {}
                }
                maybeSaveLocal(s);
                scheduleGapless(playGeneration, s);
            }
        };
        player = new MediaPlayer();
        player.setAudioStreamType(AudioManager.STREAM_MUSIC);
        player.setOnPreparedListener(preparedListener);
        player.setOnCompletionListener(completionListener);
        player.setOnErrorListener(errorListener);

        session = new MediaSessionCompat(this, "NaviMusic");
        session.setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS
                | MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setMediaButtonReceiver(
                MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PLAY_PAUSE));
        session.setCallback(new MediaSessionCompat.Callback() {
            @Override public void onPlay() { playPause(); }
            @Override public void onPause() { pause(); }
            @Override public void onStop() { pause(); }
            @Override public void onSkipToNext() { next(); }
            @Override public void onSkipToPrevious() { prev(); }
        });
        session.setActive(true);
        Intent openUi = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int uiFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        session.setSessionActivity(PendingIntent.getActivity(this, 0, openUi, uiFlags));
        createChannel();
        updateSession();
        main.postDelayed(stateSaver, 5000);
        main.postDelayed(sleepChecker, 1000);
        main.postDelayed(btLyricLoop, 300);
        sleepDeadline = Prefs.sleepDeadline(this);
        loadBadIds();
        registerBtReceiver();
        main.postDelayed(a2dpPoller, 1000L);
        io.execute(this::loadLocalSongs);
    }

    private void loadLocalSongs() {
        List<Song> found = LocalMusic.loadAtLeast(this);
        Map<String, String> map = new HashMap<>();
        for (Song s : found) {
            if (s.id.startsWith("local:")) map.put(s.id.substring(6), s.localUri);
        }
        localSongs = found;
        localFileMap = map;
        Api.log("local songs loaded: " + found.size()
                + (found.isEmpty() ? "" : " first=" + found.get(0).localUri));
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "媒体播放", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        MediaButtonReceiver.handleIntent(session, intent);
        if (intent != null) {
            if (ACTION_BT_CONNECTED.equals(intent.getAction())) {
                handleBtTransition(true, false, "service_intent");
            } else if (ACTION_BT_DISCONNECTED.equals(intent.getAction())) {
                handleBtTransition(false, true, "service_intent");
            }
            if ("eq_changed".equals(intent.getAction())) applyEq();
            if ("sleep_changed".equals(intent.getAction())) sleepDeadline = Prefs.sleepDeadline(this);
            if ("gapless_changed".equals(intent.getAction())) {
                cancelGapless();
                final Song cur = current();
                if (cur == null) {
                    scheduleGapless(playGeneration, null);
                } else {
                    io.execute(() -> {
                        int[] trim = trimFor(cur, streamUrl(cur));
                        main.post(() -> {
                            if (current() == null || !cur.id.equals(current().id)) return;
                            trimStartMs = trim[0];
                            trimEndMs = trim[1];
                            if (Prefs.gaplessMode(PlaybackService.this) != Prefs.GAPLESS_OFF
                                    && trimEndMs > trimStartMs && player != null
                                    && player.getCurrentPosition() >= trimEndMs - GAPLESS_CUT_LEAD_MS) {
                                next();
                            } else {
                                scheduleGapless(playGeneration, current());
                            }
                        });
                    });
                }
            }
            if ("bt_lyrics_changed".equals(intent.getAction())) {
                lastBtTitle = "";
                updateBtLyricTitle();
            }
            if ("quality_changed".equals(intent.getAction())) {
                cancelGapless();
                io.execute(this::loadLocalSongs);
                notifySongChanged(current());
            }
        }
        return START_STICKY;
    }

    private void checkSleepTimer() {
        if (sleepDeadline <= 0L || System.currentTimeMillis() < sleepDeadline) return;
        sleepDeadline = 0L;
        Prefs.sleepDeadline(this, 0L);
        Prefs.sleepEnabled(this, false);
        pause();
        main.post(() -> Toast.makeText(this, "定时停止：已暂停播放", Toast.LENGTH_SHORT).show());
    }

    private void applyEq() {
        if (player == null) return;
        try {
            int sessionId = player.getAudioSessionId();
            if (sessionId <= 0) return;
            if (equalizer != null) {
                try { equalizer.release(); } catch (Exception ignored) {}
                equalizer = null;
            }
            equalizer = new Equalizer(0, sessionId);
            EqPresets.apply(equalizer, Prefs.eqPreset(this));
        } catch (Exception e) {
            Api.log("equalizer unavailable: " + e.getMessage());
        }
    }

    public void register(Callback cb) {
        if (!callbacks.contains(cb)) callbacks.add(cb);
        main.post(() -> {
            cb.onSongChanged(current());
            cb.onPlayStateChanged(playing);
            cb.onLyricsChanged(lyrics);
            cb.onLikeChanged(liked);
        });
    }

    public void unregister(Callback cb) {
        callbacks.remove(cb);
    }

    public Song current() {
        return (index >= 0 && index < queue.size()) ? queue.get(index) : null;
    }

    public List<Song> getQueue() {
        return new ArrayList<>(queue);
    }

    public int getIndex() {
        return index;
    }

    public void playAt(int i) {
        play(i);
    }

    public boolean isPlaying() {
        return playing;
    }

    public boolean isLiked() {
        return liked;
    }

    public Lyrics lyrics() {
        return lyrics;
    }

    /** 进度与时长使用文件绝对时间：起播即显示真实 trim 起点，歌词 LRC 时间轴也按绝对时间对齐。 */
    /** 交叉淡化中下一首已出声时，进度与歌词按正在淡入的播放器计算。 */
    private MediaPlayer displayPlayer() {
        return crossfadeRunning && uiSwitchedToNext && nextPlayer != null ? nextPlayer : player;
    }

    private Song displaySong() {
        return uiSwitchedToNext && nextSong != null ? nextSong : current();
    }

    public int positionMs() {
        MediaPlayer mp = displayPlayer();
        if (!ready || mp == null) return 0;
        try {
            return Math.max(0, mp.getCurrentPosition());
        } catch (Exception e) {
            return 0;
        }
    }

    public int durationMs() {
        MediaPlayer mp = displayPlayer();
        if (!ready || mp == null) return 0;
        try {
            return Math.max(0, mp.getDuration());
        } catch (Exception e) {
            return 0;
        }
    }

    /** 当前歌曲保存到手机的进度百分比，供首页进度条下载色块展示。 */
    public int localSavePercent() {
        return localSavePercent;
    }

    /** 按文件绝对时间定位进度（限制在有效区间内），并重排无缝预载定时器。 */
    public void seekTo(int posMs) {
        if (!ready || player == null) return;
        if (crossfadeRunning || uiSwitchedToNext) {
            cancelGapless();
            uiSwitchedToNext = false;
        }
        try {
            int start = Math.max(0, trimStartMs);
            int end = trimEndMs > trimStartMs ? trimEndMs : player.getDuration();
            int target = end > start + GAPLESS_CUT_LEAD_MS
                    ? Math.min(end - GAPLESS_CUT_LEAD_MS, Math.max(start, Math.max(0, posMs)))
                    : start;
            player.seekTo(target);
            scheduleGapless(playGeneration, current());
            Api.log("seek to " + target + "ms");
        } catch (Exception e) {
            Api.log("seek failed: " + e.getMessage());
        }
    }

    public void setQueue(List<Song> songs, int startIndex) {
        setQueue(songs, startIndex, "");
    }

    public void setQueue(List<Song> songs, int startIndex, String sourceName) {
        queueTitle = sourceName == null ? "" : sourceName.trim();
        List<Song> base = songs == null ? new ArrayList<>() : new ArrayList<>(songs);
        queue = maybeMixQueue(base, startIndex);
        if (Prefs.playMode(this) == Prefs.MODE_SHUFFLE) rebuildShuffleOrder(startIndex);
        play(startIndex);
    }

    public String getQueueTitle() {
        return queueTitle;
    }

    public void restore(List<Song> songs, int startIndex, int position) {
        if (songs == null || songs.isEmpty()) return;
        queueTitle = Prefs.queueTitle(this);
        List<Song> saved = new ArrayList<>(songs);
        boolean hasLocal = false;
        for (Song s : saved) {
            if (s != null && s.id.startsWith("local:")) { hasLocal = true; break; }
        }
        if (localInterleave && !hasLocal) {
            queue = maybeMixQueue(saved, startIndex);
        } else if (!localInterleave && hasLocal) {
            queue = saved;
            startIndex = stripLocal(queue, startIndex);
        } else {
            queue = saved;
        }
        if (Prefs.playMode(this) == Prefs.MODE_SHUFFLE) rebuildShuffleOrder(startIndex);
        // 离线重启时若恢复的是本地队列，同样开启 30 秒探测以便服务器恢复后自动切回
        if (!offlineMode && hasLocal && !isNetworkAvailable()) {
            offlineMode = true;
            onlineQueueBackup = new ArrayList<>(saved);
            onlineIndexBackup = startIndex;
            onlineTitleBackup = queueTitle;
            hasOnlineBackup = true;
            startOfflineProbe();
        }
        play(startIndex, position);
    }

    /** 从播放队列中移除本地穿插歌曲，返回调整后的当前索引。 */
    private static int stripLocal(List<Song> in, int atIndex) {
        int removedBefore = 0;
        List<Song> out = new ArrayList<>();
        for (int i = 0; i < in.size(); i++) {
            Song s = in.get(i);
            if (s == null) continue;
            if (s.id.startsWith("local:")) {
                if (i < atIndex) removedBefore++;
            } else {
                out.add(s);
            }
        }
        in.clear();
        in.addAll(out);
        return Math.max(0, Math.min(atIndex - removedBefore, Math.max(0, out.size() - 1)));
    }

    /** 按「1 首本地 + 3 首服务器」在 afterPos 之后插入本地已下载歌曲。 */
    private List<Song> maybeMixQueue(List<Song> base, int afterPos) {
        List<Song> clean = new ArrayList<>();
        for (Song s : base) if (s != null && !s.id.startsWith("local:")) clean.add(s);
        if (!localInterleave || clean.isEmpty()) return clean;
        List<Song> locals = localSongs;
        if (locals.isEmpty()) {
            loadLocalSongs();
            locals = localSongs;
        }
        if (locals.isEmpty()) {
            Api.log("local interleave enabled but no local songs found");
            return clean;
        }
        List<Song> out = new ArrayList<>();
        int pick = 0;
        int sinceLocal = 0;
        if (afterPos < 0) {
            out.add(locals.get(0));
            pick = 1;
        }
        for (int i = 0; i < clean.size(); i++) {
            out.add(clean.get(i));
            if (i == afterPos) {
                out.add(locals.get(pick++ % locals.size()));
                sinceLocal = 0;
            } else if (i > afterPos) {
                sinceLocal++;
                if (sinceLocal >= SERVER_SONGS_PER_LOCAL) {
                    out.add(locals.get(pick++ % locals.size()));
                    sinceLocal = 0;
                }
            }
        }
        return out;
    }

    private void onServerConnectionFail() {
        serverFailStreak++;
        serverSuccessStreak = 0;
        if (serverFailStreak <= SERVER_FAIL_INTERLEAVE || localInterleave) return;
        List<Song> locals = localSongs;
        if (locals.isEmpty()) {
            loadLocalSongs();
            locals = localSongs;
        }
        if (locals.isEmpty()) {
            Api.log("server failed " + serverFailStreak + " times, no local songs");
            return;
        }
        localInterleave = true;
        queue = maybeMixQueue(queue, index);
        notifyError("服务器连续连接失败，已切换为本地与服务器交替播放");
    }

    private void onServerOk() {
        serverFailStreak = 0;
        if (!localInterleave) return;
        serverSuccessStreak++;
        if (serverSuccessStreak < SERVER_RECOVERY_STREAK) return;
        localInterleave = false;
        serverSuccessStreak = 0;
        int[] idx = {index};
        List<Song> clean = new ArrayList<>(queue);
        idx[0] = stripLocal(clean, index);
        queue = clean;
        index = idx[0];
        Api.log("server recovered, local interleave disabled");
    }

    private boolean isNetworkAvailable() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        if (Build.VERSION.SDK_INT >= 23) {
            android.net.Network net = cm.getActiveNetwork();
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        }
        android.net.NetworkInfo info = cm.getActiveNetworkInfo();
        return info != null && info.isConnected();
    }

    /** 无网络或连接 PC Agent 超时：备份在线队列并切换为本地音乐（不低于所选档位）。 */
    private void enterOfflineMode(String reason) {
        main.post(() -> {
            if (offlineMode) return;
            if (!hasOnlineBackup && !queue.isEmpty()) {
                onlineQueueBackup = new ArrayList<>(queue);
                onlineIndexBackup = Math.max(0, Math.min(index, queue.size() - 1));
                onlineTitleBackup = queueTitle;
                hasOnlineBackup = true;
            }
            loadLocalSongs();
            List<Song> locals = localSongs;
            if (locals.isEmpty()) {
                Api.log("offline switch skipped, no local songs: " + reason);
                notifyError("无网络或服务器超时，且本地无已下载音乐");
                return;
            }
            offlineMode = true;
            localInterleave = false;
            serverFailStreak = 0;
            serverSuccessStreak = 0;
            Api.log("offline mode entered: " + reason + " · locals=" + locals.size());
            cancelGapless();
            cancelWatchdog();
            queue = new ArrayList<>(locals);
            index = 0;
            queueTitle = "本地音乐（离线）";
            saveState();
            startOfflineProbe();
            notifyError("无网络或服务器超时，已切换本地音乐播放");
            play(0);
        });
    }

    /** 后台探测到服务器恢复：切回在线队列并从断点继续。 */
    private void exitOfflineMode() {
        main.post(() -> {
            if (!offlineMode) return;
            offlineMode = false;
            cancelOfflineProbe();
            if (!hasOnlineBackup || onlineQueueBackup.isEmpty()) {
                Api.log("offline recovered but no online queue backup");
                return;
            }
            List<Song> restored = new ArrayList<>(onlineQueueBackup);
            int idx = Math.max(0, Math.min(onlineIndexBackup, restored.size() - 1));
            String title = onlineTitleBackup;
            onlineQueueBackup = new ArrayList<>();
            onlineIndexBackup = 0;
            onlineTitleBackup = "";
            hasOnlineBackup = false;
            cancelGapless();
            cancelWatchdog();
            queue = restored;
            queueTitle = title;
            Api.log("offline recovered: back to online queue " + queue.size() + " at " + idx);
            notifyError("服务器已恢复，已切回在线播放");
            play(idx, 0);
        });
    }

    private void startOfflineProbe() {
        cancelOfflineProbe();
        offlineProbe = new Runnable() {
            @Override public void run() {
                if (!offlineMode) return;
                new Thread(() -> {
                    boolean ok = isNetworkAvailable() && Api.reachable(PlaybackService.this, 5000L);
                    if (ok) {
                        Api.log("offline probe: server reachable");
                        exitOfflineMode();
                    } else {
                        main.postDelayed(this, OFFLINE_PROBE_MS);
                    }
                }, "offline-probe").start();
            }
        };
        main.postDelayed(offlineProbe, OFFLINE_PROBE_MS);
    }

    private void cancelOfflineProbe() {
        if (offlineProbe != null) {
            main.removeCallbacks(offlineProbe);
            offlineProbe = null;
        }
    }

    /** 返回队列中已有本地音频的首个位置，供服务器断连时立即降级播放。 */
    private int firstLocalIndex() {
        Map<String, String> map = localFileMap;
        for (int i = 0; i < queue.size(); i++) {
            Song s = queue.get(i);
            if (s == null) continue;
            if (s.id.startsWith("local:") || map.containsKey(localFileName(s))) return i;
        }
        return -1;
    }

    private void saveState() {
        if (queue == null || queue.isEmpty()) return;
        Prefs.savePlayback(this, queue, index, positionMs(), queueTitle);
    }

    private void cancelWatchdog() {
        if (watchdog != null) {
            main.removeCallbacks(watchdog);
            watchdog = null;
        }
    }

    private void fetchBadIds() {
        try {
            JSONObject o = Api.getJson(this, "car/unplayable", null);
            Set<String> ids = new HashSet<>();
            org.json.JSONArray arr = Api.array(o, "items");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item != null) {
                    String id = item.optString("id", "");
                    if (!id.isEmpty()) ids.add(id);
                }
            }
            synchronized (badIds) {
                badIds.clear();
                badIds.addAll(ids);
            }
            badLoaded = true;
            Api.log("unplayable synced: " + ids.size());
        } catch (Exception e) {
            Api.log("unplayable sync failed: " + e.getMessage());
        }
    }

    private void loadBadIds() {
        badFetch = io.submit(this::fetchBadIds);
    }

    private void ensureBadIdsLoaded() {
        if (badLoaded) return;
        Future<?> f = badFetch;
        if (f == null) f = io.submit(this::fetchBadIds);
        try { f.get(2, TimeUnit.SECONDS); } catch (Exception ignored) {}
    }

    private boolean markBadOnAgent(final Song s, final String reason) {
        if (s == null || s.id.isEmpty() || s.isLocal()) return false;
        synchronized (badIds) {
            if (!badIds.add(s.id)) return false;
        }
        notifyBadChanged();
        io.execute(() -> {
            try {
                Map<String, String> p = params("id", s.id);
                p.put("name", s.name);
                p.put("artist", s.artist);
                p.put("reason", reason);
                Api.getJson(this, "car/mark_bad", p);
            } catch (Exception ignored) {}
        });
        return true;
    }

    public boolean isBad(Song s) {
        if (s == null || s.id.isEmpty()) return false;
        synchronized (badIds) { return badIds.contains(s.id); }
    }

    private void notifyBadChanged() {
        main.post(() -> { for (Callback cb : callbacks) cb.onBadChanged(); });
    }

    private static boolean isConnectionFailure(String reason) {
        if (reason == null) return false;
        String r = reason.toLowerCase();
        return r.contains("unable to resolve host") || r.contains("failed to connect")
                || r.contains("connection refused") || r.contains("timed out")
                || r.contains("timeout") || r.contains("network is unreachable")
                || r.contains("socket");
    }

    /** 预加载失败：永久错误立即标注；网络/DNS 故障合并为一次连接异常，不按歌曲数累计。 */
    private boolean onPrefetchFailure(Song s, String reason, boolean permanent) {
        if (permanent) markBadOnAgent(s, reason);
        if (isConnectionFailure(reason)) {
            long now = System.currentTimeMillis();
            boolean notify;
            synchronized (prefetchLock) {
                notify = now - lastNetFailToastAt >= NET_FAIL_COOLDOWN_MS;
                if (notify) lastNetFailToastAt = now;
                prefetchFailStreak = 0;
            }
            Api.log("prefetch network fail: " + s.name + " · " + reason + (notify ? " · toast" : ""));
            if (notify) notifyError("网络连接异常，暂时无法加载歌曲");
            return false;
        }
        boolean reached;
        synchronized (prefetchLock) {
            prefetchFailStreak++;
            reached = prefetchFailStreak >= PREFETCH_FAIL_LIMIT;
            if (reached) prefetchFailStreak = 0;
        }
        Api.log("prefetch fail (" + (reached ? PREFETCH_FAIL_LIMIT : prefetchFailStreak)
                + "/" + PREFETCH_FAIL_LIMIT + "): " + s.name + " · " + reason + " permanent=" + permanent);
        if (reached) notifyError("连续 5 首歌曲无法加载，已跳过");
        return !reached;
    }

    private void resetPrefetchFailStreak() {
        synchronized (prefetchLock) { prefetchFailStreak = 0; }
    }

    private void unmarkBadOnAgent(final Song s) {
        if (s == null || s.id.isEmpty() || s.isLocal()) return;
        io.execute(() -> {
            try {
                Api.getJson(this, "car/unmark_bad", params("id", s.id));
            } catch (Exception ignored) {}
        });
    }

    public void playPause() {
        if (queue.isEmpty()) {
            notifyError("请先在设置中选择歌曲类别");
            return;
        }
        if (current() == null) {
            play(0);
        } else if (playing) {
            pause();
        } else {
            play(index);
        }
    }

    public void pause() {
        pausedByFocus = false;
        duckedByFocus = false;
        uiSwitchedToNext = false;
        cancelFadeIn();
        cancelGapless();
        cancelWatchdog();
        try {
            if (player.isPlaying()) player.pause();
        } catch (Exception ignored) {}
        playing = false;
        saveState();
        updateSession();
        notifyPlayState();
    }

    public void refreshBadIds() {
        badLoaded = false;
        loadBadIds();
    }

    /** 乱序模式：把当前歌曲放首位，其余索引一次性 Fisher-Yates 洗牌，得到确定的播放顺序。 */
    private void rebuildShuffleOrder(int currentIdx) {
        shuffleOrder.clear();
        int n = queue.size();
        if (n <= 0) { shuffleCursor = -1; return; }
        List<Integer> rest = new ArrayList<>();
        for (int i = 0; i < n; i++) if (i != currentIdx) rest.add(i);
        Collections.shuffle(rest);
        shuffleOrder.add(Math.max(0, Math.min(n - 1, currentIdx)));
        shuffleOrder.addAll(rest);
        shuffleCursor = 0;
    }

    /** 查看乱序表中的下一首（不推进游标），一轮结束后重新洗牌。 */
    private int peekShuffleNext() {
        if (queue.size() <= 1) return -1;
        if (shuffleOrder.isEmpty() || shuffleCursor < 0 || shuffleCursor >= shuffleOrder.size() - 1) {
            rebuildShuffleOrder(index);
        }
        return shuffleCursor + 1 < shuffleOrder.size() ? shuffleOrder.get(shuffleCursor + 1) : -1;
    }

    private void advanceShuffle(int chosenIdx) {
        if (shuffleOrder.isEmpty() || shuffleCursor < 0) return;
        int nextPos = shuffleCursor + 1;
        if (nextPos < shuffleOrder.size() && shuffleOrder.get(nextPos) == chosenIdx) {
            shuffleCursor = nextPos;
            return;
        }
        int pos = shuffleOrder.indexOf(chosenIdx);
        if (pos > shuffleCursor) shuffleCursor = pos;
        else rebuildShuffleOrder(chosenIdx);
    }

    /** 选出下一首可播索引（不推进乱序游标），供 next() 与 preloadNext() 共用。 */
    private int findNextPlayableIndex() {
        int n = queue.size();
        if (n <= 1) return -1;
        if (Prefs.playMode(this) == Prefs.MODE_SHUFFLE && !localInterleave) {
            for (int step = 0; step < n; step++) {
                int cand = peekShuffleNext();
                if (cand < 0) return -1;
                Song s = queue.get(cand);
                if (cand == index || s == null || s.id.isEmpty()) {
                    advanceShuffle(cand);
                    continue;
                }
                synchronized (badIds) {
                    if (!badIds.contains(s.id)) return cand;
                }
                advanceShuffle(cand);
            }
            return -1;
        }
        int start = (index + 1) % n;
        for (int k = 0; k < n; k++) {
            int i = (start + k) % n;
            if (i == index) continue;
            Song s = queue.get(i);
            if (s == null || s.id.isEmpty()) continue;
            synchronized (badIds) {
                if (!badIds.contains(s.id)) return i;
            }
        }
        return -1;
    }

    /** 按当前播放模式列出后续最多 limit 首可播歌曲（第二首、第三首…），乱序沿用固定洗牌表。 */
    private List<Integer> upcomingPlayableIndices(int limit) {
        List<Integer> out = new ArrayList<>();
        int n = queue.size();
        if (n <= 1 || limit <= 0) return out;
        Set<Integer> seen = new HashSet<>();
        seen.add(index);
        if (Prefs.playMode(this) == Prefs.MODE_SHUFFLE && !localInterleave) {
            if (shuffleOrder.isEmpty() || shuffleCursor < 0) rebuildShuffleOrder(index);
            if (shuffleCursor >= shuffleOrder.size() - 1) rebuildShuffleOrder(index);
            for (int pos = shuffleCursor + 1; pos < shuffleOrder.size() && out.size() < limit; pos++) {
                int cand = shuffleOrder.get(pos);
                if (cand < 0 || cand >= n || !seen.add(cand)) continue;
                Song s = queue.get(cand);
                if (s == null || s.id.isEmpty()) continue;
                synchronized (badIds) {
                    if (!badIds.contains(s.id)) out.add(cand);
                }
            }
        } else {
            for (int k = 1; k < n && out.size() < limit; k++) {
                int cand = (index + k) % n;
                Song s = queue.get(cand);
                if (s == null || s.id.isEmpty()) continue;
                synchronized (badIds) {
                    if (!badIds.contains(s.id)) out.add(cand);
                }
            }
        }
        return out;
    }

    /** 与 prev() 共用的上一首索引：乱序模式按固定洗牌表回退，其余模式按队列倒序。 */
    private int findPrevPlayableIndex() {
        int n = queue.size();
        if (n <= 1) return -1;
        if (Prefs.playMode(this) == Prefs.MODE_SHUFFLE && !localInterleave) {
            if (shuffleOrder.isEmpty() || shuffleCursor <= 0) return -1;
            for (int pos = shuffleCursor - 1; pos >= 0; pos--) {
                int cand = shuffleOrder.get(pos);
                if (cand < 0 || cand >= n || cand == index) continue;
                Song s = queue.get(cand);
                if (s == null || s.id.isEmpty()) continue;
                synchronized (badIds) {
                    if (!badIds.contains(s.id)) return cand;
                }
            }
            return -1;
        }
        for (int k = 1; k < n; k++) {
            int cand = (index - k + n) % n;
            if (cand == index) continue;
            Song s = queue.get(cand);
            if (s == null || s.id.isEmpty()) continue;
            synchronized (badIds) {
                if (!badIds.contains(s.id)) return cand;
            }
        }
        return -1;
    }

    public void setPlayMode(int mode) {
        Prefs.playMode(this, mode);
        refreshBadIds();
        if (mode == Prefs.MODE_SHUFFLE) rebuildShuffleOrder(index);
        // 播放模式改变时作废旧模式下已选好的预载歌曲，按新模式重新安排
        cancelGapless();
        scheduleGapless(playGeneration, current());
    }

    public void next() {
        int target = findNextPlayableIndex();
        if (target < 0) return;
        Song targetSong = target < queue.size() ? queue.get(target) : null;
        // 手动点下一曲时若目标与已就绪的无缝预载播放器一致，直接提升，省去重新建流与缓冲
        if (nextPrepared && nextPlayer != null && nextSong != null
                && target == nextIndex && targetSong != null && nextSong.id.equals(targetSong.id)) {
            promoteNext(playGeneration);
            return;
        }
        play(target);
    }

    public void prev() {
        int target = findPrevPlayableIndex();
        if (target >= 0) play(target);
    }

    private void play(int i) {
        play(i, 0);
    }

    private int findPlayableIndex(int from) {
        if (queue.isEmpty()) return -1;
        int n = queue.size();
        int start = (from % n + n) % n;
        for (int k = 0; k < n; k++) {
            int idx = (start + k) % n;
            Song s = queue.get(idx);
            if (s == null || s.id.isEmpty()) continue;
            synchronized (badIds) {
                if (!badIds.contains(s.id)) return idx;
            }
        }
        return -1;
    }

    private void play(int i, int seekMs) {
        if (queue.isEmpty()) return;
        if (!offlineMode) ensureBadIdsLoaded();
        int target = findPlayableIndex(i);
        if (target < 0) {
            cancelWatchdog();
            ready = false;
            playing = false;
            saveState();
            updateSession();
            notifyPlayState();
            notifyError("当前列表歌曲均在不可播放名单，请在 PC Agent 重检或清空");
            loadBadIds();
            return;
        }
        index = target;
        if (Prefs.playMode(this) == Prefs.MODE_SHUFFLE) {
            if (shuffleOrder.isEmpty()) rebuildShuffleOrder(index);
            else advanceShuffle(index);
        }
        pendingSeek = Math.max(0, seekMs);
        Song selected = queue.get(index);
        if (!selected.isLocal()) {
            String localUri = localFileMap.get(localFileName(selected));
            if (localUri != null) {
                selected = new Song(selected.id, selected.name, selected.artist, localUri);
                queue.set(index, selected);
            }
        }
        if (!offlineMode && !selected.isLocal() && !isNetworkAvailable()) {
            enterOfflineMode("无网络");
            return;
        }
        final Song s = selected;
        final int gen = ++playGeneration;
        ipSwitchRetries = 0;
        liked = false;
        initLocalSavePercent(s);
        lyrics = Lyrics.empty();
        notifySongChanged(s);
        notifyLyrics();
        notifyLike();
        saveState();
        ready = false;
        playing = false;
        pausedByFocus = false;
        duckedByFocus = false;
        uiSwitchedToNext = false;
        cancelFadeIn();
        applyPlaybackVolume(1f);
        cancelGapless();
        trimStartMs = 0;
        trimEndMs = 0;
        // 直接 reset 从 nextPlayer 提升而来的实例会抛 IllegalStateException，重建干净实例更稳
        recreatePlayer();
        updateSession();
        notifyPlayState();
        final String url = streamUrl(s);
        // 播放第一首时即让 PC 端与手机端同步预下载第二首、第三首与上一首（MP3、歌词、封面、trim）
        prefetchNeighbors();
        io.execute(() -> {
            int[] trim = trimFor(s, url);
            main.post(() -> {
                if (gen == playGeneration) {
                    trimStartMs = trim[0];
                    trimEndMs = trim[1];
                }
            });
            loadLyrics(s);
            checkLiked(s);
            precheckAndPlay(gen, s, url, seekMs);
        });
    }

    private void handlePlaybackFailure(final int gen, final Song s,
                                       final String reason, final boolean authError) {
        handlePlaybackFailure(gen, s, reason, authError, s != null && !s.isLocal());
    }

    private void handlePlaybackFailure(final int gen, final Song s,
                                       final String reason, final boolean authError,
                                       final boolean connectionError) {
        if (gen != playGeneration) return;
        Api.log("playback failure: " + (s == null ? "null" : s.id)
                + " · " + reason + " · connectionError=" + connectionError);
        cancelGapless();
        cancelWatchdog();
        ready = false;
        playing = false;
        updateSession();
        notifyPlayState();
        if (s == null || s.id.isEmpty()) return;
        if (authError) {
            notifyError("访问密钥无效，请在设置页检查 X-Player-Token");
            return;
        }
        if (s.isLocal()) {
            Api.log("local playback failed: " + s.localUri + " · " + reason);
            if (!s.id.startsWith("local:") && index >= 0 && index < queue.size()) {
                Song cur = queue.get(index);
                if (cur != null && s.id.equals(cur.id)) {
                    queue.set(index, new Song(s.id, s.name, s.artist, ""));
                }
            }
            if (skipStreak >= Math.max(1, queue.size())) {
                notifyError("本地歌曲连续播放异常，已暂停");
                saveState();
                return;
            }
            skipStreak++;
            notifyError("本地歌曲播放失败，即将播放下一曲");
            next();
            return;
        }
        if (connectionError) {
            if (!offlineMode && isConnectionFailure(reason)) {
                enterOfflineMode(reason);
                return;
            }
            onServerConnectionFail();
            int localIdx = firstLocalIndex();
            if (localIdx >= 0) {
                skipStreak = 0;
                notifyError("服务器连接失败，改播本地已下载音乐");
                play(localIdx);
                return;
            }
            if (skipStreak >= Math.min(queue.size(), 3)) {
                notifyError("无法连接服务器，且本地无已下载音乐，已暂停");
                saveState();
                return;
            }
        } else {
            // 连接/MediaPlayer 建立类异常不永久拉黑，仅跳曲重试
            if (!reason.startsWith("无法连接音频源")) {
                synchronized (badIds) { badIds.add(s.id); }
                markBadOnAgent(s, reason);
            }
            if (skipStreak >= queue.size()) {
                notifyError("连续多曲播放异常，已暂停，请在 PC Agent 重检");
                saveState();
                return;
            }
        }
        skipStreak++;
        notifyError(connectionError ? "服务器连接失败，尝试下一曲" : "该曲异常，即将播放下一曲");
        next();
    }

    private void startWatchdog(final int gen, final Song s) {
        cancelWatchdog();
        final int timeoutMs = s.isLocal() ? 10000 : 15000;
        watchdog = () -> {
            if (gen != playGeneration) return;
            Song cur = current();
            if (cur == null || !s.id.equals(cur.id)) return;
            int pos = 0;
            try { pos = player.getCurrentPosition(); } catch (Exception ignored) {}
            // 播放中途域名 IP 变化时立即用新 IP 续播当前曲，不等下一次切歌才恢复
            if (!s.isLocal() && ipSwitchRetries < 2) {
                String before = Api.currentIp();
                boolean refreshed = Api.refreshHost(this, null);
                if (refreshed && !before.isEmpty() && !before.equals(Api.currentIp())) {
                    ipSwitchRetries++;
                    Api.log("watchdog ip changed -> retry " + Api.currentIp() + " at " + pos + "ms");
                    cancelGapless();
                    cancelWatchdog();
                    try { player.reset(); } catch (Exception ignored) {}
                    startPlayback(gen, s, streamUrl(s), pos);
                    return;
                }
            }
            cancelGapless();
            try { player.reset(); } catch (Exception ignored) {}
            if (!s.isLocal()) {
                enterOfflineMode("服务器 15 秒无响应");
                return;
            }
            handlePlaybackFailure(gen, s, (timeoutMs / 1000) + " 秒无响应", false, false);
        };
        main.postDelayed(watchdog, timeoutMs);
    }

    private static final class PrecheckResult {
        String reason;
        boolean authError;
        boolean connectionError;
        boolean cacheError;
    }

    /** HEAD 预检在线音频是否可播，返回原因与错误分类；本地歌曲直接返回无错误。 */
    private PrecheckResult precheckAudio(Song s, String url) {
        return precheckAudio(s, url, true);
    }

    private PrecheckResult precheckAudio(Song s, String url, boolean allowRetry) {
        PrecheckResult r = new PrecheckResult();
        if (s.isLocal()) return r;
        try (Response resp = Api.clientForSave(this).newCall(
                new Request.Builder().url(url).head().build()).execute()) {
            String ct = resp.header("Content-Type", "");
            if (!resp.isSuccessful() || ct == null || !ct.contains("audio")) {
                String body = resp.body() == null ? "" : resp.body().string();
                r.reason = describeAudioError(resp.code(), body);
                r.authError = resp.code() == 401;
                // 502 是电脑端重新缓存 MP3 失败（清空缓存后的冷启动高发），不是服务器断连，也不应把歌曲拉黑
                r.cacheError = resp.code() == 502;
                r.connectionError = resp.code() >= 500 && !r.cacheError;
            }
        } catch (Exception e) {
            if (allowRetry && Api.refreshHost(this, e)) {
                return precheckAudio(s, streamUrl(s), false);
            }
            r.reason = "无法连接音频源: " + e.getMessage();
            r.connectionError = true;
        }
        return r;
    }

    private void precheckAndPlay(int gen, Song s, String url, int seekMs) {
        if (s.isLocal()) {
            main.post(() -> {
                if (gen != playGeneration || current() == null || !s.id.equals(current().id)) return;
                startPlayback(gen, s, s.localUri, seekMs);
            });
            return;
        }
        PrecheckResult pc = precheckAudio(s, url);
        // HEAD 预检内部可能因连接异常刷新过域名 IP，建流必须使用刷新后的最新 URL
        final String freshUrl = streamUrl(s);
        final String err = pc.reason;
        final boolean isAuthError = pc.authError;
        final boolean isConnectionError = pc.connectionError;
        final boolean isCacheError = pc.cacheError;
        main.post(() -> {
            if (gen != playGeneration || current() == null || !s.id.equals(current().id)) return;
            if (err != null) {
                if (isCacheError) {
                    handleCacheFailure(gen, s, err);
                } else if (isConnectionError && !offlineMode && isConnectionFailure(err)) {
                    enterOfflineMode(err);
                } else {
                    handlePlaybackFailure(gen, s, err, isAuthError, isConnectionError);
                }
                return;
            }
            onServerOk();
            startPlayback(gen, s, freshUrl, seekMs);
        });
    }

    /** PC 端冷缓存失败：跳过该曲且不加入不可播放名单、不触发连接失败穿插。 */
    private void handleCacheFailure(final int gen, final Song s, final String reason) {
        if (gen != playGeneration) return;
        cancelGapless();
        cancelWatchdog();
        ready = false;
        playing = false;
        updateSession();
        notifyPlayState();
        Api.log("cache failure: " + (s == null ? "null" : s.id) + " · " + reason);
        skipStreak++;
        notifyError(reason);
        next();
    }

    private String describeAudioError(int code, String body) {
        String msg = "";
        try { msg = new JSONObject(body).optString("msg", ""); } catch (Exception ignored) {}
        if (code == 422) return "该曲无完整 MP3 音源（VIP/试听或非 MP3），已自动跳过";
        if (code == 401) return "访问密钥无效，请在设置页检查 X-Player-Token";
        if (code == 502) return "电脑端缓存失败：" + (msg.isEmpty() ? "请查看 PC Agent" : msg);
        return "音频不可用（HTTP " + code + "）" + (msg.isEmpty() ? "" : " · " + msg);
    }

    private void startPlayback(final int gen, final Song s, String url, int seekMs) {
        activePlaybackGen = gen;
        ready = false;
        // seekMs 为文件绝对时间；无指定起点时落到 trimStartMs，跳过头部的静音/前奏
        pendingSeek = seekMs > 0 ? Math.max(0, seekMs) : Math.max(0, trimStartMs);
        try {
            player.reset();
            if (s.isLocal()) {
                player.setDataSource(this, Uri.parse(url));
            } else {
                player.setDataSource(url);
            }
            startWatchdog(gen, s);
            player.prepareAsync();
        } catch (Exception e) {
            Api.log((s.isLocal() ? "local play failed: " : "stream play failed: ")
                    + url + " · " + e.getClass().getSimpleName() + " · " + e.getMessage());
            if (!s.isLocal()) {
                String before = Api.currentIp();
                boolean refreshed = Api.refreshHost(this, e);
                if (refreshed && !before.isEmpty() && !before.equals(Api.currentIp())
                        && ipSwitchRetries < 2) {
                    ipSwitchRetries++;
                    Api.log("stream play retry with new ip: " + Api.currentIp());
                    startPlayback(gen, s, streamUrl(s), seekMs);
                    return;
                }
            }
            // 流建立失败多为网络/MediaPlayer 状态异常，不能当作歌曲不可播放永久拉黑
            consecutiveSetupFails++;
            if (consecutiveSetupFails >= 3) {
                cancelGapless();
                cancelWatchdog();
                ready = false;
                playing = false;
                updateSession();
                notifyPlayState();
                notifyError("播放器连续异常，已暂停，请重试");
                saveState();
                return;
            }
            recreatePlayer();
            handlePlaybackFailure(gen, s, "无法连接音频源: " + e.getMessage(), false, !s.isLocal());
        }
    }

    /** 按三档模式计算有效区间；静音 trim 与歌词 trim 分开算，互不覆盖。 */
    private int[] trimFor(Song s, String url) {
        if (s == null || s.id.isEmpty()) return new int[]{0, 0};
        int mode = Prefs.gaplessMode(this);
        if (mode == Prefs.GAPLESS_OFF) return new int[]{0, 0};
        if (mode == Prefs.GAPLESS_LYRICS) {
            int[] lyric = lyricTrimFor(s);
            if (lyric != null) return lyric;
        }
        int[] cached = LocalMusic.readTrim(this, s);
        if (cached != null) return cached;
        fetchTrimFromAgent(s);
        cached = LocalMusic.readTrim(this, s);
        return cached != null ? cached : new int[]{0, 0};
    }

    /** 录音棚、制作/发行公司等署名关键词：出现在行内任意位置都算元信息，仅影响裁剪边界。 */
    private static final String[] LYRIC_META_ANYWHERE = {
            "录音棚", "录音室", "录音师", "录音工程师", "音乐制作", "制作公司", "制作人",
            "出品公司", "发行公司", "发行方", "版权所有", "音乐总监", "词/曲", "词曲",
            "recording studio", "sound designer", "mixed by", "mastered by",
            "produced by", "written by", "lyrics by", "composed by", "arranged by"
    };

    /** 行首元信息前缀：短词只在行首匹配，避免误伤含「鼓」「制作」等字的正常歌词。 */
    private static final String[] LYRIC_META_PREFIXES_CN = {
            "作词", "作曲", "编曲", "监制", "制作", "混音", "母带", "录音",
            "弦乐", "和声", "配唱", "吉他", "贝斯", "鼓", "键盘",
            "出品", "发行", "版权", "整理", "翻译", "企划", "统筹", "宣传",
            "纯音乐", "前奏", "间奏", "尾奏"
    };

    private static final String[] LYRIC_META_PREFIXES_EN = {
            "intro", "outro", "interlude", "instrumental",
            "lyrics", "lyric", "composer", "composed", "arranger", "arranged",
            "producer", "produced", "mixed", "mastered", "written", "recorded", "op", "sp"
    };

    private static boolean isLyricMetadata(String text) {
        String t = text == null ? "" : text.trim().toLowerCase();
        if (t.isEmpty()) return true;
        for (String k : LYRIC_META_ANYWHERE) {
            if (t.contains(k)) return true;
        }
        for (String p : LYRIC_META_PREFIXES_CN) {
            if (t.startsWith(p)) return true;
        }
        for (String p : LYRIC_META_PREFIXES_EN) {
            if (!t.startsWith(p)) continue;
            // 纯英文短前缀要求后接空白或标点，避免把 "Introduce..." 之类歌词误判为元信息
            if (p.matches("[a-z]+") && t.length() > p.length()) {
                char c = t.charAt(p.length());
                if (!Character.isWhitespace(c) && c != ':' && c != '：'
                        && c != '-' && c != '/' && c != '(' && c != '[') continue;
            }
            return true;
        }
        return false;
    }

    /** 按首尾实际演唱歌词各减 2 秒/加 3 秒；无有效歌词返回 null 以回退静音 trim。 */
    private int[] lyricTrimFor(Song s) {
        String text = LocalMusic.readLyrics(this, s);
        if (text.isEmpty()) {
            String serverId = LocalMusic.resolveSongId(this, s);
            if (serverId.isEmpty()) return null;
            try {
                JSONObject o = Api.getJson(this, "car/lyric", params("id", serverId));
                text = Api.string(o, "lrc.lyric");
                if (text.isEmpty()) text = Api.string(o, "yrc.lyric");
                if (!text.isEmpty()) LocalMusic.saveLyrics(this, s, text);
            } catch (Exception e) {
                Api.log("lyric trim fetch failed: " + e.getMessage());
                return null;
            }
        }
        if (text.isEmpty()) return null;
        Lyrics parsed = Lyrics.parse(text);
        int first = -1;
        int last = -1;
        for (int i = 0; i < parsed.size(); i++) {
            if (isLyricMetadata(parsed.at(i))) continue;
            if (first < 0) first = i;
            last = i;
        }
        if (first < 0) return null;
        int a = (int) Math.max(0, parsed.timeAt(first) - LYRIC_INTRO_LEAD_MS);
        int b = (int) (parsed.timeAt(last) + LYRIC_OUTRO_TAIL_MS);
        return b > a ? new int[]{a, b} : null;
    }

    /** 本地没有 trim 时从 PC 端取回并落盘，供本地优先播放直接使用。 */
    private void fetchTrimFromAgent(Song s) {
        if (s == null || s.isLocal() || s.id.isEmpty() || LocalMusic.readTrim(this, s) != null) return;
        try {
            JSONObject o = Api.getJson(this, "car/trim", params("id", s.id));
            if (o.optBoolean("ready")) {
                int a = o.optInt("startMs");
                int b = o.optInt("endMs");
                if (b > a) LocalMusic.saveTrim(this, s, a, b);
            }
        } catch (Exception e) {
            Api.log("trim fetch failed: " + e.getMessage());
        }
    }

    /** 让 PC Agent 提前下载下一首 MP3 并后台计算 trim，不阻塞当前播放。 */
    private void prefetchOnAgent(Song s) {
        prefetchIo.execute(() -> prefetchOnAgentNow(s));
    }

    private void prefetchOnAgentNow(Song s) {
        if (s == null || s.isLocal() || s.id.isEmpty()) return;
        Map<String, String> p = params("id", s.id);
        p.put("name", s.name);
        p.put("artist", s.artist);
        try { Api.getJson(this, "car/prefetch", p); }
        catch (Exception e) { Api.log("prefetch failed: " + e.getMessage()); }
    }

    /** 手机端同样在播放第一首时预下载邻曲：复用本地保存机制，同时同步 PC 端 trim。 */
    private void prefetchLocal(Song s) {
        prefetchIo.execute(() -> prefetchLocalNow(s));
    }

    private void prefetchLocalNow(Song s) {
        if (s == null || s.id.isEmpty() || !Prefs.autoSave(this)) return;
        if (Prefs.wifiOnly(this) && !isWifi()) return;
        try {
            saveSongLocal(s);
            fetchTrimFromAgent(s);
        } catch (Exception e) {
            Api.log("local prefetch failed: " + e.getMessage());
        }
    }

    /** 播放首曲即预载第二、第三首与上一首；候选失败立即标注并继续往后顺延，连续 5 首失败才提示。 */
    private void prefetchNeighbors() {
        if (offlineMode) return;
        resetPrefetchFailStreak();
        final int prevIdx = findPrevPlayableIndex();
        prefetchIo.execute(() -> {
            if (prevIdx >= 0 && prevIdx < queue.size()) {
                Song prev = withLocalUri(queue.get(prevIdx));
                prefetchOnAgentNow(prev);
                prefetchLocalNow(prev);
            }
            List<Integer> upcoming = upcomingPlayableIndices(queue.size());
            Set<String> seen = new HashSet<>();
            List<String> picked = new ArrayList<>();
            int ok = 0;
            for (int idx : upcoming) {
                if (ok >= 2) break;
                if (idx < 0 || idx >= queue.size()) continue;
                Song cand = withLocalUri(queue.get(idx));
                if (cand == null || cand.id.isEmpty() || !seen.add(cand.id) || isBad(cand)) continue;
                PrecheckResult pc = precheckAudio(cand, streamUrl(cand));
                if (pc.reason != null) {
                    boolean permanent = !pc.connectionError && !pc.cacheError && !pc.authError;
                    if (!onPrefetchFailure(cand, pc.reason, permanent)) break;
                    continue;
                }
                prefetchOnAgentNow(cand);
                prefetchLocalNow(cand);
                resetPrefetchFailStreak();
                picked.add(cand.name);
                ok++;
            }
            Api.log("prefetch neighbors: " + picked);
        });
    }

    private void cancelTimersOnly() {
        if (preloadTimer != null) {
            main.removeCallbacks(preloadTimer);
            preloadTimer = null;
        }
        if (endTimer != null) {
            main.removeCallbacks(endTimer);
            endTimer = null;
        }
        if (crossfadeTimer != null) {
            main.removeCallbacks(crossfadeTimer);
            crossfadeTimer = null;
        }
        if (fadeStartTimer != null) {
            main.removeCallbacks(fadeStartTimer);
            fadeStartTimer = null;
        }
        if (prewarmTimer != null) {
            main.removeCallbacks(prewarmTimer);
            prewarmTimer = null;
        }
        if (waitNextTimer != null) {
            main.removeCallbacks(waitNextTimer);
            waitNextTimer = null;
        }
        if (restoreVolumeTick != null) {
            main.removeCallbacks(restoreVolumeTick);
            restoreVolumeTick = null;
        }
        cancelCrossfade();
    }

    /** 取消淡化状态但不复位旧播放器音量，避免切歌释放前突跳产生爆音。 */
    private void cancelCrossfade() {
        crossfadeRunning = false;
        fadeOutActive = false;
        fadeInActive = false;
        main.removeCallbacks(fadeVolumeTick);
    }

    private void releaseNextPlayerOnly() {
        MediaPlayer np = nextPlayer;
        nextPlayer = null;
        nextPrepared = false;
        nextSong = null;
        nextIndex = -1;
        nextTrimStartMs = 0;
        nextTrimEndMs = 0;
        if (np != null) {
            // 必须先解除与当前播放器的关联，否则释放 np 可能让主播放器进入不可恢复状态
            try { if (player != null) player.setNextMediaPlayer(null); } catch (Exception ignored) {}
            try { np.setOnPreparedListener(null); np.setOnCompletionListener(null); np.setOnErrorListener(null); } catch (Exception ignored) {}
            try { np.release(); } catch (Exception ignored) {}
        }
    }

    /** MediaPlayer 建立数据源失败或媒体服务死亡后，重建实例而不是复用可能已损坏的播放器。 */
    private void recreatePlayer() {
        cancelGapless();
        MediaPlayer old = player;
        player = null;
        if (old != null) {
            try {
                old.setOnPreparedListener(null);
                old.setOnCompletionListener(null);
                old.setOnErrorListener(null);
                old.setNextMediaPlayer(null);
                old.reset();
            } catch (Exception ignored) {}
            try { old.release(); } catch (Exception ignored) {}
        }
        MediaPlayer np = new MediaPlayer();
        np.setAudioStreamType(AudioManager.STREAM_MUSIC);
        np.setOnPreparedListener(preparedListener);
        np.setOnCompletionListener(completionListener);
        np.setOnErrorListener(errorListener);
        player = np;
    }

    /** 作废无缝预载与淡化：绝不把已淡下的当前歌音量拉回 1，避免「停一下又放当前歌」的回弹。 */
    private void cancelGapless() {
        cancelTimersOnly();
        releaseNextPlayerOnly();
    }

    /** 返回 {淡出毫秒, 淡进毫秒, 重叠毫秒}：淡出保留完整设置时长，重叠封顶 2 秒。 */
    private long[] effectiveFades() {
        long out = Prefs.fadeOutSec(this) * 1000L;
        long in = Prefs.fadeInSec(this) * 1000L;
        long overlap = (out > 0 && in > 0) ? Math.min(MAX_OVERLAP_MS, Math.max(out, in)) : 0L;
        return new long[]{out, in, overlap};
    }

    /** 以切歌点为唯一终点安排预载、淡出起点与重叠起点；淡化完成后才 promoteNext。 */
    private void scheduleGapless(int gen, Song s) {
        cancelTimersOnly();
        if (!playing || player == null || s == null) return;
        if (Prefs.playMode(this) == Prefs.MODE_SINGLE) return;
        int pos;
        int end;
        try {
            pos = player.getCurrentPosition();
            end = trimEndMs > trimStartMs ? trimEndMs : player.getDuration();
        } catch (Exception e) {
            return;
        }
        if (end <= 0) return;
        int mode = Prefs.gaplessMode(this);
        long cutLead = (mode == Prefs.GAPLESS_OFF) ? 0L
                : ((trimEndMs > trimStartMs) ? GAPLESS_CUT_LEAD_MS : NO_TRIM_CUT_LEAD_MS);
        long remain = Math.max(0, end - pos - cutLead);
        long[] fades = effectiveFades();
        long outMs = fades[0], inMs = fades[1], overlapMs = fades[2];
        // 靠近切歌点时立即预载，不等待最多 2 秒的延迟，给 HEAD 预检与缓冲留足时间
        long preloadDelay = remain <= outMs + 2500L ? 0L
                : Math.min(2000L, Math.max(0, remain - overlapMs - 1500L));
        preloadTimer = () -> {
            preloadTimer = null;
            preloadNext(gen);
        };
        main.postDelayed(preloadTimer, preloadDelay);
        if (outMs == 0 && inMs == 0) {
            endTimer = () -> {
                endTimer = null;
                promoteNext(gen);
            };
            main.postDelayed(endTimer, remain);
            return;
        }
        // 剩余时间不足完整淡出时压缩淡化窗口，保证淡到 0 时正好到达切歌点
        if (remain < outMs) {
            outMs = remain;
            overlapMs = Math.min(overlapMs, remain);
        }
        final long effectiveOutMs = outMs;
        long now = SystemClock.uptimeMillis();
        cutAt = now + remain;
        cutDeadlineAt = cutAt + 600L;
        fadeOutStartAt = cutAt - outMs;
        fadeOutEndAt = cutAt;
        fadeInStartAt = cutAt - overlapMs;
        fadeInEndAt = cutAt;
        if (overlapMs > 0) {
            // 重叠起点前 300ms 以 0 音量提前起播预热解码/缓冲，不推进可感知的歌词进度
            final long prewarmDelay = Math.max(0L, fadeInStartAt - now - 300L);
            prewarmTimer = () -> {
                prewarmTimer = null;
                if (gen != playGeneration || !playing || player == null) return;
                if (nextPlayer == null || !nextPrepared || nextPlayer.isPlaying()) return;
                setPlayerVolume(nextPlayer, 0f);
                try {
                    nextPlayer.start();
                    Api.log("crossfade prewarm: start 0-volume " + (cutAt - SystemClock.uptimeMillis()) + "ms before cut");
                } catch (Exception e) {
                    Api.log("crossfade prewarm failed: " + e.getMessage());
                }
            };
            main.postDelayed(prewarmTimer, prewarmDelay);
        }
        fadeStartTimer = () -> {
            fadeStartTimer = null;
            if (gen != playGeneration || !playing || player == null) return;
            // 预载未就绪绝不启动淡出，否则到切歌点无接棒播放器可提升，会回退并造成音量回弹
            if (nextPlayer == null || !nextPrepared || nextSong == null) {
                Api.log("fade-out deferred: next preload not ready · remain=" + Math.max(0L, cutAt - SystemClock.uptimeMillis()) + "ms");
                waitForNextReady(gen, s);
                return;
            }
            crossfadeRunning = true;
            fadeOutActive = effectiveOutMs > 0;
            startFadeTick();
            if (effectiveOutMs > 0) Api.log("fade-out started: " + effectiveOutMs + "ms · cut in " + (cutAt - SystemClock.uptimeMillis()) + "ms");
        };
        main.postDelayed(fadeStartTimer, Math.max(0L, fadeOutStartAt - now));
        if (overlapMs > 0) {
            scheduleCrossfadeStart(gen, Math.max(0L, fadeInStartAt - now));
        }
    }

    /** 淡出起点前接棒未就绪：暂缓淡出并立即加速预载，就绪后按当前位置重算切歌点。 */
    private void waitForNextReady(final int gen, final Song s) {
        cancelTimersOnly();
        final long deadline = SystemClock.uptimeMillis() + 5000L;
        preloadNext(gen);
        waitNextTimer = new Runnable() {
            int tries = 0;
            @Override public void run() {
                waitNextTimer = null;
                if (gen != playGeneration || !playing || player == null) return;
                if (nextPlayer != null && nextPrepared && nextSong != null) {
                    Api.log("gapless wait done: " + nextSong.name);
                    scheduleGapless(gen, s);
                    return;
                }
                if (SystemClock.uptimeMillis() >= deadline) {
                    Api.log("gapless wait timeout: continue without fade-out");
                    restoreFadedVolume();
                    return;
                }
                if (++tries == 10) preloadNext(gen);
                waitNextTimer = this;
                main.postDelayed(this, 200L);
            }
        };
        main.postDelayed(waitNextTimer, 200L);
    }

    /** 从当前淡化音量线性恢复到主音量，避免取消淡化时突跳。 */
    private void restoreFadedVolume() {
        if (restoreVolumeTick != null) main.removeCallbacks(restoreVolumeTick);
        final float from = playerVolume;
        final long startAt = SystemClock.uptimeMillis();
        restoreVolumeTick = new Runnable() {
            @Override public void run() {
                if (!playing || player == null) {
                    restoreVolumeTick = null;
                    return;
                }
                float p = clamp01((float) (SystemClock.uptimeMillis() - startAt) / 400L);
                setPlayerVolume(player, from + (masterVolume - from) * p);
                if (p < 1f) main.postDelayed(this, 30L);
                else restoreVolumeTick = null;
            }
        };
        main.postDelayed(restoreVolumeTick, 0L);
    }

    private void startFadeTick() {
        main.removeCallbacks(fadeVolumeTick);
        main.postDelayed(fadeVolumeTick, 0);
    }

    private void scheduleCrossfadeStart(int gen, long delayMs) {
        crossfadeTimer = () -> {
            crossfadeTimer = null;
            if (gen != playGeneration || !playing || player == null) return;
            if ((nextPlayer == null || !nextPrepared) && cutAt - SystemClock.uptimeMillis() > 250L) {
                scheduleCrossfadeStart(gen, 250L);
                return;
            }
            startCrossfade(gen);
        };
        main.postDelayed(crossfadeTimer, delayMs);
    }

    /** 重叠起点：以 0 音量起播下一首并同步画面，淡入到切歌点恰好到 1，避免任何音量跳变。 */
    private void startCrossfade(int gen) {
        if (gen != playGeneration || !playing || player == null || nextPlayer == null || !nextPrepared) return;
        long[] fades = effectiveFades();
        if (fades[2] <= 0) return;
        cancelFadeIn();
        setPlayerVolume(nextPlayer, 0f);
        if (!nextPlayer.isPlaying()) {
            try {
                nextPlayer.start();
            } catch (Exception e) {
                Api.log("crossfade start failed: " + e.getMessage());
                return;
            }
        }
        fadeInActive = true;
        fadeInStartAt = SystemClock.uptimeMillis();
        fadeInEndAt = cutAt;
        crossfadeRunning = true;
        startFadeTick();
        final Song incoming = nextSong;
        if (incoming != null) {
            uiSwitchedToNext = true;
            lyrics = Lyrics.empty();
            notifySongChanged(incoming);
            notifyLyrics();
            updateSession();
            io.execute(() -> loadLyrics(incoming));
        }
        Api.log("crossfade started: out=" + fades[0] + "ms overlap=" + fades[2]
                + "ms · ui=" + (incoming == null ? "none" : incoming.name));
    }

    /** 按当前播放顺序预检并预载下一首；失败立即标注并顺延，连续 5 首失败才提示。 */
    private void preloadNext(int gen) {
        if (gen != playGeneration || !playing || player == null) return;
        final List<Integer> candidates = upcomingPlayableIndices(5);
        if (candidates.isEmpty()) return;
        io.execute(() -> {
            Set<String> seen = new HashSet<>();
            for (int idx : candidates) {
                if (gen != playGeneration || !playing || player == null) return;
                Song cand = idx >= 0 && idx < queue.size() ? queue.get(idx) : null;
                if (cand == null || cand.id.isEmpty() || !seen.add(cand.id) || isBad(cand)) continue;
                final Song s = withLocalUri(cand);
                final String url = streamUrl(s);
                prefetchOnAgentNow(s);
                PrecheckResult pc = precheckAudio(s, url);
                if (pc.reason != null) {
                    boolean permanent = !pc.connectionError && !pc.cacheError && !pc.authError;
                    if (!onPrefetchFailure(s, pc.reason, permanent)) return;
                    continue;
                }
                // HEAD 预检可能刚刷新过 IP，trim 查询与第二个 MediaPlayer 都必须用新 URL
                final String freshUrl = streamUrl(s);
                resetPrefetchFailStreak();
                final int[] trim = trimFor(s, freshUrl);
                main.post(() -> {
                    if (gen == playGeneration && playing && player != null) {
                        prepareNextPlayer(gen, idx, s, freshUrl, trim);
                    }
                });
                return;
            }
        });
    }

    private Song withLocalUri(Song s) {
        if (s == null || s.isLocal()) return s;
        String localUri = localFileMap.get(localFileName(s));
        return localUri == null ? s : new Song(s.id, s.name, s.artist, localUri);
    }

    /** 第二个 MediaPlayer 与当前播放器共享 AudioSession，使 EQ 与系统无缝切换同时生效。 */
    private void prepareNextPlayer(int gen, int idx, Song s, String url, int[] trim) {
        // 并发预载不得把已就绪的同曲接棒播放器拆掉，否则淡化中会突然丢失 nextPlayer
        if (nextPrepared && nextPlayer != null && nextSong != null && nextSong.id.equals(s.id)) return;
        releaseNextPlayerOnly();
        MediaPlayer np = new MediaPlayer();
        np.setAudioStreamType(AudioManager.STREAM_MUSIC);
        try {
            int sid = player.getAudioSessionId();
            if (sid > 0) np.setAudioSessionId(sid);
        } catch (Exception ignored) {}
        np.setOnPreparedListener(mp -> {
            if (gen != playGeneration || nextPlayer != mp) {
                try { mp.release(); } catch (Exception ignored) {}
                return;
            }
            try {
                int dur = mp.getDuration();
                if (dur > 0 && nextTrimEndMs > dur) nextTrimEndMs = dur;
                if (trim[0] > 0 && (dur <= 0 || trim[0] < dur)) mp.seekTo(trim[0]);
            } catch (Exception ignored) {}
            // 启用淡出/淡进时由定时器控制独立音量与起播点，不交给系统自动切换
            boolean fadesOff = Prefs.fadeOutSec(PlaybackService.this) == 0
                    && Prefs.fadeInSec(PlaybackService.this) == 0;
            if (fadesOff) {
                try { player.setNextMediaPlayer(mp); } catch (Exception ignored) {}
            }
            nextPrepared = true;
            Api.log("gapless preloaded: " + s.name);
        });
        np.setOnCompletionListener(completionListener);
        np.setOnErrorListener((mp, what, extra) -> {
            if (mp == nextPlayer) {
                Api.log("gapless preload error: " + s.name + " " + what + "/" + extra);
                cancelCrossfade();
                releaseNextPlayerOnly();
                restoreFadedVolume();
                if (!s.isLocal()) {
                    String before = Api.currentIp();
                    boolean refreshed = Api.refreshHost(this, null);
                    if (refreshed && !before.isEmpty() && !before.equals(Api.currentIp())
                            && ipSwitchRetries < 2) {
                        ipSwitchRetries++;
                        Api.log("gapless preload retry with new ip: " + Api.currentIp());
                        prepareNextPlayer(gen, idx, s, streamUrl(s), trim);
                        return true;
                    }
                }
                scheduleGapless(gen, current());
            } else {
                handlePlaybackFailure(gen, s, "播放异常（" + what + "/" + extra + "）", false);
            }
            return true;
        });
        try {
            if (s.isLocal()) np.setDataSource(this, Uri.parse(url));
            else np.setDataSource(url);
            nextPlayer = np;
            nextPrepared = false;
            nextSong = s;
            nextIndex = idx;
            nextTrimStartMs = trim[0];
            nextTrimEndMs = trim[1];
            np.prepareAsync();
        } catch (Exception e) {
            Api.log("gapless preload failed: " + e.getMessage());
            try { np.release(); } catch (Exception ignored) {}
            if (!s.isLocal()) {
                String before = Api.currentIp();
                boolean refreshed = Api.refreshHost(this, e);
                if (refreshed && !before.isEmpty() && !before.equals(Api.currentIp())
                        && ipSwitchRetries < 2) {
                    ipSwitchRetries++;
                    Api.log("gapless preload retry with new ip: " + Api.currentIp());
                    prepareNextPlayer(gen, idx, s, streamUrl(s), trim);
                }
            }
        }
    }

    /** 到达裁剪终点：把已预载的播放器提升为主播放器；若预载失败则回退常规切歌。 */
    private void promoteNext(int gen) {
        if (gen != playGeneration) return;
        MediaPlayer np = nextPlayer;
        Song s = nextSong;
        if (np == null || s == null) {
            cancelGapless();
            next();
            return;
        }
        boolean alreadyShown = uiSwitchedToNext;
        uiSwitchedToNext = false;
        cancelTimersOnly();
        // 先让接棒播放器出声再释放旧播放器，杜绝释放瞬间的无声空档
        boolean fadeInOnly = Prefs.fadeInSec(this) > 0 && Prefs.fadeOutSec(this) == 0;
        setPlayerVolume(np, fadeInOnly ? 0f : 1f);
        if (!np.isPlaying()) {
            try {
                np.start();
            } catch (Exception e) {
                handlePlaybackFailure(gen, s, "无缝切换失败: " + e.getMessage(), false, !s.isLocal());
                return;
            }
        }
        MediaPlayer old = player;
        old.setOnPreparedListener(null);
        old.setOnCompletionListener(null);
        old.setOnErrorListener(null);
        try { old.setNextMediaPlayer(null); } catch (Exception ignored) {}
        try { old.release(); } catch (Exception ignored) {}

        np.setOnPreparedListener(null);
        player = np;
        nextPlayer = null;
        nextPrepared = false;
        nextSong = null;
        index = nextIndex;
        if (Prefs.playMode(this) == Prefs.MODE_SHUFFLE) advanceShuffle(index);
        trimStartMs = nextTrimStartMs;
        trimEndMs = nextTrimEndMs;
        try {
            int dur = np.getDuration();
            if (dur > 0 && trimEndMs > dur) trimEndMs = dur;
        } catch (Exception ignored) {}
        nextIndex = -1;
        nextTrimStartMs = 0;
        nextTrimEndMs = 0;
        ready = true;
        skipStreak = 0;
        cancelWatchdog();
        if (badIds.remove(s.id)) unmarkBadOnAgent(s);
        if (!duckedByFocus) masterVolume = 1f;
        if (fadeInOnly) startFadeIn();
        playing = true;
        liked = false;
        initLocalSavePercent(s);
        if (!alreadyShown) {
            lyrics = Lyrics.empty();
            notifySongChanged(s);
            notifyLyrics();
        }
        notifyLike();
        saveState();
        updateSession();
        notifyPlayState();
        io.execute(() -> {
            loadLyrics(s);
            checkLiked(s);
            maybeSaveLocal(s);
        });
        scheduleGapless(gen, s);
    }

    private boolean isDisplayed(Song s) {
        Song d = displaySong();
        return s != null && d != null && s.id.equals(d.id);
    }

    private void loadLyrics(Song s) {
        String text = LocalMusic.readLyrics(this, s);
        if (!text.isEmpty()) {
            Lyrics parsed = Lyrics.parse(text);
            main.post(() -> {
                if (isDisplayed(s)) {
                    lyrics = parsed;
                    notifyLyrics();
                }
            });
            return;
        }
        if (offlineMode || !isNetworkAvailable()) return;
        String serverId = LocalMusic.resolveSongId(this, s);
        if (serverId.isEmpty()) return;
        try {
            JSONObject o = Api.getJson(this, "car/lyric", params("id", serverId));
            text = Api.string(o, "lrc.lyric");
            if (text.isEmpty()) text = Api.string(o, "yrc.lyric");
            if (!text.isEmpty()) LocalMusic.saveLyrics(this, s, text);
            Lyrics parsed = Lyrics.parse(text);
            main.post(() -> {
                if (isDisplayed(s)) {
                    lyrics = parsed;
                    notifyLyrics();
                }
            });
        } catch (Exception ignored) {}
    }

    /** 本地优先播放时歌曲带 localUri，但网易云数字 ID 仍可用于喜欢接口。 */
    private void checkLiked(Song s) {
        if (offlineMode || !isNetworkAvailable()) return;
        String serverId = LocalMusic.resolveSongId(this, s);
        if (serverId.isEmpty()) return;
        try {
            JSONObject o = Api.getJson(this, "car/isliked", params("id", serverId));
            final boolean foundFinal = o.optBoolean("liked", false);
            main.post(() -> {
                if (current() != null && s.id.equals(current().id)) {
                    liked = foundFinal;
                    notifyLike();
                }
            });
        } catch (Exception ignored) {}
    }

    public void toggleLike() {
        final Song s = current();
        if (s == null || s.id.isEmpty()) {
            notifyError("当前没有可喜欢的歌曲");
            return;
        }
        final String serverId = LocalMusic.resolveSongId(this, s);
        if (serverId.isEmpty()) {
            notifyError("当前没有可喜欢的歌曲");
            return;
        }
        final boolean target = !liked;
        liked = target;
        notifyLike();
        io.execute(() -> {
            try {
                Map<String, String> p = params("id", serverId);
                p.put("like", String.valueOf(target));
                JSONObject o = Api.getJson(this, "car/like", p);
                if (o.optInt("code", -1) != 200) {
                    main.post(() -> {
                        liked = !target;
                        notifyLike();
                        notifyError("喜欢操作失败，请确认桌面端登录态");
                    });
                }
            } catch (Exception e) {
                main.post(() -> {
                    liked = !target;
                    notifyLike();
                    notifyError("喜欢操作失败: " + e.getMessage());
                });
            }
        });
    }

    private void initLocalSavePercent(Song s) {
        localSavePercent = (s != null && (s.isLocal() || s.id.startsWith("local:")
                || Prefs.hasLocal(this, localFileName(s)))) ? 100 : 0;
    }

    /** 只上报当前歌曲的保存进度，避免邻曲预下载覆盖首页下载色块。 */
    private void reportLocalSave(Song s, int percent) {
        Song cur = current();
        if (s == null || cur == null || !s.id.equals(cur.id)) return;
        int value = Math.max(0, Math.min(100, percent));
        localSavePercent = value;
        main.post(() -> {
            for (Callback cb : callbacks) cb.onDownloadProgress(value);
        });
    }

    private void maybeSaveLocal(Song s) {
        if (!Prefs.autoSave(this) || s == null || s.id.isEmpty()) return;
        if (Prefs.wifiOnly(this) && !isWifi()) return;
        io.execute(() -> saveSongLocal(s));
    }

    /** 保存单首歌的 MP3、ID3 标签、歌词与封面；并发预下载时按文件名去重。 */
    private void saveSongLocal(Song s) {
        if (s == null || s.id.isEmpty()) return;
        final String name = localFileName(s);
        if (!savingLocalKeys.add(name)) return;
        try {
            final boolean hasMp3 = s.id.startsWith("local:")
                    || Prefs.hasLocal(this, name) || s.isLocal();
            final boolean hasLyrics = !LocalMusic.readLyrics(this, s).isEmpty();
            final boolean hasCover = LocalMusic.readCover(this, s) != null;
            if (hasMp3 && hasLyrics && hasCover) {
                reportLocalSave(s, 100);
                return;
            }
            if (!hasMp3) {
                if (offlineMode || !isNetworkAvailable()) return;
                String url = streamUrl(s);
                try (Response resp = Api.clientForSave(this).newCall(new Request.Builder().url(url).build()).execute()) {
                    ResponseBody body = resp.body();
                    if (!resp.isSuccessful() || body == null) return;
                    long total = body.contentLength();
                    ByteArrayOutputStream out = new ByteArrayOutputStream(
                            total > 0 ? (int) Math.min(total, 32 * 1024 * 1024) : 65536);
                    byte[] buf = new byte[16384];
                    long read = 0;
                    try (InputStream in = body.byteStream()) {
                        int n;
                        while ((n = in.read(buf)) >= 0) {
                            out.write(buf, 0, n);
                            read += n;
                            if (total > 0) {
                                reportLocalSave(s, (int) Math.min(99, read * 100 / total));
                            }
                        }
                    }
                    byte[] audioBytes = out.toByteArray();
                    if (audioBytes.length < 1024) return;
                    // 先落盘歌词与封面；MP3 由手机端补 ID3，FLAC 保留 PC Agent 写入的 VORBIS_COMMENT/PICTURE
                    saveLocalExtras(s, !hasLyrics, !hasCover);
                    final boolean flac = ".flac".equals(Prefs.qualityExt(this));
                    byte[] tagged = audioBytes;
                    if (!flac) {
                        String album = "";
                        String albumHeader = resp.header("X-NaviMusic-Album");
                        if (albumHeader != null && !albumHeader.isEmpty()) {
                            try { album = URLDecoder.decode(albumHeader, "UTF-8"); } catch (Exception ignored) {}
                        }
                        tagged = Mp3Tagger.tag(audioBytes, s.name, s.artist, album,
                                LocalMusic.readLyrics(this, s), LocalMusic.readCover(this, s));
                    }
                    if (Build.VERSION.SDK_INT >= 29) {
                        saveMediaStore(name, tagged);
                    } else {
                        savePublicFile(name, tagged);
                    }
                    Prefs.markLocal(this, name);
                    loadLocalSongs();
                    reportLocalSave(s, 100);
                } catch (Exception e) {
                    Api.log("save local failed: " + e.getMessage());
                    return;
                }
            } else {
                saveLocalExtras(s, !hasLyrics, !hasCover);
                reportLocalSave(s, 100);
            }
        } finally {
            savingLocalKeys.remove(name);
        }
    }

    /** 保存 MP3 时一并落盘歌词与封面，供离线播放直接读取。 */
    private void saveLocalExtras(Song s, boolean lyrics, boolean cover) {
        String serverId = LocalMusic.resolveSongId(this, s);
        if (serverId.isEmpty()) return;
        if (lyrics) {
            try {
                JSONObject o = Api.getJson(this, "car/lyric", params("id", serverId));
                String text = Api.string(o, "lrc.lyric");
                if (text.isEmpty()) text = Api.string(o, "yrc.lyric");
                LocalMusic.saveLyrics(this, s, text);
            } catch (Exception e) {
                Api.log("save local lyrics failed: " + e.getMessage());
            }
        }
        if (cover) {
            try {
                String url = Api.url(this, "car/cover?id=" + serverId);
                String token = Prefs.token(this);
                if (!token.isEmpty()) url += "&token=" + Uri.encode(token);
                try (Response resp = Api.clientForSave(this).newCall(
                        new Request.Builder().url(url).build()).execute()) {
                    String ct = resp.header("Content-Type", "");
                    if (resp.isSuccessful() && ct != null && ct.startsWith("image/")
                            && resp.body() != null) {
                        LocalMusic.saveCover(this, s, resp.body().bytes());
                    }
                }
            } catch (Exception e) {
                Api.log("save local cover failed: " + e.getMessage());
            }
        }
    }

    private void saveMediaStore(String name, byte[] data) throws Exception {
        ContentValues cv = new ContentValues();
        cv.put(MediaStore.Audio.Media.DISPLAY_NAME, name);
        cv.put(MediaStore.Audio.Media.RELATIVE_PATH, LocalMusic.mediaStoreRelativePath(this) + "/");
        cv.put(MediaStore.Audio.Media.MIME_TYPE, LocalMusic.audioMime(this));
        cv.put(MediaStore.Audio.Media.IS_PENDING, 1);
        Uri uri = getContentResolver().insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), cv);
        if (uri == null) throw new IllegalStateException("MediaStore insert 返回 null");
        try (OutputStream out = getContentResolver().openOutputStream(uri, "w")) {
            out.write(data);
        } catch (Exception e) {
            getContentResolver().delete(uri, null, null);
            throw e;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.Audio.Media.IS_PENDING, 0);
        getContentResolver().update(uri, done, null, null);
    }

    private void savePublicFile(String name, byte[] data) throws Exception {
        File dir = new File(android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_MUSIC), LocalMusic.mediaStoreRelativePath(this));
        if (!dir.exists() && !dir.mkdirs()) throw new IllegalStateException("无法创建目录");
        File target = new File(dir, name);
        if (target.exists()) return;
        File part = new File(dir, name + ".part");
        try (OutputStream out = new FileOutputStream(part)) {
            out.write(data);
        }
        if (part.length() < 1024 || !target.exists() && !part.renameTo(target)) {
            part.delete();
            throw new IllegalStateException("写入或重命名失败");
        }
        MediaScannerConnection.scanFile(this, new String[]{target.getAbsolutePath()},
                new String[]{LocalMusic.audioMime(this)}, null);
    }

    private boolean isWifi() {
        ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        if (Build.VERSION.SDK_INT >= 23) {
            android.net.Network net = cm.getActiveNetwork();
            NetworkCapabilities caps = net == null ? null : cm.getNetworkCapabilities(net);
            return caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
        }
        android.net.NetworkInfo info = cm.getActiveNetworkInfo();
        return info != null && info.getType() == ConnectivityManager.TYPE_WIFI;
    }

    private void requestFocus() {
        if (Build.VERSION.SDK_INT >= 26) {
            if (focusRequest == null) {
                AudioAttributes attr = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attr)
                        .setOnAudioFocusChangeListener(focusListener)
                        .build();
            }
            audioManager.requestAudioFocus(focusRequest);
        } else {
            audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC,
                    AudioManager.AUDIOFOCUS_GAIN);
        }
    }

    private void abandonFocus() {
        if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) {
            audioManager.abandonAudioFocusRequest(focusRequest);
        } else {
            audioManager.abandonAudioFocus(focusListener);
        }
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private void setPlayerVolume(MediaPlayer mp, float v) {
        float vol = clamp01(v);
        if (mp == player) playerVolume = vol;
        try { if (mp != null) mp.setVolume(vol, vol); } catch (Exception ignored) {}
    }

    private void applyPlaybackVolume(float v) {
        masterVolume = clamp01(v);
        // 交叉淡化期间两端音量独立，由 crossfadeTick 乘以 masterVolume 统一控制
        if (crossfadeRunning) return;
        setPlayerVolume(player, masterVolume);
        setPlayerVolume(nextPlayer, masterVolume);
    }

    private void cancelFadeIn() {
        fadeInRunning = false;
        main.removeCallbacks(fadeInTick);
    }

    private void startFadeIn() {
        cancelFadeIn();
        fadeInStart = SystemClock.uptimeMillis();
        fadeInRunning = true;
        main.postDelayed(fadeInTick, 40);
    }

    /** 暂停状态从当前定位直接续播，保留 seek 位置、不重建播放器（歌词双击/划圈定位起播）。 */
    public void resume() {
        if (!ready || player == null || current() == null || playing) return;
        try {
            applyPlaybackVolume(0f);
            player.start();
            playing = true;
            updateSession();
            notifyPlayState();
            scheduleGapless(playGeneration, current());
            startFadeIn();
            Api.log("resume from " + positionMs() + "ms");
        } catch (Exception e) {
            Api.log("resume failed: " + e.getMessage());
        }
    }

    /** 其他声音停止且焦点归还后，从静音渐进恢复播放，避免突然大声。 */
    private void resumeWithFadeIn() {
        if (player == null || !ready || current() == null || playing) return;
        try {
            applyPlaybackVolume(0f);
            player.start();
            playing = true;
            updateSession();
            notifyPlayState();
            scheduleGapless(playGeneration, current());
            startFadeIn();
            Api.log("audio focus gained, fade-in resume");
        } catch (Exception e) {
            Api.log("fade-in resume failed: " + e.getMessage());
        }
    }

    /** 服务存活期间动态监听蓝牙事件：部分机型不会把蓝牙广播投递给 Manifest 静态接收器。 */
    private void registerBtReceiver() {
        if (btReceiverRegistered) return;
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            Api.log("bt receiver skipped: no BLUETOOTH_CONNECT");
            return;
        }
        btReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                String action = intent.getAction();
                boolean connect = false;
                boolean disconnect = false;
                if (BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED.equals(action)) {
                    int profile = intent.getIntExtra("android.bluetooth.profile.extra.PROFILE", -1);
                    if (profile >= 0 && profile != BluetoothProfile.A2DP) return;
                    int state = intent.getIntExtra(BluetoothAdapter.EXTRA_CONNECTION_STATE, -1);
                    if (state == BluetoothAdapter.STATE_CONNECTED) connect = true;
                    else if (state == BluetoothAdapter.STATE_DISCONNECTED) disconnect = true;
                    else return;
                } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(action)) {
                    connect = isA2dpConnected();
                } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(action)) {
                    disconnect = !isA2dpConnected();
                } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(action)) {
                    int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1);
                    if (state == BluetoothAdapter.STATE_OFF) disconnect = true;
                    else if (state == BluetoothAdapter.STATE_ON) connect = isA2dpConnected();
                    else return;
                } else {
                    return;
                }
                handleBtTransition(connect, disconnect, action);
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED);
        filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
        filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
        filter.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
        try {
            registerReceiver(btReceiver, filter);
            btReceiverRegistered = true;
        } catch (Exception e) {
            Api.log("register bt receiver failed: " + e.getMessage());
        }
    }

    private static boolean isA2dpConnected() {
        try {
            BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
            return a != null
                    && a.getProfileConnectionState(BluetoothProfile.A2DP) == BluetoothAdapter.STATE_CONNECTED;
        } catch (Exception e) {
            return false;
        }
    }

    /** 蓝牙连上且 App 在后台立即起播；断开暂停并保留进度。重复事件做幂等处理。 */
    private void handleBtTransition(boolean connect, boolean disconnect, String source) {
        if (connect && isA2dpConnected()) lastA2dpConnected = true;
        if (disconnect) lastA2dpConnected = false;
        if (connect) {
            Api.log("bt connect event: " + source);
            if (!NaviMusicApp.isForeground(this)) {
                Api.log("bt connected in background, auto play");
                main.post(() -> {
                    autoPlayOnBtConnect();
                    // ACL 先于 A2DP 路由就绪时补一次，避免首播漏掉
                    if (!playing) main.postDelayed(this::autoPlayOnBtConnect, 700L);
                });
            } else {
                Api.log("bt connected in foreground, skip auto play");
            }
        } else if (disconnect) {
            Api.log("bt disconnect event: " + source);
            main.post(() -> {
                if (playing) pause();
            });
        }
    }

    /** 后台蓝牙连接后立即起播：恢复上次队列与进度，通话中不播。 */
    private void autoPlayOnBtConnect() {
        if (playing) return;
        int mode = audioManager != null ? audioManager.getMode() : AudioManager.MODE_NORMAL;
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
            Api.log("bt autoplay skipped: in call");
            return;
        }
        if (queue.isEmpty()) {
            List<Song> saved = Prefs.loadQueue(this);
            if (saved.isEmpty()) return;
            queue = saved;
            queueTitle = Prefs.queueTitle(this);
            int idx = Math.max(0, Math.min(Prefs.playbackIndex(this), queue.size() - 1));
            play(idx, Prefs.playbackPosition(this));
            return;
        }
        if (current() == null) return;
        play(Math.max(0, index), positionMs());
    }

    /** 车机首行标题：开启蓝牙歌词时用当前歌词行复用 AVRCP TITLE，关闭或未命中时显示歌名。 */
    private String carTitle() {
        Song s = displaySong();
        String name = s == null ? getString(R.string.unknown_song) : s.name;
        if (!Prefs.btLyrics(this) || !playing || s == null) return name;
        int idx = lyrics.indexAt(positionMs());
        String line = idx >= 0 ? lyrics.at(idx) : "";
        return line.isEmpty() ? name : line;
    }

    private void updateBtLyricTitle() {
        updateBtLyricTitle(false);
    }

    private void updateBtLyricTitle(boolean force) {
        if (session == null) return;
        Song s = displaySong();
        String title = carTitle();
        if (!force && title.equals(lastBtTitle)) return;
        lastBtTitle = title;
        android.support.v4.media.MediaMetadataCompat.Builder mb =
                new android.support.v4.media.MediaMetadataCompat.Builder()
                        .putString(android.support.v4.media.MediaMetadataCompat.METADATA_KEY_TITLE, title)
                        .putString(android.support.v4.media.MediaMetadataCompat.METADATA_KEY_ARTIST,
                                s == null ? getString(R.string.unknown_artist) : s.artist)
                        .putString(android.support.v4.media.MediaMetadataCompat.METADATA_KEY_ALBUM,
                                s == null ? "" : s.name)
                        .putLong(android.support.v4.media.MediaMetadataCompat.METADATA_KEY_DURATION,
                                Math.max(0, durationMs()));
        session.setMetadata(mb.build());
    }

    private void updateSession() {
        Song s = displaySong();
        PlaybackStateCompat.Builder sb = new PlaybackStateCompat.Builder()
                .setActions(PlaybackStateCompat.ACTION_PLAY | PlaybackStateCompat.ACTION_PAUSE
                        | PlaybackStateCompat.ACTION_PLAY_PAUSE | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                        | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
                .setState(playing ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED,
                        positionMs(), 1.0f);
        session.setPlaybackState(sb.build());
        updateBtLyricTitle(true);
        Notification n = buildNotification();
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ServiceCompat.startForeground(this, NOTIFY_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
            } else {
                startForeground(NOTIFY_ID, n);
            }
        } catch (Exception e) {
            Api.log("startForeground: " + e.getMessage());
        }
    }

    private Notification buildNotification() {
        Song s = displaySong();
        String title = s == null ? getString(R.string.unknown_song) : s.name;
        String artist = s == null ? "" : s.artist;
        Intent open = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT
                | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent openApp = PendingIntent.getActivity(this, 0, open, piFlags);
        return new NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_app)
                .setContentTitle(title)
                .setContentText(artist)
                .setContentIntent(openApp)
                .setOngoing(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .addAction(R.drawable.ic_prev, "上一曲", MediaButtonReceiver.buildMediaButtonPendingIntent(
                        this, PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS))
                .addAction(playing ? R.drawable.ic_pause : R.drawable.ic_play, "播放",
                        MediaButtonReceiver.buildMediaButtonPendingIntent(this, PlaybackStateCompat.ACTION_PLAY_PAUSE))
                .addAction(R.drawable.ic_next, "下一曲", MediaButtonReceiver.buildMediaButtonPendingIntent(
                        this, PlaybackStateCompat.ACTION_SKIP_TO_NEXT))
                .setStyle(new MediaStyle()
                        .setMediaSession(session.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .build();
    }

    /** 当前音质下手机本地文件名：歌曲名 - 作者.mp3 / .flac。 */
    private String localFileName(Song s) {
        return s.safeBaseName() + Prefs.qualityExt(this);
    }

    private String streamUrl(Song s) {
        if (s.isLocal()) return s.localUri;
        String url = Api.url(this, "car/stream?id=" + s.id);
        String token = Prefs.token(this);
        if (!token.isEmpty()) {
            url += "&token=" + Uri.encode(token);
        }
        return url;
    }

    private static Map<String, String> params(String k, String v) {
        Map<String, String> m = new HashMap<>();
        m.put(k, v);
        return m;
    }

    private void notifySongChanged(Song s) {
        main.post(() -> { for (Callback cb : callbacks) cb.onSongChanged(s); });
    }

    private void notifyPlayState() {
        main.post(() -> { for (Callback cb : callbacks) cb.onPlayStateChanged(playing); });
    }

    private void notifyLyrics() {
        main.post(() -> { for (Callback cb : callbacks) cb.onLyricsChanged(lyrics); });
    }

    private void notifyLike() {
        main.post(() -> { for (Callback cb : callbacks) cb.onLikeChanged(liked); });
    }

    /** 错误提示节流，避免网络抖动时连续弹同样的 Toast；暂停类重要提示不受限制。 */
    private void notifyError(String msg) {
        main.post(() -> {
            long now = System.currentTimeMillis();
            if (now - lastErrorToast < 4000 && !msg.contains("已暂停")) return;
            lastErrorToast = now;
            for (Callback cb : callbacks) cb.onError(msg);
        });
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        cancelGapless();
        cancelWatchdog();
        cancelFadeIn();
        if (btReceiverRegistered && btReceiver != null) {
            try { unregisterReceiver(btReceiver); } catch (Exception ignored) {}
            btReceiverRegistered = false;
            btReceiver = null;
        }
        main.removeCallbacks(stateSaver);
        main.removeCallbacks(sleepChecker);
        main.removeCallbacks(btLyricLoop);
        main.removeCallbacks(a2dpPoller);
        cancelOfflineProbe();
        saveState();
        abandonFocus();
        if (equalizer != null) {
            try { equalizer.release(); } catch (Exception ignored) {}
            equalizer = null;
        }
        try { player.release(); } catch (Exception ignored) {}
        try { session.release(); } catch (Exception ignored) {}
        io.shutdownNow();
        prefetchIo.shutdownNow();
    }
}

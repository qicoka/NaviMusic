"""NaviMusic 独立车载 PC Agent.

监听 *:30488，向 Android APK 提供带登录态的 /car/* 接口，并自动拉起
upstream/ 内的本地网易云 API（默认 127.0.0.1:30500）作为上游，不再依赖
AlgerMusicPlayer 桌面端；其余 30488 路由透明转发到上游。
所有网易登录 cookie 只保存在本机，不下发给 APK，登录通过 Agent 二维码完成。
GUI 显示近 30 天每日流量（云端流量与 PC 缓存流量分开统计）。
"""

from __future__ import annotations

import array
import base64
import hashlib
import hmac
import http.client
import io
import json
import math
import os
import re
import secrets
import shutil
import socket
import sqlite3
import subprocess
import sys
import threading
import time
import tkinter as tk
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from tkinter import font as tkfont
from tkinter import messagebox, ttk

try:
    from PIL import Image, ImageTk
except ImportError:
    Image = None
    ImageTk = None

try:
    import qrcode
except ImportError:
    qrcode = None

BASE_DIR = Path(__file__).resolve().parent
CONFIG_PATH = BASE_DIR / "NaviMusic_config.json"
DB_PATH = BASE_DIR / "NaviMusic_traffic.db"
CACHE_INDEX_PATH = BASE_DIR / "NaviMusic_cache.json"
BAD_PATH = BASE_DIR / "NaviMusic_unplayable.json"
MAX_DAYS = 30
BLOCKED_QUERY = {"proxy", "domain", "realip", "ua"}
UPSTREAM_DIR = BASE_DIR / "upstream"
BUILTIN_UPSTREAM_PORT = 30500
UPSTREAM_PROBE_PORTS = tuple(range(30489, 30499))
UPSTREAM_TIMEOUT = 12
DOWNLOAD_TIMEOUT = 60

# 音质档位：PC 与手机均按 <quality> 子目录分缓存，higher 兼容旧根目录 MP3
QUALITY_LEVELS = {
    "standard": ("mp3", "audio/mpeg", "标准 128k MP3"),
    "higher": ("mp3", "audio/mpeg", "较高 192k MP3"),
    "exhigh": ("mp3", "audio/mpeg", "极高 320k MP3"),
    "lossless": ("flac", "audio/flac", "无损 FLAC"),
}


def current_quality() -> str:
    q = str(STORE.config.get("quality") or "higher").lower()
    return q if q in QUALITY_LEVELS else "higher"


def quality_ext(quality: str | None = None) -> str:
    q = current_quality() if quality is None else quality
    return QUALITY_LEVELS.get(q, QUALITY_LEVELS["higher"])[0]


def quality_mime(path: Path) -> str:
    return "audio/flac" if path.suffix.lower() == ".flac" else "audio/mpeg"


def _quality_label(level: str) -> str:
    return QUALITY_LEVELS.get(level, QUALITY_LEVELS["higher"])[2]


def _quality_from_label(label: str) -> str:
    for key, val in QUALITY_LEVELS.items():
        if val[2] == label:
            return key
    return current_quality()


def default_config() -> dict:
    return {
        "listen_host": "0.0.0.0",
        "listen_port": 30488,
        "upstream_port": BUILTIN_UPSTREAM_PORT,
        "token": secrets.token_hex(12),
        "cookie": "",
        "uid": "",
        "quality": "higher",
        "cache_dir": str(BASE_DIR / "Music" / "NaviMusic"),
    }


class BuiltinUpstream:
    """管理 upstream/ 内的本地网易云 API 子进程，完全替代 AlgerMusicPlayer 桌面端。"""

    def __init__(self) -> None:
        self.lock = threading.RLock()
        self.proc: subprocess.Popen | None = None
        self.app_js = UPSTREAM_DIR / "node_modules" / "NeteaseCloudMusicApi" / "app.js"

    @staticmethod
    def port_open(port: int) -> bool:
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.6):
                return True
        except OSError:
            return False

    def ensure(self, port: int) -> bool:
        with self.lock:
            if self.port_open(port):
                return True
            if not self.app_js.is_file():
                print(f"内置网易云 API 未安装: {self.app_js}")
                return False
            env = os.environ.copy()
            env["PORT"] = str(port)
            flags = getattr(subprocess, "CREATE_NO_WINDOW", 0)
            self.proc = subprocess.Popen(
                ["node", str(self.app_js)],
                cwd=str(UPSTREAM_DIR), env=env,
                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                creationflags=flags,
            )
            for _ in range(40):
                if self.port_open(port):
                    return True
                time.sleep(0.2)
            return False

    def stop(self) -> None:
        with self.lock:
            proc = self.proc
            self.proc = None
            if proc and proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    proc.kill()


BUILTIN_UPSTREAM = BuiltinUpstream()


def upstream_watchdog() -> None:
    """上游意外退出时自动重新拉起内置网易云 API。"""
    while True:
        time.sleep(10)
        try:
            BUILTIN_UPSTREAM.ensure(upstream_port())
        except Exception as exc:
            print(f"内置上游自检异常: {exc}")


class Store:
    def __init__(self) -> None:
        self.lock = threading.RLock()
        self.config = self._load_config()
        self.cache_lock = threading.RLock()
        self.cache = self._load_cache()
        self.bad_lock = threading.RLock()
        self.bad = self._load_bad()
        self.db_lock = threading.RLock()
        self.db = sqlite3.connect(DB_PATH, check_same_thread=False)
        self.db.execute(
            """CREATE TABLE IF NOT EXISTS daily (
                day TEXT PRIMARY KEY,
                api_up INTEGER NOT NULL DEFAULT 0,
                api_down INTEGER NOT NULL DEFAULT 0,
                audio_down INTEGER NOT NULL DEFAULT 0,
                requests INTEGER NOT NULL DEFAULT 0,
                cloud_up INTEGER NOT NULL DEFAULT 0,
                cloud_down INTEGER NOT NULL DEFAULT 0,
                cache_down INTEGER NOT NULL DEFAULT 0,
                q_standard INTEGER NOT NULL DEFAULT 0,
                q_higher INTEGER NOT NULL DEFAULT 0,
                q_exhigh INTEGER NOT NULL DEFAULT 0,
                q_lossless INTEGER NOT NULL DEFAULT 0
            )"""
        )
        # 兼容旧库：补充拆分字段与音质请求计数字段，并把历史统计按来源映射（API→云端，音频→PC 缓存）
        cols = {r[1] for r in self.db.execute("PRAGMA table_info(daily)")}
        migrated = False
        for col in ("cloud_up", "cloud_down", "cache_down",
                    "q_standard", "q_higher", "q_exhigh", "q_lossless"):
            if col not in cols:
                self.db.execute(f"ALTER TABLE daily ADD COLUMN {col} INTEGER NOT NULL DEFAULT 0")
                migrated = True
        self.db.commit()
        if migrated:
            self.db.execute(
                """UPDATE daily SET cloud_up = api_up, cloud_down = api_down, cache_down = audio_down
                   WHERE cloud_up = 0 AND cloud_down = 0 AND cache_down = 0"""
            )
            self.db.commit()
        self.prune()

    @staticmethod
    def _load_config() -> dict:
        cfg = default_config()
        if CONFIG_PATH.exists():
            try:
                saved = json.loads(CONFIG_PATH.read_text(encoding="utf-8"))
                if isinstance(saved, dict):
                    cfg.update(saved)
            except (OSError, json.JSONDecodeError):
                pass
        if not cfg.get("token"):
            cfg["token"] = secrets.token_hex(12)
        # 旧目录「车载音乐播放器」已合并到本目录，自动迁移历史 cache_dir
        cache_dir = str(cfg.get("cache_dir") or "")
        if "车载音乐播放器" in cache_dir:
            cfg["cache_dir"] = str(BASE_DIR / "Music" / "NaviMusic")
            try:
                CONFIG_PATH.write_text(
                    json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8"
                )
            except OSError:
                pass
        return cfg

    def save_config(self) -> None:
        with self.lock:
            CONFIG_PATH.write_text(
                json.dumps(self.config, ensure_ascii=False, indent=2), encoding="utf-8"
            )

    @staticmethod
    def _load_cache() -> dict:
        if CACHE_INDEX_PATH.exists():
            try:
                data = json.loads(CACHE_INDEX_PATH.read_text(encoding="utf-8"))
                if isinstance(data, dict):
                    data.setdefault("playlists", {})
                    data.setdefault("songs", {})
                    data.setdefault("meta", {})
                    data.setdefault("hot_playlists", {})
                    data.setdefault("my_playlists", {})
                    return data
            except (OSError, json.JSONDecodeError):
                pass
        return {"playlists": {}, "songs": {}, "meta": {}, "hot_playlists": {}, "my_playlists": {}}

    def save_cache(self) -> None:
        with self.cache_lock:
            data = dict(self.cache)
            CACHE_INDEX_PATH.write_text(
                json.dumps(data, ensure_ascii=False), encoding="utf-8"
            )

    @staticmethod
    def _load_bad() -> dict:
        if BAD_PATH.exists():
            try:
                data = json.loads(BAD_PATH.read_text(encoding="utf-8"))
                if isinstance(data, dict):
                    return data
            except (OSError, json.JSONDecodeError):
                pass
        return {}

    def save_bad(self) -> None:
        with self.bad_lock:
            BAD_PATH.write_text(
                json.dumps(self.bad, ensure_ascii=False, indent=2), encoding="utf-8"
            )

    def mark_bad(self, song_id: str, name: str = "", artist: str = "", reason: str = "") -> None:
        sid = str(song_id or "").strip()
        # 网络/播放器建立流失败属于临时故障，不计入歌曲不可播放名单
        if not sid or str(reason or "").startswith(("无法连接音频源", "播放异常")):
            return
        with self.bad_lock:
            old = self.bad.get(sid, {})
            self.bad[sid] = {
                "name": name or old.get("name", ""),
                "artist": artist or old.get("artist", ""),
                "reason": reason or old.get("reason", ""),
                "time": datetime.now().strftime("%Y-%m-%d %H:%M:%S"),
                "fails": _int(old.get("fails"), 0) + 1,
            }
            self.save_bad()

    def unmark_bad(self, song_id: str) -> bool:
        sid = str(song_id or "").strip()
        with self.bad_lock:
            if sid in self.bad:
                del self.bad[sid]
                self.save_bad()
                return True
        return False

    def bad_items(self) -> list[dict]:
        with self.bad_lock:
            return [{"id": k, **v} for k, v in self.bad.items()]

    def clear_bad(self) -> None:
        with self.bad_lock:
            self.bad.clear()
            self.save_bad()

    def prune(self) -> None:
        cutoff = (datetime.now().date() - timedelta(days=MAX_DAYS - 1)).isoformat()
        with self.db_lock:
            self.db.execute("DELETE FROM daily WHERE day < ?", (cutoff,))
            self.db.commit()

    def _add(self, **fields: int) -> None:
        fields = {k: max(0, int(v)) for k, v in fields.items() if v}
        if not fields:
            return
        day = datetime.now().date().isoformat()
        cols = list(fields)
        sql = (
            f"INSERT INTO daily (day, {', '.join(cols)}) VALUES (?, {', '.join('?' for _ in cols)}) "
            "ON CONFLICT(day) DO UPDATE SET "
            + ", ".join(f"{c} = {c} + excluded.{c}" for c in cols)
        )
        with self.db_lock:
            self.db.execute(sql, (day, *fields.values()))
            self.db.commit()
        self.prune()

    def record(self, api_up: int, api_down: int, audio_down: int, requests: int = 1) -> None:
        self._add(api_up=api_up, api_down=api_down, audio_down=audio_down, requests=requests)

    def record_cloud(self, up: int, down: int) -> None:
        """记录 PC Agent 与云端/上游之间的真实流量（MP3/封面下载、云端 API）。"""
        self._add(api_up=up, api_down=down, cloud_up=up, cloud_down=down)

    def record_cache(self, down: int) -> None:
        """记录 PC 缓存文件直接回传给手机的流量（已缓存 MP3/封面）。"""
        self._add(audio_down=down, cache_down=down)

    def record_quality(self, level: str) -> None:
        """记录一次音频流/预下载请求按音质分列的次数。"""
        key = f"q_{level if level in QUALITY_LEVELS else 'higher'}"
        self._add(**{key: 1})

    def stats(self) -> list[dict]:
        cutoff = (datetime.now().date() - timedelta(days=MAX_DAYS - 1)).isoformat()
        with self.db_lock:
            rows = self.db.execute(
                """SELECT day, api_up, api_down, audio_down, requests, cloud_up, cloud_down, cache_down,
                          q_standard, q_higher, q_exhigh, q_lossless
                   FROM daily WHERE day >= ? ORDER BY day DESC""",
                (cutoff,),
            ).fetchall()
        return [
            {
                "day": r[0],
                "api_up": r[1],
                "api_down": r[2],
                "audio_down": r[3],
                "requests": r[4],
                "cloud_up": r[5],
                "cloud_down": r[6],
                "cloud_total": r[5] + r[6],
                "cache_down": r[7],
                "total": r[5] + r[6] + r[7],
                "q_standard": r[8],
                "q_higher": r[9],
                "q_exhigh": r[10],
                "q_lossless": r[11],
            }
            for r in rows
        ]


STORE = Store()


def upstream_port() -> int:
    return int(STORE.config.get("upstream_port", 30489))


def upstream_call(
    path: str,
    params: dict | None = None,
    cookie: str | None = None,
    method: str = "GET",
    body: bytes | None = None,
) -> tuple[int, dict, bytes]:
    """调用内置本地网易云 API；自动附带 timestamp 与 cookie。"""
    q = {"timestamp": str(int(time.time() * 1000))}
    if params:
        q.update({k: v for k, v in params.items() if v is not None})
    url = f"http://127.0.0.1:{upstream_port()}{path}?{urllib.parse.urlencode(q)}"
    headers = {"Accept": "application/json", "User-Agent": "AlgerCarAgent/1.0"}
    effective_cookie = STORE.config.get("cookie", "") if cookie is None else cookie
    if effective_cookie:
        headers["Cookie"] = effective_cookie
        q["cookie"] = effective_cookie
        url = f"http://127.0.0.1:{upstream_port()}{path}?{urllib.parse.urlencode(q)}"
    req = urllib.request.Request(url, data=body, headers=headers, method=method)
    req_up = len(url) + len(body or b"") + sum(len(k) + len(v) for k, v in headers.items())
    try:
        with urllib.request.urlopen(req, timeout=UPSTREAM_TIMEOUT) as resp:
            raw = resp.read()
            STORE.record_cloud(req_up, len(raw))
            return resp.status, dict(resp.headers), raw
    except urllib.error.HTTPError as exc:
        raw = exc.read()
        STORE.record_cloud(req_up, len(raw))
        return exc.code, dict(exc.headers), raw


def upstream_json(path: str, params: dict | None = None, cookie: str | None = None) -> dict:
    try:
        _, _, raw = upstream_call(path, params, cookie)
        return json.loads(raw.decode("utf-8", errors="replace"))
    except (ValueError, OSError) as exc:
        return {"code": -1, "msg": f"上游不可用: {exc}"}


def detect_upstream_port() -> int | None:
    for port in UPSTREAM_PROBE_PORTS:
        try:
            url = f"http://127.0.0.1:{port}/playlist/hot?timestamp={int(time.time()*1000)}"
            with urllib.request.urlopen(url, timeout=1.2) as resp:
                data = json.loads(resp.read().decode("utf-8", errors="replace"))
                if isinstance(data, dict) and data.get("code") == 200:
                    return port
        except Exception:
            continue
    return None


def verify_saved_login() -> bool:
    """校验 Agent 本机已保存 cookie 是否有效并同步 uid；失败不清除 cookie。"""
    cookie = STORE.config.get("cookie", "")
    if not cookie:
        return False
    status = upstream_json("/login/status", cookie=cookie)
    profile = (status.get("data") or {}).get("profile") or {}
    uid = profile.get("userId")
    if not uid:
        return False
    if str(uid) != str(STORE.config.get("uid", "")):
        STORE.config["uid"] = str(uid)
        STORE.save_config()
    return True


def sanitize_filename(text: str) -> str:
    text = re.sub(r'[\\/:*?"<>|\x00-\x1f]', "_", text or "").strip()
    text = re.sub(r"\s+", " ", text).rstrip(". ")
    while text.startswith("."):
        text = text[1:]
    return text[:80] or "未知"


def song_filename(meta: dict, quality: str | None = None) -> str:
    artist = "未知歌手"
    name = "未知歌曲"
    ar = meta.get("ar") or meta.get("artists") or []
    if isinstance(ar, list) and ar:
        artist = ar[0].get("name") or artist
    elif isinstance(ar, str):
        artist = ar
    name = meta.get("name") or meta.get("title") or name
    return f"{sanitize_filename(name)} - {sanitize_filename(artist)}.{quality_ext(quality)}"


def song_cache_target(meta: dict, quality: str | None = None) -> Path:
    """当前音质下应写入的缓存路径：<cache_dir>/<quality>/歌曲名 - 作者.<ext>。"""
    q = current_quality() if quality is None else quality
    return Path(STORE.config["cache_dir"]) / q / song_filename(meta, q)


def song_cache_path(song_id: str, quality: str | None = None) -> Path:
    """读取路径：优先当前音质子目录，higher 回退旧根目录 MP3 复用历史缓存。"""
    q = current_quality() if quality is None else quality
    meta = get_song_meta(song_id)
    target = song_cache_target(meta, q)
    if target.exists() and target.stat().st_size > 1024:
        return target
    if q == "higher":
        legacy = Path(STORE.config["cache_dir"]) / song_filename(meta, "higher")
        if legacy.exists() and legacy.stat().st_size > 1024:
            return legacy
    return target


def is_mp3_bytes(data: bytes) -> bool:
    return data.startswith(b"ID3") or (
        len(data) >= 2 and data[0] == 0xFF and (data[1] & 0xE0) == 0xE0
    )


def is_audio_bytes(data: bytes, ext: str) -> bool:
    if ext.lower() == "flac":
        return data.startswith(b"fLaC")
    return is_mp3_bytes(data)


def get_song_meta(song_id: str) -> dict:
    with STORE.cache_lock:
        cached = STORE.cache["meta"].get(str(song_id))
        if cached and time.time() - cached.get("ts", 0) < 86400 * 7:
            return cached["data"]
    data = upstream_json("/song/detail", {"ids": str(song_id)})
    songs = data.get("songs") or []
    if songs:
        item = songs[0]
        with STORE.cache_lock:
            STORE.cache["meta"][str(song_id)] = {"ts": time.time(), "data": item}
            STORE.save_cache()
        return item
    return {}


def fetch_hot_playlists(force: bool = False) -> list[dict]:
    """点播率（playCount）最高的前 100 个歌单，缓存 1 小时；force=True 跳过缓存重拉。"""
    with STORE.cache_lock:
        cached = STORE.cache["hot_playlists"].get("top100")
        if not force and cached and time.time() - cached.get("ts", 0) < 3600:
            return cached["data"]
    data = upstream_json(
        "/top/playlist", {"cat": "全部", "order": "hot", "limit": 100, "offset": 0}
    )
    raw = data.get("playlists") or []
    raw = sorted(
        raw,
        key=lambda p: (_int(p.get("playCount")), _int(p.get("subscribedCount"))),
        reverse=True,
    )[:100]
    playlists = [
        {
            "id": str(p.get("id", "")),
            "name": p.get("name", ""),
            "playCount": _int(p.get("playCount")),
            "subscribedCount": _int(p.get("subscribedCount")),
            "trackCount": _int(p.get("trackCount")),
        }
        for p in raw
        if p.get("id")
    ]
    with STORE.cache_lock:
        STORE.cache["hot_playlists"]["top100"] = {"ts": time.time(), "data": playlists}
        STORE.save_cache()
    return playlists


def fetch_my_playlists(force: bool = False) -> tuple[str, list[dict]]:
    """网易云账号「我的」里的全部歌单（我喜欢的音乐 + 我创建的 + 我收藏的），缓存 10 分钟；force=True 跳过缓存重拉。"""
    uid = str(STORE.config.get("uid", ""))
    if not uid:
        acc = upstream_json("/user/account")
        profile = acc.get("profile") or {}
        uid = str(profile.get("userId", ""))
        if uid:
            STORE.config["uid"] = uid
            STORE.save_config()
    with STORE.cache_lock:
        cached = STORE.cache.setdefault("my_playlists", {}).get(uid)
        if not force and cached and time.time() - cached.get("ts", 0) < 600:
            return uid, cached["data"]
    raw: list[dict] = []
    offset = 0
    while True:
        data = upstream_json(
            "/user/playlist", {"uid": uid, "limit": 100, "offset": offset}
        )
        batch = data.get("playlist") or data.get("playlists") or []
        raw.extend(batch)
        if not data.get("more") or len(batch) < 100 or len(raw) >= 1000:
            break
        offset += 100
    playlists: list[dict] = []
    for p in raw:
        if not p.get("id"):
            continue
        creator_id = str((p.get("creator") or {}).get("userId", ""))
        name = p.get("name", "")
        subscribed = bool(p.get("subscribed")) or (bool(creator_id) and creator_id != uid)
        is_liked = (
            _int(p.get("specialType")) == 5
            or str(p.get("id")) == uid
            or "喜欢的音乐" in name
        )
        is_mine = not subscribed and not is_liked and (not creator_id or creator_id == uid)
        playlists.append({
            "id": str(p.get("id")),
            "name": name,
            "playCount": _int(p.get("playCount")),
            "subscribedCount": _int(p.get("subscribedCount")),
            "trackCount": _int(p.get("trackCount")),
            "isMine": bool(is_mine),
            "isLiked": bool(is_liked),
            "isSubscribed": bool(subscribed),
            "creatorId": creator_id,
        })
    with STORE.cache_lock:
        STORE.cache.setdefault("my_playlists", {})[uid] = {
            "ts": time.time(), "data": playlists
        }
        STORE.save_cache()
    return uid, playlists


def fetch_playlist_songs(playlist_id: str, force: bool = False) -> list[dict]:
    """拉取歌单全部歌曲（上限 1000 首，缓存 30 分钟）；force=True 跳过缓存重拉。"""
    key = str(playlist_id)
    with STORE.cache_lock:
        cached = STORE.cache["songs"].get(key)
        if not force and cached and time.time() - cached.get("ts", 0) < 1800:
            return cached["data"]
    songs: list[dict] = []
    while len(songs) < 1000:
        data = upstream_json(
            "/playlist/track/all",
            {"id": key, "limit": 500, "offset": len(songs)},
        )
        batch = data.get("songs") or []
        songs.extend(batch)
        if len(batch) < 500:
            break
    songs = songs[:1000]
    with STORE.cache_lock:
        STORE.cache["songs"][key] = {"ts": time.time(), "data": songs}
        STORE.save_cache()
    return songs


def fetch_daily_recommend(force: bool = False) -> list[dict]:
    """网易云「每日推荐」(/recommend/songs)，缓存 30 分钟；force=True 跳过缓存重拉。"""
    with STORE.cache_lock:
        cached = STORE.cache.setdefault("recommend", {}).get("daily")
        if not force and cached and time.time() - cached.get("ts", 0) < 1800:
            return cached["data"]
    data = upstream_json("/recommend/songs")
    songs = (data.get("data") or {}).get("dailySongs") or []
    if not songs:
        return []
    with STORE.cache_lock:
        STORE.cache.setdefault("recommend", {})["daily"] = {
            "ts": time.time(), "data": songs
        }
        STORE.save_cache()
    return songs


def fetch_intelligence_songs(pid: str = "", seed_id: str = "", force: bool = False) -> list[dict]:
    """网易云「心动模式」(/playmode/intelligence/list)：按歌单与种子歌曲生成推荐，缓存 30 分钟；force=True 跳过缓存重拉。"""
    uid = str(STORE.config.get("uid", ""))
    if not uid:
        acc = upstream_json("/user/account")
        uid = str((acc.get("profile") or {}).get("userId", ""))
        if uid:
            STORE.config["uid"] = uid
            STORE.save_config()
    if not pid:
        _, mine = fetch_my_playlists()
        liked = next((p["id"] for p in mine if p.get("isLiked")), "")
        pid = str(liked or uid)
    if not seed_id:
        tracks = fetch_playlist_songs(pid)
        seed_id = str(tracks[0].get("id", "")) if tracks else ""
        if not seed_id:
            daily = fetch_daily_recommend()
            seed_id = str(daily[0].get("id", "")) if daily else ""
    if not (uid and pid and seed_id):
        return []
    key = f"{uid}:{pid}:{seed_id}"
    with STORE.cache_lock:
        cached = STORE.cache.setdefault("recommend", {}).get("intelligence")
        if not force and cached and cached.get("key") == key and time.time() - cached.get("ts", 0) < 1800:
            return cached["data"]
    data = upstream_json("/playmode/intelligence/list", {
        "type": "fromPlayList", "id": seed_id, "pid": pid,
        "userId": uid, "count": 100,
    })
    raw = data.get("data") or []
    songs: list[dict] = []
    seen: set[str] = set()
    for item in raw:
        if not isinstance(item, dict):
            continue
        si = item.get("songInfo") if isinstance(item.get("songInfo"), dict) else item
        sid = str(si.get("id", ""))
        if not sid or sid in seen:
            continue
        seen.add(sid)
        songs.append(si)
    if not songs:
        return []
    with STORE.cache_lock:
        STORE.cache.setdefault("recommend", {})["intelligence"] = {
            "ts": time.time(), "key": key, "data": songs
        }
        STORE.save_cache()
    return songs


def page_slice(items: list, page: int, size: int) -> dict:
    size = max(1, min(100, size))
    total = len(items)
    pages = max(1, (total + size - 1) // size)
    page = max(1, min(pages, page))
    start = (page - 1) * size
    return {
        "code": 200,
        "items": items[start : start + size],
        "page": page,
        "size": size,
        "total": total,
        "pages": pages,
    }


def ensure_local_mp3(song_id: str, filename: str, url: str, expected_size: int = 0) -> Path:
    cache_dir = Path(STORE.config["cache_dir"]) / current_quality()
    cache_dir.mkdir(parents=True, exist_ok=True)
    target = cache_dir / filename
    if target.exists() and target.stat().st_size > 1024:
        return target
    part = cache_dir / (filename + ".part")
    ext = Path(filename).suffix.lstrip(".").lower()
    req = urllib.request.Request(url, headers={"User-Agent": "AlgerCarAgent/1.0"})
    try:
        with urllib.request.urlopen(req, timeout=DOWNLOAD_TIMEOUT) as resp, part.open("wb") as out:
            total = 0
            while True:
                chunk = resp.read(65536)
                if not chunk:
                    break
                out.write(chunk)
                total += len(chunk)
        if total < 1024 or (expected_size and abs(total - expected_size) > max(4096, expected_size * 0.02)):
            raise ValueError(f"文件大小异常: {total} / {expected_size}")
        if not is_audio_bytes(part.read_bytes()[:8192], ext):
            raise ValueError(f"返回内容不是 {ext.upper()} 音频帧")
        STORE.record_cloud(len(url) + 120, total)
        enrich_audio_tags(part, song_id, get_song_meta(song_id), ext)
        os.replace(part, target)
        return target
    except Exception:
        if part.exists():
            part.unlink()
        raise


# 无缝播放的 trim 元数据：由 PC 端扫描缓存 MP3 头尾静音并持久化，手机端只读取，不再本地解码
TRIM_WINDOW_MS = 20
TRIM_SCAN_MS = 15.0
TRIM_THRESHOLD = 180          # 约 -45 dBFS 的 16bit PCM RMS
TRIM_MARGIN_MS = 40
TRIM_SAMPLE_RATE = 8000
TRIM_INFLIGHT: set[str] = set()
TRIM_LOCK = threading.Lock()


def _ffmpeg_bin() -> str:
    """优先使用完整的 WinGet ffmpeg，其次退回 PATH 中的 ffmpeg。"""
    candidates = [
        str(Path(os.environ.get("LOCALAPPDATA", "")) / "Microsoft" / "WinGet" / "Packages"
            / "Gyan.FFmpeg_Microsoft.Winget.Source_8wekyb3d8bbwe"
            / "ffmpeg-8.1.2-full_build" / "bin" / "ffmpeg.exe"),
        shutil.which("ffmpeg") or "",
    ]
    for exe in candidates:
        if exe and Path(exe).is_file():
            return exe
    return ""


def _mp3_duration_s(path: Path, exe: str) -> float:
    try:
        r = subprocess.run([exe, "-hide_banner", "-i", str(path)],
                           stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, timeout=15)
        m = re.search(r"Duration:\s*(\d+):(\d+):(\d+(?:\.\d+)?)",
                      r.stderr.decode("utf-8", errors="replace"))
        if m:
            return int(m[1]) * 3600 + int(m[2]) * 60 + float(m[3])
    except Exception:
        pass
    return 0.0


def _decode_pcm(path: Path, exe: str, start_s: float, span_s: float) -> bytes:
    cmd = [exe, "-v", "error", "-ss", f"{start_s:.3f}", "-i", str(path),
           "-t", f"{span_s:.3f}", "-f", "s16le", "-ac", "1",
           "-ar", str(TRIM_SAMPLE_RATE), "-"]
    r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=20)
    return r.stdout


def _rms_hit_ms(pcm: bytes, first_hit: bool, origin_ms: float) -> int | None:
    samples = array.array("h")
    samples.frombytes(pcm[: len(pcm) - len(pcm) % 2])
    win = TRIM_SAMPLE_RATE * TRIM_WINDOW_MS // 1000
    hit: int | None = None
    for i in range(0, len(samples) - win + 1, win):
        chunk = samples[i:i + win]
        rms = math.sqrt(sum(v * v for v in chunk) / win)
        if rms > TRIM_THRESHOLD:
            hit = int(origin_ms + (i // win) * TRIM_WINDOW_MS)
            if first_hit:
                break
    return hit


def trim_file_path(song_id: str, quality: str | None = None, fallback_legacy: bool = True) -> Path:
    """trim 元数据按音质分目录；读取时 higher 回退旧 .trim/<id>.txt。"""
    q = current_quality() if quality is None else quality
    base = Path(STORE.config["cache_dir"]) / ".trim"
    target = base / q / f"{str(song_id)}.txt"
    if fallback_legacy and q == "higher" and not target.exists():
        legacy = base / f"{str(song_id)}.txt"
        if legacy.exists():
            return legacy
    return target


def read_trim(song_id: str, target: Path | None = None) -> tuple[int, int] | None:
    """读取已持久化的 trim；MP3 被替换（mtime 变化）时视为失效。"""
    try:
        f = trim_file_path(song_id)
        parts = f.read_text(encoding="utf-8").strip().split(",")
        if len(parts) != 3:
            return None
        start, end, mtime = int(parts[0]), int(parts[1]), int(parts[2])
        if start < 0 or end <= start:
            return None
        if target is not None and mtime != int(target.stat().st_mtime):
            return None
        return start, end
    except Exception:
        return None


def compute_and_save_trim(song_id: str, target: Path) -> tuple[int, int] | None:
    """用 ffmpeg 解码头尾各 8 秒 PCM，按 20ms 窗口 RMS 找出有效区间并保存到 PC 端。"""
    exe = _ffmpeg_bin()
    if not exe or not target.exists() or target.stat().st_size <= 1024:
        return None
    dur_s = _mp3_duration_s(target, exe)
    if dur_s < 4:
        return None
    dur_ms = int(dur_s * 1000)
    span_s = min(TRIM_SCAN_MS, dur_s / 3)
    head = _rms_hit_ms(_decode_pcm(target, exe, 0.0, span_s), True, 0.0)
    tail_start_s = max(0.0, dur_s - span_s)
    tail = _rms_hit_ms(_decode_pcm(target, exe, tail_start_s, span_s), False, tail_start_s * 1000)
    if head is None or tail is None:
        return None
    start = max(0, head - TRIM_MARGIN_MS)
    end = min(dur_ms, tail + TRIM_WINDOW_MS + TRIM_MARGIN_MS)
    if end - start < dur_ms * 0.5:
        return None
    try:
        f = trim_file_path(song_id, fallback_legacy=False)
        f.parent.mkdir(parents=True, exist_ok=True)
        f.write_text(f"{start},{end},{int(target.stat().st_mtime)}", encoding="utf-8")
    except OSError:
        pass
    return start, end


def ensure_trim(song_id: str, target: Path | None = None) -> tuple[int, int] | None:
    if target is None:
        target = song_cache_path(song_id)
    cached = read_trim(song_id, target)
    if cached:
        return cached
    return compute_and_save_trim(song_id, target)


def schedule_trim(song_id: str, target: Path) -> None:
    """后台计算 trim 并落盘，避免同一首歌并发重复解码。"""
    sid = str(song_id)
    if read_trim(sid, target):
        return
    with TRIM_LOCK:
        if sid in TRIM_INFLIGHT:
            return
        TRIM_INFLIGHT.add(sid)

    def run() -> None:
        try:
            compute_and_save_trim(sid, target)
        except Exception:
            pass
        finally:
            with TRIM_LOCK:
                TRIM_INFLIGHT.discard(sid)

    threading.Thread(target=run, daemon=True).start()


def backfill_missing_trims() -> None:
    """Agent 启动后分批为历史缓存中缺少 trim 的 MP3 补算，不阻塞接口。"""
    time.sleep(5)
    with STORE.cache_lock:
        entries = list(STORE.cache.get("meta", {}).items())
    for sid, entry in entries:
        try:
            target = song_cache_path(str(sid))
            if not target.exists() or target.stat().st_size <= 1024:
                continue
            if read_trim(str(sid), target):
                continue
            compute_and_save_trim(str(sid), target)
            time.sleep(0.05)
        except Exception:
            continue
    print("trim backfill finished")


def download_cached_mp3(song_id: str) -> tuple[Path | None, str]:
    """确保歌曲按当前音质已缓存到 PC；返回 (文件, 错误原因)。"""
    meta = get_song_meta(song_id)
    target = song_cache_path(song_id)
    if target.exists() and target.stat().st_size > 1024:
        return target, ""
    filename = song_filename(meta)
    urldata = upstream_json(
        "/song/url/v1",
        {"id": song_id, "level": current_quality(), "crypto": "weapi"},
    )
    entry = (urldata.get("data") or [{}])[0]
    url, ftype, trial = entry.get("url"), entry.get("type"), entry.get("freeTrialInfo")
    if not url or ftype not in ("mp3", "flac") or trial:
        return None, "无完整音源（需登录/VIP、格式不支持或试听）"
    try:
        return ensure_local_mp3(song_id, filename, url, _int(entry.get("size"), 0)), ""
    except Exception as exc:
        return None, f"电脑端缓存失败: {exc}"


def _id3_frame(frame_id: str, body: bytes) -> bytes:
    return frame_id.encode("ascii") + len(body).to_bytes(4, "big") + b"\x00\x00" + body


def _id3_text(frame_id: str, text: str) -> bytes:
    return _id3_frame(frame_id, b"\x03" + text.encode("utf-8"))  # 0x03 = UTF-8


def _strip_id3v2(data: bytes) -> bytes:
    if len(data) >= 10 and data[:3] == b"ID3":
        size = ((data[6] & 0x7F) << 21) | ((data[7] & 0x7F) << 14) | ((data[8] & 0x7F) << 7) | (data[9] & 0x7F)
        footer = 10 if (data[5] & 0x10) else 0
        return data[10 + size + footer:]
    return data


def _tag_fields(meta: dict) -> dict:
    ar = meta.get("ar") or meta.get("artists") or []
    artists = [a.get("name", "") for a in ar if isinstance(a, dict) and a.get("name")]
    artist = " / ".join(artists) or str(meta.get("artist") or "未知歌手")
    album = meta.get("al") or meta.get("album") or {}
    album_artists = [
        a.get("name", "") for a in (album.get("ar") or [])
        if isinstance(a, dict) and a.get("name")
    ]
    published = _int(meta.get("publishTime"))
    genres = meta.get("tag") or []
    return {
        "title": str(meta.get("name") or meta.get("title") or "未知歌曲"),
        "artist": artist,
        "album": str(album.get("name") or ""),
        "album_artist": " / ".join(album_artists),
        "track": str(meta.get("no")) if meta.get("no") else "",
        "year": datetime.fromtimestamp(published / 1000).strftime("%Y") if published > 0 else "",
        "genre": " / ".join(str(g) for g in genres[:5]) if isinstance(genres, list) and genres else "",
        "copyright": str(meta.get("copyright") or ""),
        "composer": str(meta.get("composers") or ""),
    }


def _fetch_lyric_text(song_id: str) -> str:
    try:
        lyric_data = upstream_json("/lyric/new", {"id": str(song_id)})
        lrc = ((lyric_data.get("lrc") or {}).get("lyric")) or ""
        yrc = ((lyric_data.get("yrc") or {}).get("lyric")) or ""
        return lrc.strip() or yrc.strip()
    except Exception as exc:
        print(f"[tag] 歌词获取失败 {song_id}: {exc}")
        return ""


def enrich_mp3_tags(path: Path, song_id: str, meta: dict) -> None:
    """补全 MP3 的 ID3v2.3 标签：标题、艺术家、唱片集、曲目/年份，以及内嵌歌词与封面。"""
    try:
        raw = path.read_bytes()
        audio = _strip_id3v2(raw)
        f = _tag_fields(meta)
        frames = bytearray()
        frames += _id3_text("TIT2", f["title"])
        frames += _id3_text("TPE1", f["artist"])
        if f["album"]:
            frames += _id3_text("TALB", f["album"])
        if f["album_artist"]:
            frames += _id3_text("TPE2", f["album_artist"])
        if f["track"]:
            frames += _id3_text("TRCK", f["track"])
        if f["year"]:
            frames += _id3_text("TYER", f["year"])
        if f["genre"]:
            frames += _id3_text("TCON", f["genre"])
        if f["copyright"]:
            frames += _id3_text("TCOP", f["copyright"])
        if f["composer"]:
            frames += _id3_text("TCOM", f["composer"])
        lyric = _fetch_lyric_text(song_id)
        if lyric:
            frames += _id3_frame("USLT", b"\x03" + b"zho\x00" + lyric.encode("utf-8"))
        cover = fetch_remote_cover(str(song_id), meta)
        if cover and len(cover[0]) >= 100:
            mime = (cover[1] or "image/jpeg").encode("latin1", "replace")
            frames += _id3_frame("APIC", b"\x03" + mime + b"\x00\x03\x00" + cover[0])
        size = len(frames)
        header = b"ID3\x03\x00\x00" + bytes([
            (size >> 21) & 0x7F, (size >> 14) & 0x7F, (size >> 7) & 0x7F, size & 0x7F
        ])
        path.write_bytes(header + bytes(frames) + audio)
        print(f"[tag] 已补全 ID3: {f['title']} - {f['artist']} (歌词={bool(lyric)}, 封面={bool(cover)})")
    except Exception as exc:
        print(f"[tag] 补全 ID3 失败 {song_id}: {exc}")


def _flac_block(block_type: int, payload: bytes, last: bool = False) -> bytes:
    return bytes([(block_type & 0x7F) | (0x80 if last else 0)]) + len(payload).to_bytes(3, "big") + payload


def _vorbis_comment_block(tags: list[tuple[str, str]]) -> bytes:
    vendor = b"NaviMusic Agent"
    out = bytearray(len(vendor).to_bytes(4, "little") + vendor)
    out += len(tags).to_bytes(4, "little")
    for key, value in tags:
        item = f"{key}={value}".encode("utf-8")
        out += len(item).to_bytes(4, "little") + item
    return bytes(out)


def _flac_picture_block(data: bytes, mime: str) -> bytes:
    mime_b = (mime or "image/jpeg").encode("latin1", "replace")
    out = bytearray((3).to_bytes(4, "big"))  # 3 = 前置封面
    out += len(mime_b).to_bytes(4, "big") + mime_b
    out += (0).to_bytes(4, "big")            # 描述为空
    out += (0).to_bytes(4, "big") * 4        # 宽、高、色深、索引色数
    out += len(data).to_bytes(4, "big") + data
    return bytes(out)


def enrich_flac_tags(path: Path, song_id: str, meta: dict) -> None:
    """给 FLAC 写入 VORBIS_COMMENT + PICTURE 元数据块，保留 STREAMINFO 等原有块。"""
    try:
        raw = path.read_bytes()
        if not raw.startswith(b"fLaC"):
            return
        f = _tag_fields(meta)
        pos = 4
        kept: list[tuple[int, bytes]] = []
        last = False
        while pos + 4 <= len(raw) and not last:
            head = raw[pos]
            last = bool(head & 0x80)
            btype = head & 0x7F
            blen = int.from_bytes(raw[pos + 1:pos + 4], "big")
            payload = raw[pos + 4:pos + 4 + blen]
            pos += 4 + blen
            if btype not in (4, 6):  # 替换旧的 VORBIS_COMMENT / PICTURE
                kept.append((btype, payload))
        tags = [
            ("TITLE", f["title"]),
            ("ARTIST", f["artist"]),
            ("ALBUM", f["album"]),
            ("ALBUMARTIST", f["album_artist"]),
            ("TRACKNUMBER", f["track"]),
            ("DATE", f["year"]),
            ("GENRE", f["genre"]),
            ("COPYRIGHT", f["copyright"]),
            ("COMPOSER", f["composer"]),
        ]
        tags = [(k, v) for k, v in tags if v]
        lyric = _fetch_lyric_text(song_id)
        if lyric:
            tags.append(("LYRICS", lyric))
        blocks = kept + [(4, _vorbis_comment_block(tags))]
        cover = fetch_remote_cover(str(song_id), meta)
        if cover and len(cover[0]) >= 100:
            blocks.append((6, _flac_picture_block(cover[0], cover[1])))
        out = bytearray(b"fLaC")
        for i, (btype, payload) in enumerate(blocks):
            out += _flac_block(btype, payload, last=(i == len(blocks) - 1))
        out += raw[pos:]
        path.write_bytes(out)
        print(f"[tag] 已补全 FLAC: {f['title']} - {f['artist']} (歌词={bool(lyric)}, 封面={bool(cover)})")
    except Exception as exc:
        print(f"[tag] 补全 FLAC 失败 {song_id}: {exc}")


def extract_flac_cover(path: Path) -> tuple[bytes, str] | None:
    """读取 FLAC 内嵌 PICTURE 块作为封面。"""
    try:
        with path.open("rb") as fh:
            if fh.read(4) != b"fLaC":
                return None
            while True:
                head = fh.read(4)
                if len(head) < 4:
                    return None
                last = bool(head[0] & 0x80)
                btype = head[0] & 0x7F
                blen = int.from_bytes(head[1:4], "big")
                payload = fh.read(blen)
                if btype == 6 and len(payload) >= 32:
                    mime_len = int.from_bytes(payload[4:8], "big")
                    p = 8 + mime_len
                    desc_len = int.from_bytes(payload[p:p + 4], "big")
                    p += 4 + desc_len + 16  # 宽/高/色深/索引色数
                    mime = payload[8:8 + mime_len].decode("latin1", "replace")
                    data = payload[p:]
                    if data and mime.startswith("image/"):
                        return data, mime
                if last:
                    return None
    except Exception:
        return None


def enrich_audio_tags(path: Path, song_id: str, meta: dict, ext: str) -> None:
    if ext.lower() == "flac":
        enrich_flac_tags(path, song_id, meta)
    else:
        enrich_mp3_tags(path, song_id, meta)


class AgentHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    server_version = "AlgerCarAgent/1.0"

    def log_message(self, fmt: str, *args) -> None:
        print(f"[{datetime.now().strftime('%H:%M:%S')}] {self.address_string()} {fmt % args}")

    def _json(self, code: int, obj: dict, extra_headers: dict | None = None) -> None:
        raw = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Player-Token")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, HEAD, OPTIONS")
        for k, v in (extra_headers or {}).items():
            self.send_header(k, v)
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(raw)
        STORE.record(0, 0, 0)

    def _authorized(self) -> bool:
        token = STORE.config.get("token", "")
        supplied = self.headers.get("X-Player-Token", "")
        if not supplied:
            supplied = urllib.parse.parse_qs(
                urllib.parse.urlsplit(self.path).query
            ).get("token", [""])[0]
        return bool(token) and hmac.compare_digest(token, supplied)

    def _body(self) -> bytes:
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        return self.rfile.read(length) if length > 0 else b""

    def do_GET(self) -> None:
        self._dispatch()

    def do_POST(self) -> None:
        self._dispatch()

    def do_HEAD(self) -> None:
        self._dispatch()

    def do_OPTIONS(self) -> None:
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Headers", "Content-Type, X-Player-Token")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, HEAD, OPTIONS")
        self.send_header("Content-Length", "0")
        self.end_headers()

    def end_headers(self) -> None:
        # 禁用 keep-alive：避免 OkHttp / MediaPlayer 复用被切歌中断的陈旧连接
        self.send_header("Connection", "close")
        self.close_connection = True
        super().end_headers()

    def _dispatch(self) -> None:
        if not self._authorized():
            self._json(401, {"code": 401, "msg": "需要有效的 X-Player-Token"})
            return
        parts = urllib.parse.urlsplit(self.path)
        if parts.path.startswith("/car/"):
            try:
                self._handle_car(parts)
            except (ConnectionResetError, BrokenPipeError, ConnectionAbortedError):
                return  # 客户端切歌主动断开，属正常现象
            except Exception as exc:
                try:
                    self._json(500, {"code": 500, "msg": str(exc)})
                except (ConnectionResetError, BrokenPipeError, ConnectionAbortedError):
                    return
        else:
            self._forward(parts)

    def _forward(self, parts: urllib.parse.SplitResult) -> None:
        query = [
            (k, v)
            for k, v in urllib.parse.parse_qsl(parts.query, keep_blank_values=True)
            if k.lower() not in BLOCKED_QUERY and k.lower() != "token"
        ]
        query.append(("timestamp", str(int(time.time() * 1000))))
        path = parts.path + "?" + urllib.parse.urlencode(query)
        body = self._body()
        req_up = max(0, len(body) + len(self.headers))
        hop = {"host", "connection", "keep-alive", "transfer-encoding", "upgrade", "content-length"}
        headers = {k: v for k, v in self.headers.items() if k.lower() not in hop}
        headers["User-Agent"] = "AlgerCarAgent/1.0"
        cookie = STORE.config.get("cookie", "")
        if cookie and "cookie" not in {k.lower() for k in headers}:
            headers["Cookie"] = cookie
        try:
            conn = http.client.HTTPConnection("127.0.0.1", upstream_port(), timeout=UPSTREAM_TIMEOUT)
            conn.request(self.command, path, body=body or None, headers=headers)
            resp = conn.getresponse()
            self.send_response(resp.status)
            resp_headers = dict(resp.getheaders())
            send_len = resp_headers.get("Content-Length")
            for k, v in resp.getheaders():
                if k.lower() not in hop | {"content-length", "access-control-allow-origin"}:
                    self.send_header(k, v)
            self.send_header("Access-Control-Allow-Origin", "*")
            if send_len is not None:
                self.send_header("Content-Length", send_len)
            self.end_headers()
            down = 0
            if self.command != "HEAD":
                while True:
                    chunk = resp.read(65536)
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    down += len(chunk)
            conn.close()
            STORE.record_cloud(req_up, down)
        except (OSError, http.client.HTTPException) as exc:
            self._json(502, {"code": 502, "msg": f"无法连接内置网易云 API ({upstream_port()}): {exc}"})

    def _handle_car(self, parts: urllib.parse.SplitResult) -> None:
        q = {k: v for k, v in urllib.parse.parse_qsl(parts.query, keep_blank_values=True)}
        force = q.get("force") == "1"
        path = parts.path
        if path == "/car/status":
            self._json(200, {
                "code": 200,
                "listen": f"{STORE.config['listen_host']}:{STORE.config['listen_port']}",
                "upstream_port": upstream_port(),
                "logged_in": bool(STORE.config.get("cookie")),
                "uid": STORE.config.get("uid", ""),
                "cache_dir": STORE.config["cache_dir"],
                "quality": current_quality(),
                "qualityLevels": [
                    {"level": k, "ext": v[0], "label": v[2]}
                    for k, v in QUALITY_LEVELS.items()
                ],
                "days": MAX_DAYS,
                "today": sum((d["total"] for d in STORE.stats() if d["day"] == datetime.now().date().isoformat()), 0),
                "cloud_today": sum((d["cloud_total"] for d in STORE.stats() if d["day"] == datetime.now().date().isoformat()), 0),
                "cache_today": sum((d["cache_down"] for d in STORE.stats() if d["day"] == datetime.now().date().isoformat()), 0),
            })
            return
        if path == "/car/login/qr/key":
            self._json(200, upstream_json("/login/qr/key"))
            return
        if path == "/car/login/qr/create":
            self._json(200, upstream_json("/login/qr/create", {"key": q.get("key", ""), "qrimg": True}))
            return
        if path == "/car/login/qr/check":
            data = upstream_json("/login/qr/check", {"key": q.get("key", ""), "noCookie": True})
            if data.get("code") == 803 and data.get("cookie"):
                STORE.config["cookie"] = data["cookie"]
                account = upstream_json("/user/account")
                profile = (account.get("profile") or {})
                STORE.config["uid"] = str(profile.get("userId", ""))
                STORE.save_config()
                data = {"code": 803, "msg": "登录成功，cookie 已保存在本机", "uid": STORE.config["uid"]}
            self._json(200, data)
            return
        if path == "/car/quality":
            level = q.get("level", "").lower()
            if level not in QUALITY_LEVELS:
                self._json(400, {
                    "code": 400, "msg": "不支持的音质", "levels": list(QUALITY_LEVELS)
                })
                return
            if STORE.config.get("quality") != level:
                STORE.config["quality"] = level
                STORE.save_config()
            self._json(200, {
                "code": 200, "quality": level,
                "ext": quality_ext(level), "label": QUALITY_LEVELS[level][2],
                "msg": f"音质已切换为 {QUALITY_LEVELS[level][2]}",
            })
            return
        if path == "/car/categories":
            self._car_categories(q)
            return
        if path == "/car/playlists":
            self._car_playlists(q)
            return
        if path == "/car/hot_playlists":
            self._json(200, page_slice(
                fetch_hot_playlists(force), _int(q.get("page"), 1), _int(q.get("size"), 20)
            ))
            return
        if path == "/car/my_playlists":
            uid, all_pl = fetch_my_playlists(force)
            group = q.get("group", "all")
            if group == "created":
                items = [p for p in all_pl if p["isMine"]]
            elif group == "subscribed":
                items = [p for p in all_pl if p["isSubscribed"]]
            elif group == "liked":
                items = [p for p in all_pl if p["isLiked"]]
            else:
                items = all_pl
            result = page_slice(items, _int(q.get("page"), 1), _int(q.get("size"), 100))
            liked_id = next((p["id"] for p in all_pl if p["isLiked"]), "")
            result.update({
                "uid": uid,
                "likedId": liked_id,
                "named": {
                    "我的收藏": next((p["id"] for p in all_pl if p["name"] == "我的收藏"), ""),
                    "我的喜欢": next((p["id"] for p in all_pl if p["name"] == "我的喜欢"), ""),
                },
                "counts": {
                    "created": sum(1 for p in all_pl if p["isMine"]),
                    "subscribed": sum(1 for p in all_pl if p["isSubscribed"]),
                },
            })
            self._json(200, result)
            return
        if path == "/car/playlist_songs":
            pid = q.get("id") or q.get("playlistId")
            if not pid:
                self._json(400, {"code": 400, "msg": "缺少 id"})
                return
            self._json(200, {"code": 200, "items": fetch_playlist_songs(str(pid), force)})
            return
        if path == "/car/daily_recommend":
            songs = fetch_daily_recommend(force)
            self._json(200, {
                "code": 200, "items": songs, "total": len(songs),
                "size": max(1, len(songs)), "pages": 1,
            })
            return
        if path == "/car/intelligence_songs":
            songs = fetch_intelligence_songs(q.get("pid", ""), q.get("id", ""), force)
            self._json(200, {
                "code": 200, "items": songs, "total": len(songs),
                "size": max(1, len(songs)), "pages": 1,
            })
            return
        if path == "/car/trim":
            song_id = q.get("id", "")
            if not song_id:
                self._json(400, {"code": 400, "msg": "缺少 id"})
                return
            target = song_cache_path(song_id)
            cached = read_trim(song_id, target)
            if cached:
                self._json(200, {
                    "code": 200, "startMs": cached[0], "endMs": cached[1], "ready": True
                })
            else:
                # 首次没有就 pass，后台异步计算，下次播放同一首歌即可命中
                if target.exists() and target.stat().st_size > 1024:
                    schedule_trim(song_id, target)
                self._json(200, {"code": 200, "startMs": 0, "endMs": 0, "ready": False})
            return
        if path == "/car/prefetch":
            song_id = q.get("id", "")
            if not song_id:
                self._json(400, {"code": 400, "msg": "缺少 id"})
                return
            STORE.record_quality(current_quality())
            target, err = download_cached_mp3(song_id)
            if target is None:
                self._json(200, {"code": 200, "ready": False, "msg": err})
                return
            schedule_trim(song_id, target)
            cached = read_trim(song_id, target)
            self._json(200, {
                "code": 200, "ready": True,
                "trimReady": bool(cached),
                "startMs": cached[0] if cached else 0,
                "endMs": cached[1] if cached else 0,
            })
            return
        if path == "/car/songs":
            self._car_songs(q, force)
            return
        if path == "/car/top100":
            self._car_top100(q, force)
            return
        if path == "/car/search":
            self._car_search(q)
            return
        if path == "/car/lyric":
            self._json(200, upstream_json("/lyric/new", {"id": q.get("id", "")}))
            return
        if path == "/car/favorites":
            self._car_favorites(q)
            return
        if path == "/car/like":
            like = q.get("like", "true")
            if like not in ("true", "false"):
                like = "true"
            self._json(200, upstream_json("/like", {"id": q.get("id", ""), "like": like}))
            return
        if path == "/car/isliked":
            self._car_isliked(q)
            return
        if path == "/car/stream":
            self._car_stream(q)
            return
        if path == "/car/cover":
            self._car_cover(q)
            return
        if path == "/car/unplayable":
            self._json(200, {"code": 200, "items": STORE.bad_items()})
            return
        if path == "/car/mark_bad":
            STORE.mark_bad(q.get("id", ""), q.get("name", ""), q.get("artist", ""), q.get("reason", ""))
            self._json(200, {"code": 200, "msg": "已加入不可播放列表"})
            return
        if path == "/car/unmark_bad":
            removed = STORE.unmark_bad(q.get("id", ""))
            self._json(200, {"code": 200, "removed": removed})
            return
        if path == "/car/unplayable/recheck":
            threading.Thread(target=recheck_unplayable, daemon=True).start()
            self._json(200, {"code": 200, "msg": "已开始重检不可播放列表"})
            return
        self._json(404, {"code": 404, "msg": "未知 /car 接口"})

    def _car_categories(self, q: dict) -> None:
        fixed = ["收藏较高 TOP100", "我的收藏", "我喜欢的音乐", "全部歌曲", "最近播放", "已下载本地"]
        hot = upstream_json("/playlist/hot")
        cats = upstream_json("/playlist/catlist")
        items = list(fixed)
        for tag in hot.get("tags") or []:
            name = tag.get("name") if isinstance(tag, dict) else None
            if name and name not in items:
                items.append(name)
        for tag in cats.get("sub") or []:
            name = tag.get("name") if isinstance(tag, dict) else None
            if name and name not in items:
                items.append(name)
        self._json(200, page_slice(items, _int(q.get("page"), 1), _int(q.get("size"), 12)))

    def _car_playlists(self, q: dict) -> None:
        size = max(1, min(50, _int(q.get("size"), 20)))
        page = max(1, _int(q.get("page"), 1))
        data = upstream_json(
            "/top/playlist",
            {
                "cat": q.get("cat") or "全部",
                "order": q.get("order") or "hot",
                "limit": size,
                "offset": (page - 1) * size,
            },
        )
        playlists = data.get("playlists") or []
        total = _int(data.get("total"), 0)
        self._json(200, {
            "code": 200,
            "items": playlists,
            "page": page,
            "size": size,
            "total": total,
            "pages": max(1, (total + size - 1) // size) if total else page + (1 if len(playlists) == size else 0),
        })

    def _car_songs(self, q: dict, force: bool = False) -> None:
        pid = q.get("playlistId") or q.get("id")
        if not pid:
            self._json(400, {"code": 400, "msg": "缺少 playlistId"})
            return
        songs = fetch_playlist_songs(pid, force)
        self._json(200, page_slice(songs, _int(q.get("page"), 1), _int(q.get("size"), 20)))

    def _car_top100(self, q: dict, force: bool = False) -> None:
        data = upstream_json("/top/playlist", {"cat": "全部", "order": "hot", "limit": 50, "offset": 0})
        playlists = sorted(
            data.get("playlists") or [],
            key=lambda p: (_int(p.get("subscribedCount")), _int(p.get("playCount"))),
            reverse=True,
        )
        songs: list[dict] = []
        for pl in playlists[:5]:
            songs.extend(fetch_playlist_songs(str(pl.get("id", "")), force))
            if len(songs) >= 100:
                break
        self._json(200, page_slice(songs[:100], _int(q.get("page"), 1), _int(q.get("size"), 20)))

    def _car_search(self, q: dict) -> None:
        keywords = (q.get("keywords") or q.get("keyword") or q.get("q") or "").strip()
        if not keywords:
            self._json(400, {"code": 400, "msg": "缺少 keywords"})
            return
        # 同步搜索歌曲（type=1）与歌单（type=1000），一次请求同时返回两类结果
        fetched: dict[str, dict] = {}

        def fetch(kind: str, typ: int) -> None:
            try:
                fetched[kind] = upstream_json("/cloudsearch", {
                    "keywords": keywords,
                    "type": typ,
                    "limit": 100,
                    "offset": 0,
                })
            except Exception:
                fetched[kind] = {}

        threads = [
            threading.Thread(target=fetch, args=("songs", 1), daemon=True),
            threading.Thread(target=fetch, args=("playlists", 1000), daemon=True),
        ]
        for t in threads:
            t.start()
        for t in threads:
            t.join(timeout=15)

        result = (fetched.get("songs") or {}).get("result") or {}
        raw = result.get("songs") or []
        songs: list[dict] = []
        for item in raw:
            if not isinstance(item, dict):
                continue
            ar = item.get("ar") or item.get("artists") or []
            names = [a.get("name", "") for a in ar if isinstance(a, dict) and a.get("name")]
            songs.append({
                "id": str(item.get("id", "")),
                "name": item.get("name", ""),
                "artist": " / ".join(names) or "未知歌手",
            })
        pl_result = (fetched.get("playlists") or {}).get("result") or {}
        pl_raw = pl_result.get("playlists") or pl_result.get("playlist") or []
        playlists: list[dict] = []
        for item in pl_raw:
            if not isinstance(item, dict):
                continue
            creator = item.get("creator") or {}
            playlists.append({
                "id": str(item.get("id", "")),
                "name": item.get("name", ""),
                "cover": item.get("coverImgUrl", ""),
                "trackCount": _int(item.get("trackCount"), 0),
                "playCount": _int(item.get("playCount"), 0),
                "creator": creator.get("nickname", "") if isinstance(creator, dict) else "",
                "description": item.get("description", "") or "",
            })
        paged = page_slice(songs, _int(q.get("page"), 1), _int(q.get("size"), 50))
        pl_size = max(1, min(50, _int(q.get("playlistSize"), 30)))
        paged["playlists"] = playlists[:pl_size]
        paged["playlistTotal"] = len(playlists)
        self._json(200, paged)

    def _car_favorites(self, q: dict) -> None:
        cookie = STORE.config.get("cookie", "")
        if not cookie:
            self._json(301, {"code": 301, "msg": "请先在 PC Agent 上扫码登录"})
            return
        uid = STORE.config.get("uid", "")
        if not uid:
            acc = upstream_json("/user/account", cookie=cookie)
            uid = str((acc.get("profile") or {}).get("userId", ""))
            if uid:
                STORE.config["uid"] = uid
                STORE.save_config()
        ids = (upstream_json("/likelist", {"uid": uid, "noLogin": "true"}, cookie=cookie).get("ids") or [])
        songs: list[dict] = []
        for i in range(0, len(ids), 400):
            batch = ",".join(str(x) for x in ids[i : i + 400])
            detail = upstream_json("/song/detail", {"ids": batch}, cookie=cookie)
            songs.extend(detail.get("songs") or [])
        self._json(200, page_slice(songs, _int(q.get("page"), 1), _int(q.get("size"), 20)))

    def _car_isliked(self, q: dict) -> None:
        song_id = q.get("id", "")
        if not song_id:
            self._json(400, {"code": 400, "msg": "缺少 id"})
            return
        cookie = STORE.config.get("cookie", "")
        if not cookie:
            self._json(301, {"code": 301, "msg": "请先在 PC Agent 上扫码登录"})
            return
        uid = STORE.config.get("uid", "")
        if not uid:
            acc = upstream_json("/user/account", cookie=cookie)
            uid = str((acc.get("profile") or {}).get("userId", ""))
            if uid:
                STORE.config["uid"] = uid
                STORE.save_config()
        ids = upstream_json("/likelist", {"uid": uid, "noLogin": "true"}, cookie=cookie).get("ids") or []
        try:
            target = int(song_id)
        except ValueError:
            target = -1
        self._json(200, {"code": 200, "liked": target in ids})

    def _car_stream(self, q: dict) -> None:
        song_id = q.get("id", "")
        if not song_id:
            self._json(400, {"code": 400, "msg": "缺少 id"})
            return
        STORE.record_quality(current_quality())
        meta = get_song_meta(song_id)
        target, err = download_cached_mp3(song_id)
        if target is None:
            if err.startswith("无完整音源"):
                STORE.mark_bad(song_id, meta.get("name", ""), meta.get("artist", ""), err)
                self._json(422, {
                    "code": 422,
                    "msg": "该曲无完整音源（需要登录/VIP，或格式不支持/试听片段）",
                    "type": None,
                    "freeTrial": True,
                })
            else:
                # 冷缓存/网络波动导致的临时失败，不写入不可播放名单，避免清空缓存后误杀大量歌曲
                self._json(502, {"code": 502, "msg": err})
            return
        # PC 端后台补齐该曲的 trim 元数据，手机端下次请求即可命中
        schedule_trim(song_id, target)
        STORE.unmark_bad(song_id)
        filename = target.name
        size = target.stat().st_size
        range_header = self.headers.get("Range", "")
        start, end = 0, size - 1
        status = 200
        if range_header.startswith("bytes="):
            m = re.match(r"bytes=(\d*)-(\d*)", range_header)
            if m:
                s, e = m.group(1), m.group(2)
                start = int(s) if s else 0
                end = min(size - 1, int(e)) if e else size - 1
                if start > end or start >= size:
                    self.send_response(416)
                    self.send_header("Content-Range", f"bytes */{size}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                status = 206
        length = end - start + 1
        self.send_response(status)
        self.send_header("Content-Type", quality_mime(target))
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        self.send_header("Content-Disposition", f'inline; filename*=UTF-8\'\'{urllib.parse.quote(filename)}')
        self.send_header("Access-Control-Allow-Origin", "*")
        album_name = (meta.get("al") or {}).get("name") or ""
        if album_name:
            self.send_header("X-NaviMusic-Album", urllib.parse.quote(str(album_name)))
        if status == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        sent = 0
        if self.command != "HEAD":
            with target.open("rb") as f:
                f.seek(start)
                remaining = length
                while remaining > 0:
                    chunk = f.read(min(65536, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    sent += len(chunk)
                    remaining -= len(chunk)
        STORE.record_cache(sent + len(range_header))

    def _car_cover(self, q: dict) -> None:
        """封面优先级：当前音质文件内嵌封面（MP3 APIC / FLAC PICTURE）→ 上游 al.picUrl 代抓缓存 → 404。"""
        song_id = q.get("id", "")
        if not song_id:
            self._json(400, {"code": 400, "msg": "缺少 id"})
            return
        meta = get_song_meta(song_id)
        target = song_cache_path(song_id)
        found = None
        if target.exists() and target.stat().st_size > 1024:
            found = extract_id3_cover(target) or extract_flac_cover(target)
        if not found:
            found = fetch_remote_cover(song_id, meta)
        if not found:
            self._json(404, {"code": 404, "msg": "无内嵌封面且无专辑图片"})
            return
        data, mime = found
        self.send_response(200)
        self.send_header("Content-Type", mime)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "public, max-age=86400")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)
        STORE.record_cache(len(data))


_COVER_CACHE: dict[str, tuple[int, int, bytes, str]] = {}
_COVER_CACHE_LOCK = threading.Lock()


def _syncsafe(b: bytes) -> int:
    if len(b) < 4:
        return 0
    return (b[0] << 21) | (b[1] << 14) | (b[2] << 7) | b[3]


def _unsync(raw: bytes) -> bytes:
    out = bytearray()
    i = 0
    while i < len(raw):
        if raw[i] == 0xFF and i + 1 < len(raw) and raw[i + 1] == 0x00:
            out.append(0xFF)
            i += 2
        else:
            out.append(raw[i])
            i += 1
    return bytes(out)


def _skip_term(data: bytes, pos: int, enc: int) -> int:
    if enc in (1, 2):
        while pos + 1 < len(data):
            if data[pos] == 0 and data[pos + 1] == 0:
                return pos + 2
            pos += 2
        return len(data)
    z = data.find(b"\x00", pos)
    return len(data) if z < 0 else z + 1


def _detect_image_mime(data: bytes) -> str:
    if data.startswith(b"\xff\xd8\xff"):
        return "image/jpeg"
    if data.startswith(b"\x89PNG\r\n\x1a\n"):
        return "image/png"
    if data.startswith((b"GIF87a", b"GIF89a")):
        return "image/gif"
    if data.startswith(b"BM"):
        return "image/bmp"
    if data[:4] == b"RIFF" and data[8:12] == b"WEBP":
        return "image/webp"
    return ""


def extract_id3_cover(path: Path) -> tuple[bytes, str] | None:
    """从 MP3 的 ID3v2 APIC/PIC 帧中提取内嵌封面，按文件修改时间缓存。"""
    try:
        st = path.stat()
        key = f"{path}|{int(st.st_mtime)}|{st.st_size}"
        with _COVER_CACHE_LOCK:
            hit = _COVER_CACHE.get(key)
            if hit is not None:
                return hit[2], hit[3]
        with path.open("rb") as f:
            head = f.read(10)
            if len(head) < 10 or head[:3] != b"ID3":
                return None
            ver, flags = head[3], head[5]
            tag_size = _syncsafe(head[6:10])
            if tag_size <= 0 or tag_size > 16 * 1024 * 1024:
                return None
            tag = f.read(tag_size)
        if len(tag) < tag_size:
            return None
        if flags & 0x80:
            tag = _unsync(tag)
        pos = 0
        if flags & 0x40:
            if pos + 4 > len(tag):
                return None
            if ver >= 4:
                pos += _syncsafe(tag[pos:pos + 4])
            else:
                pos += int.from_bytes(tag[pos:pos + 4], "big") + 4
        limit = len(tag) - (10 if (flags & 0x10) else 0)
        fallback = None
        while pos + 10 <= limit:
            fid = tag[pos:pos + 4]
            if fid == b"\x00\x00\x00\x00":
                break
            if not all(65 <= c <= 90 or 48 <= c <= 57 for c in fid):
                break
            fsz = _syncsafe(tag[pos + 4:pos + 8]) if ver >= 4 else int.from_bytes(tag[pos + 4:pos + 8], "big")
            fflags = tag[pos + 8:pos + 10]
            body_start = pos + 10
            body_end = body_start + fsz
            if body_end > limit:
                break
            pos = body_end
            body = tag[body_start:body_end]
            if ver >= 4 and (fflags[1] & 0x01):
                body = body[4:]
            if ver >= 4 and (fflags[1] & 0x02):
                body = _unsync(body)
            name = fid.decode("ascii")
            if name == "PIC" and len(body) >= 6:
                enc = body[0]
                fmt = body[1:4].decode("latin1", "replace").upper()
                pictype = body[4]
                mime = {"JPG": "image/jpeg", "JPEG": "image/jpeg", "PNG": "image/png",
                        "GIF": "image/gif", "BMP": "image/bmp"}.get(fmt, "")
                img = body[_skip_term(body, 5, enc):]
            elif name == "APIC" and len(body) >= 5:
                enc = body[0]
                z = body.find(b"\x00", 1)
                if z < 0 or z + 1 >= len(body):
                    continue
                mime = body[1:z].decode("latin1", "replace").lower()
                pictype = body[z + 1]
                img = body[_skip_term(body, z + 2, enc):]
            else:
                continue
            if len(img) < 100:
                continue
            detected = _detect_image_mime(img)
            if not detected and not mime.startswith("image/"):
                continue
            result = (img, detected or mime or "image/jpeg")
            if pictype == 3:
                with _COVER_CACHE_LOCK:
                    _COVER_CACHE[key] = (int(st.st_mtime), st.st_size, img, result[1])
                    if len(_COVER_CACHE) > 24:
                        _COVER_CACHE.clear()
                return result
            if fallback is None:
                fallback = result
        if fallback is not None:
            with _COVER_CACHE_LOCK:
                _COVER_CACHE[key] = (int(st.st_mtime), st.st_size, fallback[0], fallback[1])
                if len(_COVER_CACHE) > 24:
                    _COVER_CACHE.clear()
            return fallback
    except Exception:
        return None
    return None


def fetch_remote_cover(song_id: str, meta: dict) -> tuple[bytes, str] | None:
    """从上游歌曲详情的 al.picUrl 代抓专辑封面，缓存到 cache_dir/.covers。"""
    try:
        safe_id = re.sub(r"[^A-Za-z0-9_-]", "", str(song_id))[:64]
        if not safe_id:
            return None
        cover_dir = Path(STORE.config["cache_dir"]) / ".covers"
        cover_file = cover_dir / (safe_id + ".jpg")
        if cover_file.exists() and cover_file.stat().st_size > 100:
            st = cover_file.stat()
            key = f"remote|{cover_file}|{int(st.st_mtime)}|{st.st_size}"
            with _COVER_CACHE_LOCK:
                hit = _COVER_CACHE.get(key)
                if hit is not None:
                    return hit[2], hit[3]
            data = cover_file.read_bytes()
            mime = _detect_image_mime(data)
            if mime:
                with _COVER_CACHE_LOCK:
                    _COVER_CACHE[key] = (int(st.st_mtime), st.st_size, data, mime)
                    if len(_COVER_CACHE) > 24:
                        _COVER_CACHE.clear()
                return data, mime
        album = meta.get("al") or meta.get("album") or {}
        url = str(album.get("picUrl") or "")
        if not url.startswith(("http://", "https://")):
            return None
        if "?" not in url:
            url += "?param=800y800"
        req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0"})
        with urllib.request.urlopen(req, timeout=12) as resp:
            data = resp.read(4 * 1024 * 1024)
        mime = _detect_image_mime(data)
        if not mime or len(data) < 100:
            return None
        STORE.record_cloud(len(url) + 80, len(data))
        cover_dir.mkdir(parents=True, exist_ok=True)
        tmp = cover_dir / (safe_id + ".jpg.tmp")
        tmp.write_bytes(data)
        tmp.replace(cover_file)
        st = cover_file.stat()
        key = f"remote|{cover_file}|{int(st.st_mtime)}|{st.st_size}"
        with _COVER_CACHE_LOCK:
            _COVER_CACHE[key] = (int(st.st_mtime), st.st_size, data, mime)
            if len(_COVER_CACHE) > 24:
                _COVER_CACHE.clear()
        return data, mime
    except Exception:
        return None


def _int(value, default: int = 0) -> int:
    try:
        return int(value)
    except (TypeError, ValueError):
        return default


def probe_song(song_id: str) -> tuple[bool, str]:
    """检测单曲是否可获得当前音质的完整音频，必要时缓存到本机。"""
    meta = get_song_meta(song_id)
    target = song_cache_path(song_id)
    if target.exists() and target.stat().st_size > 1024:
        return True, ""
    filename = song_filename(meta)
    urldata = upstream_json(
        "/song/url/v1",
        {"id": song_id, "level": current_quality(), "crypto": "weapi"},
    )
    entry = (urldata.get("data") or [{}])[0]
    url, ftype, trial = entry.get("url"), entry.get("type"), entry.get("freeTrialInfo")
    if not url or ftype not in ("mp3", "flac") or trial:
        return False, "无完整音源（需登录/VIP、格式不支持或试听）"
    try:
        ensure_local_mp3(song_id, filename, url, _int(entry.get("size"), 0))
    except Exception as exc:
        return False, f"缓存失败: {exc}"
    return True, ""


def recheck_unplayable() -> tuple[int, int]:
    """重检不可播放列表，恢复可用歌曲并返回 (恢复数, 仍不可用数)。"""
    items = STORE.bad_items()
    recovered, still_bad = 0, 0
    for item in items:
        sid = item.get("id", "")
        if not sid:
            continue
        try:
            ok, reason = probe_song(sid)
        except Exception as exc:
            ok, reason = False, f"重检失败: {exc}"
        # 历史版本曾把「缓存失败」误记为不可播放，重检时直接恢复
        if ok or reason.startswith("缓存失败") or reason.startswith("重检失败"):
            STORE.unmark_bad(sid)
            recovered += 1
        else:
            STORE.mark_bad(sid, item.get("name", ""), item.get("artist", ""), reason)
            still_bad += 1
    return recovered, still_bad


class AgentGUI:
    def __init__(self, root: tk.Tk, server: ThreadingHTTPServer) -> None:
        self.root = root
        self.server = server
        self.root.title("NaviMusic PC Agent · 监听 *:30488")
        self.root.geometry("1020x820")
        self.root.minsize(860, 680)
        self._build()
        verify_saved_login()
        self.refresh()

    def _build(self) -> None:
        top = ttk.Frame(self.root, padding=(12, 10))
        top.pack(fill="x")
        ttk.Label(top, text="NaviMusic PC Agent", font=("Microsoft YaHei", 16, "bold")).grid(row=0, column=0, sticky="w")
        self.status_var = tk.StringVar(value="")
        ttk.Label(top, textvariable=self.status_var, foreground="#3B6EA5").grid(row=1, column=0, sticky="w", pady=(4, 0))

        btns = ttk.Frame(top)
        btns.grid(row=0, column=1, rowspan=2, sticky="e")
        ttk.Button(btns, text="检查登录态", command=self.check_login).pack(side="left", padx=4)
        ttk.Button(btns, text="二维码登录", command=self.qr_login).pack(side="left", padx=4)
        ttk.Button(btns, text="复制 Token", command=self.copy_token).pack(side="left", padx=4)
        ttk.Button(btns, text="打开缓存目录", command=self.open_cache).pack(side="left", padx=4)
        ttk.Button(btns, text="刷新统计", command=self.refresh).pack(side="left", padx=4)

        summary = ttk.Frame(self.root, padding=(12, 0))
        summary.pack(fill="x")
        self.today_var = tk.StringVar(value="今日 云端 0 MB / PC 缓存 0 MB")
        self.total_var = tk.StringVar(value="近 30 天 云端 0 MB / PC 缓存 0 MB")
        self.audio_var = tk.StringVar(value="云端上行 0 MB")
        ttk.Label(summary, textvariable=self.today_var, font=("Microsoft YaHei", 12, "bold")).pack(side="left", padx=(0, 24))
        ttk.Label(summary, textvariable=self.total_var, font=("Microsoft YaHei", 12)).pack(side="left", padx=(0, 24))
        ttk.Label(summary, textvariable=self.audio_var, font=("Microsoft YaHei", 12)).pack(side="left")

        chart_frame = ttk.LabelFrame(self.root, text="近 30 天每日流量（蓝色 = 云端流量，琥珀 = PC 缓存流量）", padding=8)
        chart_frame.pack(fill="both", expand=True, padx=12, pady=8)
        self.canvas = tk.Canvas(chart_frame, bg="#0F1620", highlightthickness=0)
        self.canvas.pack(fill="both", expand=True)

        table_frame = ttk.LabelFrame(self.root, text="每日明细（云端/PC 缓存分开，含各音质音频请求次数，最多 30 天）", padding=6)
        table_frame.pack(fill="x", padx=12, pady=(0, 8))
        cols = ("day", "cloud_down", "cloud_up", "cloud_total", "cache_down", "total", "requests",
                "q_standard", "q_higher", "q_exhigh", "q_lossless")
        self.tree = ttk.Treeview(table_frame, columns=cols, show="headings", height=5)
        headings = {
            "day": "日期", "cloud_down": "云端下行", "cloud_up": "云端上行",
            "cloud_total": "云端合计", "cache_down": "PC 缓存",
            "total": "总流量", "requests": "请求数",
            "q_standard": "标准", "q_higher": "较高",
            "q_exhigh": "极高", "q_lossless": "无损",
        }
        for c in cols:
            self.tree.heading(c, text=headings[c])
            self.tree.column(c, width=88, anchor="center", stretch=False)
        self.tree.column("day", width=105)
        self.tree.column("requests", width=64)
        for c in ("q_standard", "q_higher", "q_exhigh", "q_lossless"):
            self.tree.column(c, width=54)
        sb = ttk.Scrollbar(table_frame, orient="vertical", command=self.tree.yview)
        self.tree.configure(yscrollcommand=sb.set)
        self.tree.pack(side="left", fill="both", expand=True)
        sb.pack(side="right", fill="y")

        bad_frame = ttk.LabelFrame(self.root, text="不可播放列表（APK 自动跳过，可重检恢复）", padding=6)
        bad_frame.pack(fill="both", expand=True, padx=12, pady=(0, 8))
        bad_cols = ("id", "name", "artist", "reason", "time", "fails")
        self.bad_tree = ttk.Treeview(bad_frame, columns=bad_cols, show="headings", height=5)
        bad_headings = {
            "id": "歌曲 ID", "name": "歌曲", "artist": "歌手",
            "reason": "异常原因", "time": "记录时间", "fails": "次数",
        }
        widths = {"id": 100, "name": 180, "artist": 140, "reason": 300, "time": 150, "fails": 50}
        for c in bad_cols:
            self.bad_tree.heading(c, text=bad_headings[c])
            self.bad_tree.column(c, width=widths[c], anchor="w")
        bad_sb = ttk.Scrollbar(bad_frame, orient="vertical", command=self.bad_tree.yview)
        self.bad_tree.configure(yscrollcommand=bad_sb.set)
        self.bad_tree.pack(side="left", fill="both", expand=True)
        bad_sb.pack(side="right", fill="y")
        bad_btns = ttk.Frame(bad_frame)
        bad_btns.pack(fill="x", pady=(6, 0))
        ttk.Button(bad_btns, text="重检不可播放列表", command=self.recheck_bad).pack(side="left", padx=4)
        ttk.Button(bad_btns, text="清空列表", command=self.clear_bad).pack(side="left", padx=4)
        self.bad_count_var = tk.StringVar(value="")
        ttk.Label(bad_btns, textvariable=self.bad_count_var, foreground="#A05A2C").pack(side="left", padx=10)

        cfg = ttk.Frame(self.root, padding=(12, 0, 12, 10))
        cfg.pack(fill="x")
        ttk.Label(cfg, text="上游端口").pack(side="left")
        self.up_var = tk.StringVar(value=str(STORE.config["upstream_port"]))
        ttk.Entry(cfg, textvariable=self.up_var, width=7).pack(side="left", padx=(4, 12))
        ttk.Label(cfg, text="音质").pack(side="left")
        self.quality_var = tk.StringVar(value=_quality_label(current_quality()))
        ttk.Combobox(cfg, textvariable=self.quality_var, width=20, state="readonly",
                     values=[v[2] for v in QUALITY_LEVELS.values()]).pack(side="left", padx=(4, 12))
        ttk.Button(cfg, text="保存设置", command=self.save_settings).pack(side="left", padx=4)
        ttk.Button(cfg, text="退出", command=self.on_close).pack(side="right")

        self.root.protocol("WM_DELETE_WINDOW", self.on_close)
        self.root.after(5000, self._tick)

    def _tick(self) -> None:
        self.refresh()
        self.root.after(5000, self._tick)

    def refresh(self) -> None:
        stats = STORE.stats()
        by_day = {d["day"]: d for d in stats}
        today = datetime.now().date().isoformat()
        today_row = by_day.get(today, {})
        self.today_var.set(
            f"今日 云端 {fmt_size(today_row.get('cloud_total', 0))} / PC 缓存 {fmt_size(today_row.get('cache_down', 0))}"
        )
        self.total_var.set(
            f"近 30 天 云端 {fmt_size(sum(d['cloud_total'] for d in stats))} / PC 缓存 {fmt_size(sum(d['cache_down'] for d in stats))}"
        )
        self.audio_var.set(f"云端上行累计 {fmt_size(sum(d['cloud_up'] for d in stats))}")
        self.status_var.set(
            f"监听 {STORE.config['listen_host']}:{STORE.config['listen_port']}  →  "
            f"内置网易云 API 127.0.0.1:{upstream_port()}  ｜  "
            f"{'已登录（cookie 仅存本机，不回传 APK）' if STORE.config.get('cookie') else '未登录：点「二维码登录」'}"
        )
        self._draw_chart(stats)
        self.tree.delete(*self.tree.get_children())
        for d in stats:
            self.tree.insert("", "end", values=(
                d["day"], fmt_size(d["cloud_down"]), fmt_size(d["cloud_up"]),
                fmt_size(d["cloud_total"]), fmt_size(d["cache_down"]),
                fmt_size(d["total"]), d["requests"],
                d["q_standard"], d["q_higher"], d["q_exhigh"], d["q_lossless"],
            ))
        bad = STORE.bad_items()
        self.bad_count_var.set(f"共 {len(bad)} 首不可播放")
        self.bad_tree.delete(*self.bad_tree.get_children())
        for item in bad:
            self.bad_tree.insert("", "end", values=(
                item.get("id", ""), item.get("name", ""), item.get("artist", ""),
                item.get("reason", ""), item.get("time", ""), item.get("fails", 0),
            ))

    def recheck_bad(self) -> None:
        if not STORE.bad_items():
            messagebox.showinfo("重检", "当前不可播放列表为空")
            return
        self.bad_count_var.set("正在重检不可播放列表，请稍候...")

        def worker() -> None:
            recovered, still_bad = recheck_unplayable()
            self.root.after(0, lambda: (
                self.refresh(),
                messagebox.showinfo("重检完成", f"恢复可用 {recovered} 首，仍不可播放 {still_bad} 首"),
            ))

        threading.Thread(target=worker, daemon=True).start()

    def clear_bad(self) -> None:
        STORE.clear_bad()
        self.refresh()
        messagebox.showinfo("已清空", "不可播放列表已清空，所有歌曲将重新尝试播放")

    def _draw_chart(self, stats: list[dict]) -> None:
        c = self.canvas
        c.delete("all")
        w = max(320, c.winfo_width())
        h = max(180, c.winfo_height())
        by_day = {d["day"]: d for d in stats}
        days = [(datetime.now().date() - timedelta(days=i)).isoformat() for i in range(MAX_DAYS - 1, -1, -1)]
        values = [by_day.get(day, {"cloud_total": 0, "cache_down": 0}) for day in days]
        peak = max([max(v["cloud_total"], v["cache_down"]) for v in values] + [1])
        step = 10 ** max(0, len(str(int(peak))) - 1)
        ymax = ((int(peak) // step) + 1) * step
        axis_font = ("Microsoft YaHei", 9)
        labels = [fmt_size(ymax * i / 4) for i in range(5)]
        try:
            label_w = max(tkfont.Font(font=axis_font).measure(s) for s in labels)
        except Exception:
            label_w = 60
        # 按最长刻度文字动态留左边距，避免「123.4 MB」这类标签被画布裁掉
        left = max(56, label_w + 18)
        right, top, bottom = 16, 36, 34
        plot_h = max(40, h - top - bottom)
        plot_w = max(60, w - left - right)
        base = h - bottom
        for i in range(5):
            y = base - plot_h * i / 4
            c.create_line(left, y, w - right, y, fill="#243444")
            c.create_text(left - 8, y, text=labels[i], anchor="e", fill="#8EA1B8", font=axis_font)
        slot = plot_w / MAX_DAYS
        bw = max(2, (slot - 4) / 2)
        for idx, (day, v) in enumerate(zip(days, values)):
            x = left + idx * slot + 2
            cloud_h = plot_h * v["cloud_total"] / ymax
            cache_h = plot_h * v["cache_down"] / ymax
            if cloud_h > 0:
                c.create_rectangle(x, base - cloud_h, x + bw, base, fill="#4F9EE8", outline="")
            if cache_h > 0:
                c.create_rectangle(x + bw + 1, base - cache_h, x + bw * 2 + 1, base, fill="#FFC24A", outline="")
            if idx % 5 == 0 or idx == MAX_DAYS - 1:
                c.create_text(x + bw, base + 10, text=day[5:], anchor="n", fill="#8EA1B8", font=("Microsoft YaHei", 8))
        c.create_text(left, 6, text=f"峰值 {fmt_size(ymax)} / 天", anchor="nw", fill="#B7C5D8", font=axis_font)
        # 窗口较窄时隐藏图例，避免与左侧「峰值」文字叠在一起
        if w - 246 > left + 130:
            c.create_rectangle(w - 246, 6, w - 234, 18, fill="#4F9EE8", outline="")
            c.create_text(w - 230, 6, text="云端", anchor="nw", fill="#B7C5D8", font=axis_font)
            c.create_rectangle(w - 170, 6, w - 158, 18, fill="#FFC24A", outline="")
            c.create_text(w - 154, 6, text="PC 缓存", anchor="nw", fill="#B7C5D8", font=axis_font)

    def check_login(self) -> None:
        if verify_saved_login():
            self.refresh()
            messagebox.showinfo("登录正常", "本机登录态有效（cookie 仅保存在本机，不回传 APK）")
        else:
            messagebox.showwarning("未登录", "本机尚未登录或登录态已过期，请点「二维码登录」重新登录")

    def qr_login(self) -> None:
        win = tk.Toplevel(self.root)
        win.title("网易云扫码登录（cookie 仅保存本机）")
        win.geometry("360x440")
        ttk.Label(win, text="请用网易云 App 扫码，成功后 cookie 只存在本机", wraplength=320).pack(pady=10)
        label = ttk.Label(win, text="正在获取二维码...")
        label.pack()
        img_label = ttk.Label(win)
        img_label.pack(pady=8)
        key_data = upstream_json("/login/qr/key")
        key = key_data.get("data", {}).get("unikey", "")
        if not key:
            label.config(text=f"获取二维码失败: {key_data.get('msg', key_data.get('code'))}")
            return
        qr_data = upstream_json("/login/qr/create", {"key": key, "qrimg": True})
        qr_img = ((qr_data.get("data") or {}).get("qrimg") or "").split(",", 1)[-1]
        if qr_img and Image is not None:
            try:
                img = Image.open(io.BytesIO(base64.b64decode(qr_img))).resize((240, 240))
                photo = ImageTk.PhotoImage(img)
                img_label.configure(image=photo)
                img_label.image = photo
            except Exception:
                pass
        elif qrcode is not None and Image is not None:
            img = qrcode.make(f"https://music.163.com/login?codekey={key}").resize((240, 240))
            photo = ImageTk.PhotoImage(img)
            img_label.configure(image=photo)
            img_label.image = photo

        def poll() -> None:
            for _ in range(60):
                if not win.winfo_exists():
                    return
                res = upstream_json("/login/qr/check", {"key": key, "noCookie": True})
                code = res.get("code")
                if code == 803:
                    label.config(text="登录成功，cookie 已保存在本机")
                    self.root.after(0, self.refresh)
                    return
                if code in (800, 801, 802):
                    label.config(text={800: "二维码已过期", 801: "等待扫码", 802: "等待确认"}.get(code, ""))
                time.sleep(2)
            if win.winfo_exists():
                label.config(text="二维码超时，请重试")

        threading.Thread(target=poll, daemon=True).start()

    def copy_token(self) -> None:
        self.root.clipboard_clear()
        self.root.clipboard_append(STORE.config["token"])
        messagebox.showinfo("Token", "已复制 X-Player-Token，填入 APK 设置页即可")

    def open_cache(self) -> None:
        path = Path(STORE.config["cache_dir"]) / current_quality()
        path.mkdir(parents=True, exist_ok=True)
        os.startfile(str(path)) if os.name == "nt" else None

    def save_settings(self) -> None:
        port = _int(self.up_var.get(), 0)
        if not (30488 < port <= 32000):
            messagebox.showerror("错误", "上游端口须为 30489~32000（30488 由本 Agent 监听）")
            return
        STORE.config["upstream_port"] = port
        STORE.config["quality"] = _quality_from_label(self.quality_var.get())
        STORE.save_config()
        BUILTIN_UPSTREAM.ensure(port)
        self.refresh()

    def on_close(self) -> None:
        self.server.shutdown()
        BUILTIN_UPSTREAM.stop()
        self.root.destroy()


def fmt_size(num: float) -> str:
    num = float(num or 0)
    if num < 1024:
        return f"{int(num)} B"
    for unit in ("KB", "MB", "GB"):
        num /= 1024
        if num < 1024:
            return f"{num:.1f} {unit}"
    return f"{num:.1f} TB"


def setup_console() -> None:
    """Windows 下默认隐藏命令行窗口；仅显式传 --console 时显示日志窗口。"""
    if sys.stdout is None:
        sys.stdout = open(os.devnull, "w", encoding="utf-8")
    if sys.stderr is None:
        sys.stderr = open(os.devnull, "w", encoding="utf-8")
    if os.name != "nt":
        return
    try:
        import ctypes
        show = "--console" in sys.argv
        hwnd = ctypes.windll.kernel32.GetConsoleWindow()
        if not hwnd:
            return
        ctypes.windll.user32.ShowWindow(hwnd, 9 if show else 0)
        if show:
            ctypes.windll.kernel32.SetConsoleOutputCP(65001)
            ctypes.windll.kernel32.SetConsoleTitleW("NaviMusic PC Agent · 日志")
            sys.stdout = open("CONOUT$", "w", encoding="utf-8", errors="replace", buffering=1)
            sys.stderr = open("CONOUT$", "w", encoding="utf-8", errors="replace", buffering=1)
    except Exception:
        pass


def main() -> None:
    setup_console()
    # 从旧版 AlgerMusicPlayer 默认端口迁移到内置网易云 API
    if int(STORE.config.get("upstream_port", 0)) == 30489:
        STORE.config["upstream_port"] = BUILTIN_UPSTREAM_PORT
        STORE.save_config()
    host = STORE.config["listen_host"]
    port = int(STORE.config["listen_port"])
    builtin_ok = BUILTIN_UPSTREAM.ensure(upstream_port())
    server = ThreadingHTTPServer((host, port), AgentHandler)
    print(f"PC Agent 已启动: {host}:{port} -> 127.0.0.1:{upstream_port()}")
    print(f"内置网易云 API: {'已启动' if builtin_ok else '启动失败（检查 upstream/ 依赖）'}")
    print(f"本机登录态: {'有效' if verify_saved_login() else '未登录（可在 GUI 点二维码登录）'}")
    print(f"Token: {STORE.config['token']}")
    threading.Thread(target=server.serve_forever, daemon=True).start()
    threading.Thread(target=upstream_watchdog, daemon=True).start()
    threading.Thread(target=backfill_missing_trims, daemon=True).start()
    root = tk.Tk()
    AgentGUI(root, server)
    root.mainloop()


if __name__ == "__main__":
    main()

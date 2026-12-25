# 基于 AlgerMusicPlayer API 的 Android 车载极简播放器可行性评估与界面/架构设计

## 执行摘要

结论是**可行，但有三个必须先解决的前提**：AlgerMusicPlayer 的 30488 端口自 v5.1.0 起硬绑定 `127.0.0.1`，手机无法直连，必须由你在 PC/服务器上部署带鉴权与 HTTPS 的反向代理（你计划中的"域名远程访问"正是解法，但不能只做域名解析）；"我的收藏/我喜欢的音乐"与 VIP 完整音源依赖网易云登录态（`MUSIC_U` cookie），需要在 APK 设置中支持扫码或粘贴 cookie；"播放后保存为 `歌手-歌曲.mp3`"只有在接口返回渐进式 MP3 且非试听片段时才成立，返回 FLAC/M4A/HLS 时不能硬写 `.mp3` 后缀。Android 7.0（minSdk 24）侧没有不可克服的障碍，Media3 1.11.2、前台播放服务、网络安全配置与 MediaStore 落盘均可覆盖。

## 背景与需求边界

目标是在 Android 手机上做一个开车时支架使用的极简播放器：第一行显示歌曲名、右上角设置按钮；第二三行显示歌词；第四行为上一曲 / 播放暂停 / 下一曲；设置页可配置远端 API 地址、喜好与歌曲类别（我的收藏、我的喜好等）；音频数据来自 https://github.com/algerkong/AlgerMusicPlayer ，默认地址 `http://127.0.0.1:30488/`，播放后保存到本地为 `歌手-歌曲.mp3`。应用定位为个人自用侧载 APK，而非上架 Google Play 或投屏到 Android Auto 车机屏；若在 Android Auto 投屏下使用，播放界面由系统渲染，本文设计的四行自绘 UI 仅用于手机端。

## 一、AlgerMusicPlayer 30488 API 事实清单

30488 并非独立服务，而是 Electron 主进程内嵌的网易云 API 代理包 `netease-cloud-music-api-alger@4.32.0`，由 `src/main/server.ts` 的 `startMusicApi()` 调用 `serveNcmApi({ port, host: '127.0.0.1' })` 启动，端口来自 `src/main/set.json` 的 `musicApiPort: 30488`（被占用时自动 +1 重试最多 10 次）。路由由 `module/*.js` 文件名生成（`_` 替换为 `/`），**全部位于根路径，没有 `/api` 前缀**。另有独立远程控制模块 `src/main/modules/remoteControl.ts`，默认关闭、端口 31888，提供 `/api/status`、`/api/toggle-play`、`/api/prev`、`/api/next`，只控制 PC 播放，与 30488 音乐数据无关。

| 用途 | 方法 与 路径 | 关键参数 | 返回要点 |
|---|---|---|---|
| 歌曲详情 | GET `/song/detail` | `ids=id1,id2`（逗号分隔） | `songs[]{id,name,ar[].name,al.picUrl,dt,fee,privilege}` |
| 播放直链 | GET `/song/url/v1` | `id`、`level=standard/higher/exhigh/lossless/...`、**`crypto=weapi`**、可选 `cookie` | `data[]{url,br,size,type,expi,freeTrialInfo,code}`；`type` 为真实格式 |
| VIP 下载直链 | GET `/song/download/url/v1` | `id`、`level`、`cookie=MUSIC_U=...` | 需登录且 VIP；无登录态不可得完整文件 |
| 歌词 | GET `/lyric/new` | `id` | `lrc.lyric`（LRC）、`yrc.lyric`（网易逐字，格式 `[16210,3460](16210,670,0)还...`）、`tlyric.lyric`（译文）、`ytlyric` |
| 用户歌单 | GET `/user/playlist` | `uid`、`limit=30`、`offset=0` | `playlist[]{id,name,coverImgUrl,trackCount}` |
| 我喜欢的音乐 | GET `/likelist` | `uid`、`noLogin=true` | `ids[]`（乱序，桌面端会 reverse）；需登录态才能拿到自己的红心 |
| 红心操作 | GET `/like` | `id`、`like=true` 或字符串 **`like=false`** | 传 `like=0` 会被判为 true |
| 歌单详情 | GET `/playlist/detail` | `id`、`s=8` | `playlist.trackIds[]` 与不完整的 `tracks[]`，全曲需用 trackIds 再查 `/song/detail` |
| 搜索 | GET `/cloudsearch` | `keywords`、`type=1`、`limit=30`、`offset=0` | `result.song.songs[]`、歌单/专辑/歌手结果 |
| 分类与榜单 | GET `/playlist/catlist`、`/top/playlist`、`/toplist/detail` | `cat`、`order`、`limit` | 分类与榜单列表 |
| 登录态 | GET `/login/qr/key`、`/login/qr/create`、`/login/qr/check`、`/login/status`、`/user/account` | 扫码三步需 `timestamp` | 803 返回含 `MUSIC_U` 的 cookie |
| 封面 | 无独立路由 | — | 直接取 `al.picUrl` / `coverImgUrl`（网易图床，可加 `?param=WxH`） |

协议层要点：无应用自有鉴权（无 JWT/Authorization 校验），CORS 允许任意 Origin 并支持 credentials；请求必须附带 `timestamp` 以绕过服务端 2 分钟内存缓存；HTTP 状态码直接等于网易返回码（`301` 表示需要登录）；`/likelist`、`/like`、`/recommend/songs`、`/song/download/url/v1` 等接口需要在请求中透传网易云 `cookie`。Android 端只需按上述约定调用即可，但音源仅来自网易云官方源——QQ/酷狗/解锁等能力在 Electron 主进程 IPC 内（`unblock-music`、`@unblockneteasemusic/server`），30488 上没有任何解锁路由。

## 二、三个关键阻塞点与应对

第一，**网络可达性是硬阻塞**。`src/main/server.ts` 明确绑定 `host: '127.0.0.1'`，CHANGELOG v5.1.0 写明"本地音乐 API 仅监听回环地址，防止外部访问"；手机上的 `127.0.0.1` 指向手机自身，不是运行 AlgerMusicPlayer 的电脑。USB 调试阶段可用 `adb reverse tcp:30488 tcp:30488` 让手机 `127.0.0.1:30488` 转发到 PC；自用阶段需要反向代理（Nginx、frp、Tailscale、Cloudflare Tunnel 等）把服务暴露到域名并加 HTTPS 与访问鉴权。安全上必须注意：上游 `util/request.js` 允许调用者通过 `?proxy=`、`?realIP=`、`?domain=`、`?ua=`、`?crypto=` 覆盖上游请求，桌面端又把 cookie 放在 GET query 的 `?cookie=` 里；因此**不要把裸 30488 直接映射到公网**，反代层应拒绝上述覆盖参数、开启 HTTPS、加一层自有 token，并尽量把 cookie 改由 Header 或 POST body 传递，避免凭据进入访问日志。这也与上游态度一致：Docker/远程部署 PR #725 被关闭未合并，issue #599、#350 均标记 `not_planned`，项目声明仅供学习交流、禁止商业用途。

第二，**收藏与完整音源依赖登录态**。"我的收藏/我喜欢的音乐"需要 `/likelist` 与 `uid` + `MUSIC_U`；无登录或 VIP/版权受限时，`/song/url/v1` 返回 `url: null`、`code: 404` 或带 `freeTrialInfo` 的试听片段。设置页需提供"扫码登录（调用 `/login/qr/*`）或粘贴 cookie"入口，并把 cookie 持久化；同时处理 HTTP 301（登录失效，提示重新登录）与 HTTP 403/410（直链过期，重新取链）。

第三，**`歌手-歌曲.mp3` 不能无条件保证**。`/song/url/v1` 返回的 `type` 可能是 `mp3`、`flac`、`m4a` 等，`module/song_url_v1.js` 把 `encodeType: 'flac'` 写死、忽略客户端参数，真实格式必须看 `type` 或文件魔数；若返回 HLS（`.m3u8`），直接保存字节流会得到损坏的 `.mp3`。客户端应在播放触发保存前判断"渐进式 MP3 且无 `freeTrialInfo`"，满足才命名为 `歌手-歌曲.mp3`，否则跳过保存、按真实格式命名或先转码。桌面端下载器本身也是按 `fileTypeFromFile` 检测后再定扩展名。另注意本地服务并发超过 5 时容易出现 502，下载应串行或限流 ≤5。

## 三、Android 7.0（minSdk 24）技术可行性

播放引擎推荐 **AndroidX Media3 ExoPlayer 1.11.2**（2026-12-21 稳定版，minSdk 23，向下完整覆盖 API 24），配合 `MediaSessionService`、`MediaController`、`MediaButtonReceiver` 实现后台播放、常驻通知、锁屏与蓝牙/方向盘媒体键。Media3 内置音频焦点管理，免去 API 24–25 旧版 `requestAudioFocus` 与 API 26+ `AudioFocusRequest` 的手写分支。FLAC 的内置 MediaCodec 解码器自 API 27 起可用，若必须在 Android 7.0/7.1 上播 FLAC，需集成 `decoder_flac` 软件解码扩展并注意 Android 15+ 的 16KB 页对齐要求；若服务端限定返回 MP3 则可省略。上架 Google Play 需自 2026-08-31 起 targetSdk ≥36，且 targetSdk ≥34 必须声明 `FOREGROUND_SERVICE_MEDIA_PLAYBACK` 并在 Play Console 申报 FGS 类型；个人侧载不受此约束。

网络明文方面，Android 9（API 28）起默认禁止 cleartext，而 NSC（`network_security_config.xml`）自 API 24 引入、全版本可用。一旦配置 NSC，`android:usesCleartextTraffic` 会被忽略；需在 `<domain-config cleartextTrafficPermitted="true">` 中精确列出 `127.0.0.1`、`localhost`、`10.0.2.2`（模拟器宿主机）、PC 局域网 IP 与后期 HTTP 域名；Android 17（API 37）才有 localhost 隐式明文放行，API 28–36 必须显式声明。最终建议改用公网 CA 签发的 HTTPS 域名，避免明文与自签证书问题。

本地落盘统一到 `Music/AlgerMusicPlayer/歌手-歌曲.mp3`：API 24–28 写 `Environment.getExternalStoragePublicDirectory(DIRECTORY_MUSIC)/AlgerMusicPlayer/` 并申请 `WRITE_EXTERNAL_STORAGE`（声明 `android:maxSdkVersion="28"`），写完调用 `MediaScannerConnection.scanFile()`；API 29+ 走 `MediaStore.Audio.Media` + `RELATIVE_PATH=Music/AlgerMusicPlayer` + `IS_PENDING=1` → 写入 → 置 0 发布，无需存储权限。只查询本应用自有归属的媒体项（`RELATIVE_PATH` + `OWNER_PACKAGE_NAME`）配合 Room 中归一化 `(artist, title)` 的 `fileKey` 唯一索引即可完成去重，**无需申请 `READ_MEDIA_AUDIO`**。文件名需清洗 `\ / : * ? " < > |` 与控制字符、限长、空值兜底；下载先写 `.part` 临时文件，校验大小与 MP3 帧头后再发布，中断即删除，避免媒体库出现半截文件。API 31+ 从后台启动前台服务受限，需从可见 Activity 起播并支持 `onPlaybackResumption()`。

## 四、示意图与结构流程图

主页面严格四行，深色高对比（`#0B0F14` 底、白色歌名、`#FFC24A` 高亮当前歌词，对比度均 ≥7:1），歌词按时间戳整行离散切换而不是滚动动画——Google 车载质量指南 ST-1 明确禁止自动滚动文本，SA-1 禁止动画元素；按钮触控热区按车载基准 ≥76×76dp、间距 ≥24dp，播放键更大；MA-1 禁止启动自动播放。设置页一屏完成 API 地址与连通测试、类别选择、登录态与保存开关，返回键在左上角。

![APK 界面示意图](apk_mockup.png)

结构流程图包含在线/离线双路径、三级判断（API 可连通？本地已存在？是否渐进式 MP3 且非试听？）与右侧八个支撑模块，并标注具体接口路径、反代要求、登录态与存储版本分支。

![结构流程图](architecture_flow.png)

矢量原图见 `apk_mockup.svg` 与 `architecture_flow.svg`。

## 五、建议实施顺序

第一阶段打通链路：PC 端部署反代并验证 `/song/detail`、`/song/url/v1?crypto=weapi`、`/lyric/new`、`/likelist` 可用；Android 项目配置 minSdk 24 与 NSC，用 `adb reverse` 或局域网 IP 完成首次播放。第二阶段完成车载四行 UI、Media3 前台服务与 LRC/YRC 歌词解析、设置页与扫码/cookie 登录。第三阶段补齐 `歌手-歌曲.mp3` 异步保存、去重、缓存上限与离线回退，最后按真实车型做强光/夜间与蓝牙按键实测。

## 六、落地实现与真机验证（2026-12-25）

最终落地方案与早期的"APK 直连反代 + 自填 cookie"设想有两点关键调整：第一，因 AlgerMusicPlayer 的 30488 硬绑定回环且公网常见 CGNAT，改为常开电脑上运行单文件 PC Agent（`pc_agent.py`），监听 `0.0.0.0:30488`，AlgerMusicPlayer 内嵌 API 顺延至 `127.0.0.1:30489`（Agent 自动探测 30489–30498）；手机 APK 固定访问 `http://你的域名:30488/`，只保存 `X-Player-Token`，不接触 `MUSIC_U`。第二，Agent 自动从桌面端 Electron LevelDB（`%APPDATA%\AlgerMusicPlayer\Local Storage\leveldb`）读取 `MUSIC_U` 与 `__csrf`，由 `/car/*` 接口代持登录态，并附带 tkinter + SQLite GUI 显示近 30 天每日流量（`agent_traffic.db` 表 `daily(day, api_up, api_down, audio_down, requests)`，超 30 天自动清理）。

APK 使用原生 Java（minSdk 24、targetSdk 34、OkHttp 4.12.0、androidx.media 1.7.0）实现：`MainActivity` 四行主页面 + 动态分屏，窗口高度低于 320dp 时隐藏前后歌词行、缩放半透明控制键，且高度变化时实时重算；`PlaybackService` 为 `MediaPlayer` + `MediaSessionCompat` 前台服务（`foregroundServiceType="mediaPlayback"`），在 `onCreate()` 末尾立即调用 `updateSession()/startForeground`，规避 Android 8+ 的 FGS ANR；播放与保存的音频 URL 需附带 `&token=`，因为 `MediaPlayer.setDataSource()` 无法发送 `X-Player-Token` 自定义请求头，否则 Agent 返回 401 并触发 `MediaHTTPConnection.seekTo` 失败。类别、TOP100、歌单与曲目均通过 `car/categories`、`car/top100`、`car/playlists`、`car/songs`、`car/favorites`、`car/isliked`、`car/like`、`car/lyric`、`car/stream` 分页获取；`car/stream` 校验 `type=mp3` 且无 `freeTrialInfo` 后缓存 `歌手-歌曲.mp3` 并以 Range 206 返回。

在 Android 真机（Android 17）上完成端到端实测：设置页显示"已连通 · 上游端口 30489 · 桌面端已登录"；分类页 7 页、TOP100 5 页分页正常；点播 `Wiz Khalifa - See You Again` 后 MediaSession 状态为 `PLAYING(3)`，LRC 歌词逐行随时间推进；喜欢按钮标记后 `/likelist` 数量相应变化，`car/isliked` 返回 `{"code": 200, "liked": true}`；「下一曲」切到 `Justin Timberlake - Five Hundred Miles` 且歌词同步；手机 `Music/AlgerMusicPlayer/` 实测落盘 `Wiz Khalifa-See You Again.mp3`（3,673,487 字节）与 `Justin Timberlake-Five Hundred Miles.mp3`（3,320,311 字节）；模拟 1120×730（约 30% 分屏高度）时仅显示当前高亮歌词行与三个大号半透明按钮，重叠效果符合设计。应用显示名随后改为 `NaviMusic`，最终 APK 为 `NaviMusic-debug.apk`；首页中央播放按钮外新增环形播放进度条（`RoundProgressView`），并在启动时从 SharedPreferences 恢复上次播放队列、曲目与进度后自动起播，播放过程中每 5 秒及暂停/切歌/销毁时持久化状态。针对手机/车载小扬声器，设置页新增 9 组 EQ 预设（`EqPresets`，基于 60–14000Hz 参考频段与 dB 增益，按设备实际 `android.media.audiofx.Equalizer` 频段中心频率线性映射，默认「手机外放 · 清晰（推荐）」，另有车载路噪补偿、手机低音增强、人声清晰、流行、摇滚、电子、柔和夜间与关闭）。播放前增加 HEAD 预检，识别 422 无完整 MP3/VIP/试听音源并提示精确原因后自动跳过，同时忽略 `MediaPlayer` 切歌时的 `-38 (MEDIA_ERR_ABORTED)` 良性中断，消除启动时与切歌时误报「请检查网络」的问题。结构流程图已同步为 `architecture_flow.svg/png`。

针对"个别歌曲连不上导致整队停住"的问题，后续又完成一轮容错与设置优化。`pc_agent.py` 新增 `agent_unplayable.json` 持久化不可播放列表（记录歌名、歌手、异常原因、时间、失败次数），`/car/stream` 在 422/502 或缓存失败时自动写入、成功取流时自动移出；新增 `/car/unplayable`、`/car/mark_bad`、`/car/unmark_bad`、`/car/unplayable/recheck` 四个 `/car/*` 接口，GUI 增加不可播放列表 Treeview 以及"重检不可播放列表""清空列表"按钮，`probe_song()`/`recheck_unplayable()` 逐首重检并在单曲异常时继续处理后续条目。APK 侧 `PlaybackService` 在 `onCreate`/服务绑定/回到前台时同步黑名单，`play()` 通过 `ensureBadIdsLoaded()` 等待同步完成后用 `findPlayableIndex()` 跳过已标黑歌曲（全部标黑时提示到 PC Agent 重检而非死循环）；每次 `prepareAsync()` 启动 5 秒 watchdog，超时即 `player.reset()`、提示"该曲异常，即将播放下一曲"、写入黑名单并自动 `next()`；HEAD 预检失败与 `MediaPlayer` 错误统一走 `handlePlaybackFailure()`，401 仅提示检查 Token 不连跳。设置页移除"保存设置"按钮，API 地址、Token、EQ、自动保存与仅 Wi-Fi 开关修改后立即写入 SharedPreferences（EQ 同时通知服务生效）。真机验证：开关与 EQ 选择无需点保存即刻落盘；将 `Yesterday Once More`（3986241）写入 Agent 黑名单后重启 App，自动跳过并播放下一曲 `I Really Like You`，点击"重检不可播放列表"后该曲恢复；以本地桩服务模拟 5 秒无响应，首条 `/car/mark_bad` 请求携带 `reason=5 秒无响应` 且界面弹出"该曲异常，即将播放下一曲" Toast 后自动切歌；恢复 `http://你的域名:30488/` 后 MediaSession 回到 `PLAYING(3)` 正常播放。

## 局限说明

本研究以 AlgerMusicPlayer 源码、`netease-cloud-music-api-alger@4.32.0` 源码与 Android 官方文档为一手依据。按团队检索规范使用了 `wechat-article-search`（均带 `--days 365` 时间参数），但当前环境无法访问搜狗微信通道、相关关键词返回 0 条中文公众号文章，因此中文社区实践未纳入证据链。API 契约来自非官方代理包，无 SLA，上游风控与绑定策略可能变化；本项目许可声明禁止商业用途，仅适合个人自用评估。

## References

1. [AlgerMusicPlayer GitHub 仓库](https://github.com/algerkong/AlgerMusicPlayer)
2. [AlgerMusicPlayer 服务端启动源码 src/main/server.ts](https://raw.githubusercontent.com/algerkong/AlgerMusicPlayer/main/src/main/server.ts)
3. [AlgerMusicPlayer 默认配置 src/main/set.json](https://raw.githubusercontent.com/algerkong/AlgerMusicPlayer/main/src/main/set.json)
4. [AlgerMusicPlayer 客户端请求封装 src/renderer/utils/request.ts](https://raw.githubusercontent.com/algerkong/AlgerMusicPlayer/main/src/renderer/utils/request.ts)
5. [AlgerMusicPlayer 音乐 API 封装 src/renderer/api/music.ts](https://raw.githubusercontent.com/algerkong/AlgerMusicPlayer/main/src/renderer/api/music.ts)
6. [AlgerMusicPlayer 下载管理器 src/main/modules/downloadManager.ts](https://raw.githubusercontent.com/algerkong/AlgerMusicPlayer/main/src/main/modules/downloadManager.ts)
7. [AlgerMusicPlayer 远程控制源码 src/main/modules/remoteControl.ts](https://raw.githubusercontent.com/algerkong/AlgerMusicPlayer/main/src/main/modules/remoteControl.ts)
8. [netease-cloud-music-api-alger@4.32.0 server.js](https://cdn.jsdelivr.net/npm/netease-cloud-music-api-alger@4.32.0/server.js)
9. [netease-cloud-music-api-alger 接口文档](https://cdn.jsdelivr.net/npm/netease-cloud-music-api-alger@4.32.0/public/docs/home.md)
10. [AlgerMusicPlayer PR #725（Docker 部署，未合并）](https://github.com/algerkong/AlgerMusicPlayer/pull/725)
11. [AndroidX Media3 版本与 minSdk 说明](https://developer.android.com/jetpack/androidx/releases/media3)
12. [Media3 支持格式](https://developer.android.com/media/media3/exoplayer/supported-formats)
13. [Media3 后台播放与 MediaSessionService](https://developer.android.com/media/media3/session/background-playback)
14. [Android 网络安全配置 NSC](https://developer.android.com/training/articles/security-config)
15. [Android 共享存储媒体文件（MediaStore、RELATIVE_PATH、IS_PENDING）](https://developer.android.com/training/data-storage/shared/media)
16. [Android 13 行为变更（READ_MEDIA_AUDIO）](https://developer.android.com/about/versions/13/behavior-changes-13)
17. [Android 前台服务类型与 mediaPlayback](https://developer.android.com/guide/components/fg-service-types)
18. [Android 12 后台启动前台服务限制](https://developer.android.com/about/versions/12/foreground-services)
19. [Android 管理音频焦点](https://developer.android.com/media/optimize/audio-focus)
20. [Android for Cars 尺寸规范（76×76dp）](https://developers.google.com/cars/design/android-auto/design-system/sizing)
21. [Android for Cars 视觉原则（字号、对比度、夜间负极性）](https://developers.google.com/cars/design/design-foundations/visual-principles)
22. [Car App Quality 指南（ST-1、SA-1、MA-1、PE-1）](https://developer.android.com/docs/quality-guidelines/car-app-quality)
23. [Android 车载媒体应用开发](https://developer.android.com/training/cars/media)
24. [Lyricify 歌词格式规范（LRC/QRC/YRC）](https://docs.lyricify.app/lyrics/guide)
25. [Google Play 目标 API 级别要求](https://support.google.com/play/android-developer/answer/11926878)

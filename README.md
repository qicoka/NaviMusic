# NaviMusic 1.58

车载极简音乐播放器，面向 Android 7.0（minSdk 24）及以上，配合手机支架与地图分屏使用。应用显示名与包名统一为 `NaviMusic` / `com.navimusic`，本地 PC 服务、缓存目录与数据库均以 `NaviMusic` 命名。

NaviMusic 由两部分组成：手机端 APK 只保存访问 Token、播放状态、EQ 与播放模式，不接触网易云 `MUSIC_U` Cookie；常开电脑上运行 `NaviMusic_agent.py`，监听 `0.0.0.0:30488`，自动拉起 `upstream/` 内的本地网易云 API（[NeteaseCloudMusicApi](https://github.com/Binaryify/NeteaseCloudMusicApi)，默认 `127.0.0.1:30500`），不再依赖 [AlgerMusicPlayer](https://github.com/algerkong/AlgerMusicPlayer) 桌面端，登录通过 Agent 自带二维码完成，向 APK 提供 `/car/*` 接口，并按音质把完整音频缓存到本地 `Music/NaviMusic/<quality>/`（`higher` 兼容旧根目录 MP3）。手机固定访问 `http://你的域名:30488/`，经路由器端口转发落到电脑 Agent。

## 版本与提交规则

当前版本 `1.58`（`versionCode 59`）。此后每次代码修改，`versionName` 递增 `0.01`（如 `1.59`、`1.60`），`versionCode` 加 1，更新 APK 文件名 `NaviMusic-<版本>.apk`，然后提交并推送 GitHub，并在 Releases 发布对应 APK 附件，提交信息写明变更点。README 的版本记录同步更新。

| 版本 | 说明 |
|---|---|
| 1.58 | 设置页新增「头尾淡出淡进（交叉淡化）」：当前歌曲尾部淡出与下一首开头淡进各 0–10 秒可调（默认 3 秒 / 3 秒），三档无缝模式均生效；两端均大于 0 时提前 `max(淡出, 淡进)` 秒起播已预载的下一首，两播放器共享 AudioSession 并独立渐变音量，淡出与淡进都在切歌点完成；仅尾淡出时顺序淡出到切歌点，仅头淡进时切歌后渐入；启用淡化时不使用 `setNextMediaPlayer()` 自动切换，改由定时器与切歌点 `promoteNext()` 精确控制，设置变化即时生效 |
| 1.57 | 「跳过前奏 尾奏」过滤歌词中的元信息行（Intro / Outro / 作词 / 作曲 / 编曲 / 制作人 / 混音 / Lyrics by / Composed by 等）再取首尾实际演唱歌词计算有效区间，避免署名行拖慢起播或切歌；例如《欧若拉》不再从 `[00:24.523]编曲 : 吕绍淳` 起播，而是从 `[00:36.492]神秘北极圈` 前 2 秒起播；歌词展示区仍完整显示所有行，过滤后无演唱歌词时回退「跳过空白」 |
| 1.56 | 进度条与歌词统一为文件绝对时间：`positionMs()` / `durationMs()` 不再减 `trimStartMs`，无缝切歌或歌词/静音裁剪起播时进度条直接显示真实起点（如 `0:18`）而非 `0:00`；歌词高亮、车机首行字幕、双击歌词定位、划圈 seek 与断点续播全部按文件绝对时间对齐，修正此前 `trimStartMs` 量级的歌词滞后 |
| 1.55 | 设置页「无缝播放 / 头尾处理」由开关改为三档下拉：**关闭**（不裁剪头尾、仍提前预载下一首，整首播完自然切歌）、**跳过空白**（沿用 PC/手机两端头尾静音 trim，无 trim 提前 2 秒切）、**跳过前奏 尾奏**（按首行歌词前 2 秒起播、末行歌词后 3 秒切歌，无有效歌词自动回退跳过空白）；三档均提前预载下一首并共享 AudioSession，歌词有效区间与静音 trim 分开计算互不覆盖，切换模式即时重算当前曲目有效区间，兼容旧版布尔开关配置 |
| 1.54 | PC Agent 彻底脱离 AlgerMusicPlayer 桌面端：在 `upstream/` 内置本地网易云 API（NeteaseCloudMusicApi 4.34.1），Agent 启动自动拉起并看护（默认 `127.0.0.1:30500`，旧配置 `30489` 自动迁移）；移除桌面端 localStorage 明文 `MUSIC_U` 扫描与「未从桌面端读到 MUSIC_U」弹窗，登录改为 Agent 自身二维码登录并持久化本机 Cookie，GUI 改为「检查登录态 / 二维码登录」；APK 设置页测试连接文案由「桌面端已登录」改为「已登录」 |
| 1.53 | 首页顶部空间收紧：搜索、喜欢、设置三个图标统一为 44dp（紧凑布局 38dp）并顶部对齐，音质标识仍位于设置图标下方；内容区顶部 padding 由 10dp 降至 6dp，时间行与进度条上边距归零，时间行与进度条整体上移约 24dp，歌词可视区相应增大 |
| 1.52 | PC Agent 每日明细新增「标准 / 较高 / 极高 / 无损」四列，按请求发生时的音质统计 `/car/stream` 与 `/car/prefetch` 音频请求次数（`daily` 表自动迁移新增 `q_standard`/`q_higher`/`q_exhigh`/`q_lossless`，历史行补 0）；网页版顶栏设置图标下的音质标识改为可直接点击切换的下拉，与设置弹窗音质下拉双向同步，均通过 `/car/quality?level=` 联动 PC Agent 与 APK |
| 1.51 | 首页设置图标下方新增当前音质中文标识（标准 128k MP3 / 较高 192k MP3 / 极高 320k MP3 / 无损 FLAC），从设置页返回或 `onResume` 自动同步；网页版 `web/` 同步在顶栏设置图标下显示音质标识，设置弹窗新增音质下拉并通过 `/car/quality?level=` 与 PC Agent、APK 联动；修复网页版切歌后主列表「正在播放」与 `♪` 标注仍停留在首曲的问题，改为按当前歌曲 id 增量刷新主列表与队列标注，不重绘整页、不丢失滚动位置 |
| 1.50 | 四档音质选择（含无损 FLAC）：设置页「播放与音效」新增音质下拉框（标准 128k MP3 / 较高 192k MP3 / 极高 320k MP3 / 无损 FLAC），选择后调用 `/car/quality?level=` 同步 PC Agent 与手机端；PC 缓存改为 `Music/NaviMusic/<quality>/歌曲名 - 作者.<mp3\|flac>`，手机本地保存同步分目录，trim 改为 `.trim/<quality>/<songId>.txt`，`higher` 回退旧根目录 MP3 与旧 trim 复用历史缓存；`/car/stream` 按扩展名返回 `audio/mpeg` 或 `audio/flac`，音频校验支持 `fLaC` 头；FLAC 由 PC Agent 纯 Python 写入 VORBIS_COMMENT（标题/艺术家/唱片集/歌词等）与 PICTURE 内嵌封面，手机端保留原始字节并用 `audio/flac` 写入 MediaStore；本地保存标记按音质区分，避免 MP3 三档同名误判已保存 |
| 1.49 | 修复 1.48 后遗症：部分机型（MIUI）不向 Manifest 静态接收器投递蓝牙广播，导致蓝牙连上无法自动续播；恢复服务内动态注册监听（A2DP 连接状态、ACL 连接/断开、蓝牙开关），与静态冷启动接收器并存，并对连接/断开做幂等处理；静态接收器放宽缺少 `PROFILE` extra 时的竞态判断 |
| 1.48 | 蓝牙连接/断开控制加固：改用 Manifest 静态接收器监听 A2DP 连接状态、ACL 连接/断开与蓝牙开关，进程在后台被清理后仍能收到事件；蓝牙连上且 App 处于后台时立即起播（去掉 800ms 固定延迟，通话中跳过，队列为空时恢复持久化队列与进度），App 在前台时不自动播；蓝牙断开立即暂停并保留当前进度供下次连上续播 |
| 1.47 | 播放页歌手名支持点击：点击后打开搜索浮层并自动填入当前歌手名、直接发起 `/car/search` 搜索该歌手，不弹软键盘，空歌手或「未知歌手」不触发；歌名与其他控件行为不变 |
| 1.46 | 时间行下方 1dp 横线改为双色进度条（亮琥珀色播放进度 + 蓝色手机本地保存进度 + 深色底轨）与末尾剩余时长 `-mm:ss`（超过 1 小时 `-h:mm:ss`，无时长 `--:--`）；`saveSongLocal()` 流式下载按 `Content-Length` 实时上报当前歌曲保存百分比，已完整保存则满格常亮；歌词区改为可上下滑动的全量歌词列表，播放时自动跟随居中高亮，手动划动后停手 5 秒恢复跟随，双击某行歌词直接 seek 到该行时间并在暂停时自动起播；划圈定位与蓝牙歌词同步滚动到对应行 |
| 1.45 | 修复 1.42 手动切歌复用预载播放器后的「下一曲→上一曲」偶发 `IllegalStateException`：`play()` 改用 `recreatePlayer()` 重建干净的 MediaPlayer 实例，而不再直接 `reset()` 被提升的 `nextPlayer`；`promoteNext()` 提升后清除残留的 `onPreparedListener`，保留无缝复用收益 |
| 1.44 | 无缝切歌更激进：手机端无 trim 元数据的歌曲距文件尾 2 秒即提前切下一首，不再等尾部静音播完；PC Agent trim 扫描从 8 秒放宽到 15 秒、RMS 阈值降到约 -45dBFS，并在启动后后台分批为历史缓存中缺少 trim 的 MP3 补算 |
| 1.43 | 歌单导入当前播放列表时同步带入来源歌单名称（歌单、每日推荐、心动模式、排行榜等），当前播放列表页顶部显示「当前播放列表 · 歌单名（N 首）」；歌单名称随播放队列一起持久化，重启 App 后仍保留，搜索结果等无来源名称的入口仍显示原「当前播放列表（N 首）」 |
| 1.42 | 手动切歌复用无缝预载：起播 2 秒后即提前预载下一首（距有效终点不足 6 秒则立即预载），新增 `nextPrepared` 标志确保只在下一首播放器已完成 prepare 并绑定后，手动点下一曲且目标与 `nextIndex`/`nextSong` 一致时直接 `promoteNext()` 提升播放，不再 reset 重建流产生停顿；异常标注规则维持现状 |
| 1.41 | 取消小红点入口，仅保留中心播放键长按 1000ms 激活划圈（短震动反馈、同一根手指继续划动）；划圈过程中歌词按滑动位置实时刷新，定时歌词循环在划圈期间不覆盖预览，松手才执行一次音频 seek；暂停状态下滑动结束直接开始播放 |
| 1.40 | 划圈定位新增主入口：在中心播放键长按 1000ms 激活并短震动反馈，同一根手指可直接继续顺/逆时针划圈，松手单次 seek 并自动退出，长按不触发播放/暂停；小红点保留可点作为辅助入口，热区与可见红点对齐（上移补齐顶部 7px、收窄底部避免压播放键），两种入口均复用相对角度划圈逻辑 |
| 1.39 | 修复点小红点后从红点位置起手划圈无响应：激活期间禁用小红点与中心播放键的点击/触摸拦截，使 12 点红点起手的划动直接落到环形进度条，划完一次自动退出并恢复按钮；解决 1.37 引入、1.38 放大点击区后红点压在圆环顶部吞掉 DOWN/MOVE 事件的问题 |
| 1.38 | 预加载失败处理：第二/第三首候选在预载阶段就用 HEAD 预检，确认不可播（404/422/VIP/无音源等）立即加入不可播放名单、同步 PC Agent 并在播放列表标注 `[不可播放]`，播放/切歌直接跳过；临时网络与 502 冷缓存故障沿用旧保护不永久标注；失败候选自动顺延补足两个预载位置，无缝预载播放器同样顺延；连续 5 首不同歌曲失败才弹一次 Toast 提示；小红点上移约 9px 并放宽点击区域 |
| 1.37 | 播放键 0 点方向上方新增小红点，点按激活划圈定位、划完一次自动退出；取消原来的绝对角度映射，改为以按下时歌曲进度为基准的相对角度增量，顺/逆时针连续调整、跨 12 点不跳变，拖动只更新弧线、松手单次 seek，未激活时外圈不响应避免误触；定时停止开启时首页当前时间后间隔显示「倒计时：mm:ss」（超过 1 小时显示 h:mm:ss）并每秒刷新 |
| 1.36 | 首页歌名/歌手与歌词之间独立一行显示当前时间（精确到分钟，每分钟刷新，沿用弱化文字样式）；设置页新增「显示」分组，提供「显示当前时间」开关与「24 小时制 / 12 小时制」选择；播放键周围环形进度圈支持手势划圈定位（12 点为 0%、顺时针整圈为 100%，拖动实时预览并定位，中心播放键单击播放/暂停不受影响），`PlaybackService.seekTo()` 按裁剪区间定位并重排无缝预载 |
| 1.35 | 预下载范围扩展：开始播放第一首即按「第二首 → 第三首 → 上一首」顺序，让 PC 端 `/car/prefetch` 与手机端本地保存同步预下载 MP3/ID3 标签/歌词/封面/trim；乱序模式沿用固定洗牌表确定第二、第三首与上一首，`prev()` 同步改为按洗牌表回退；预下载仍在独立线程，不阻塞当前播放 |
| 1.34 | 手机端与 PC 端同步预下载第二首：播放第一首即由独立预下载线程把下一首 MP3/ID3 标签/歌词/封面保存到手机，并同步 PC 端 trim，不阻塞当前歌曲起播；音频焦点丢失时暂停，仅因焦点丢失暂停的才在其他声音停止、焦点归还后从静音用 1.2 秒渐进恢复（可 DUCK 场景降音量后渐增），用户主动暂停不自动恢复；新增蓝牙 A2DP 连接自动播放、断开暂停（Android 12+ 运行时申请 `BLUETOOTH_CONNECT`，通话中不自动播放） |
| 1.33 | 无缝播放链路重构：trim 元数据改由 PC Agent 用 ffmpeg 扫描缓存 MP3 头尾静音并保存到 `Music/NaviMusic/.trim/<songId>.txt`，手机端只读取本地缓存或请求 `/car/trim`（没有就 pass，PC 端后台补算后下次命中），不再本地解码；播放当前歌曲时即通知 PC `/car/prefetch` 提前下载下一首 MP3 并计算 trim；乱序模式改为进入时先生成固定洗牌播放列表，`next()` 与预载共用同一首；删除手机端 `TrimScanner.java` |
| 1.32 | 加固乱序模式下的无缝预载：切换播放模式时立即作废旧预载并按新模式重排；预载选歌改为逐个 HEAD 预检并跳过 VIP/无完整音源歌曲（真 422 加入不可播放名单），网络/冷缓存故障则停止预载并回退常规切歌 |
| 1.31 | 重做 EQ 预设曲线：按常见 Android/高通 offload 5 段均衡器实际中心频率（约 75/290/1120/2850/10000 Hz）用对数频率插值，并把各预设增益从 ±1~3 dB 提升到 ±2~8 dB，切换可听；新增 `EqPresets` 应用日志便于核对实际频带与增益，`applyEq` 增加音频会话有效性判断 |
| 1.30 | 歌单页与歌曲列表页标题右侧新增「刷新」按钮：绕过 PC Agent 缓存（我的歌单 10 分钟、歌单歌曲/每日推荐/心动模式 30 分钟、点播榜 1 小时）重新拉取网易云最新数据；Agent 各 `/car/*` 接口支持 `force=1` 跳过并覆盖缓存 |
| 1.29 | 歌单页顶部新增并置顶「每日推荐」「心动模式」两个入口：每日推荐来自网易云 `/recommend/songs` 的 `dailySongs`，心动模式来自 `/playmode/intelligence/list`（以我喜欢歌单与首曲为种子），PC Agent 新增 `/car/daily_recommend`、`/car/intelligence_songs` 并缓存 30 分钟，点击可播放全部或单曲 |
| 1.28 | 修复播放队列持久化上限：`Prefs.savePlayback()` 由只保存前 100 首提升为最多 2000 首，「我的喜欢」等 700+ 首歌单重启后不再被截断 |
| 1.27 | 车机蓝牙歌词：按 AVRCP TITLE 复用方案，把当前歌词行实时写入 `MediaMetadataCompat.METADATA_KEY_TITLE`（歌名写入专辑栏），设置页提供开关；MediaPlayer 加固：释放预载播放器前先解绑 `setNextMediaPlayer(null)`，建立数据源失败时重建 MediaPlayer 并记录异常类型，连续 3 次失败熔断暂停，避免坏实例无限跳曲 |
| 1.26 | PC Agent 服务端兜底：忽略「无法连接音频源/播放异常」类原因的 `mark_bad`，旧版手机 App 未升级前也不会再批量误拉黑歌曲 |
| 1.25 | 修复 1.22 引入的后遗症：流媒体建立失败（`MediaPlayer.setDataSource` / `prepareAsync` 异常）不再被判为「歌曲不可播放」永久拉黑，改为按连接异常处理并跳曲重试；同时清理历史「无法连接音频源」误标记录 |
| 1.24 | PC Agent 每日流量改为「云端流量」与「PC 缓存流量」分开统计与显示：云端记录 MP3/封面下载与云端 API 的真实上下行，缓存记录 PC 本地缓存文件回传手机的字节；图表按日并列双柱，每日明细拆分为云端下行/上行/合计与 PC 缓存列，旧库自动迁移 |
| 1.23 | 设置页新增「版本信息」分组，自动读取 APK 的 `versionName` 与 `versionCode` 显示当前版本 |
| 1.22 | 修复频繁误报「服务器连接失败」：PC Agent 响应统一 `Connection: close` 并忽略客户端切歌断连异常，消除 keep-alive 陈旧连接被复用的问题；App 增加播放代际校验避免切歌残留回调串扰，仅 IO/超时类 MediaPlayer 错误归为连接失败，并对错误提示做 4 秒节流；修复 1.21 清空缓存后的后遗症——冷缓存重建遇网络波动时 HTTP 502 被误判为「服务器连接失败」且把歌曲永久拉黑，现改为跳过该曲不拉黑，并清理历史「缓存失败」误标记录 |
| 1.21 | 下载 MP3 命名统一改为「歌曲名 - 作者.mp3」（PC 端与手机端一致），清空历史旧命名 MP3；PC 端用纯标准库 ID3v2.3 写入补全标签（标题、艺术家、专辑、专辑艺术家、曲目号、年份、流派、版权、USLT 歌词、APIC 封面），手机端保存时用 `Mp3Tagger` 写入标题/艺术家/唱片集/歌词/封面，并在 `/car/stream` 增加 `X-NaviMusic-Album` 响应头传递唱片集信息 |
| 1.20 | 修复本地优先播放时喜欢按钮失效（`checkLiked`/`toggleLike` 改用数字 ID 反查，不再被 `localUri` 标记拦截）；服务器连接失败时立即降级播放队列中已下载本地歌曲，避免逐首扫描至队列长度才提示「无法连接服务器，已暂停」，仅在无本地歌曲时暂停；设置页 EQ 状态文案统一为「设置已自动保存」 |
| 1.19 | 歌词区铺满顶栏与底部控件之间的可用高度：按权重等分 7 行、当前行居中高亮，竖屏 7 行 / 横屏与窄屏 5 行 / 30% 分屏仅当前行，动态预留底部控件安全区避免重叠；加深封面遮罩中段并加歌词文字阴影提升可读性，未新增整页半透明框 |
| 1.18 | 新增「无缝播放」设置开关：扫描并缓存本地 MP3 头尾静音/淡出位置（`files/trim`），播放时跳过空白段，距曲尾 6 秒用第二个 MediaPlayer 预载下一首并共享 AudioSession / `setNextMediaPlayer()`，到达有效终点平滑切换；设置页按「服务器连接 / 歌单 / 播放与音效 / 本地保存 / 定时停止」分组加框并加小标题；歌单页「我收藏的」改为「我收藏的歌单」 |
| 1.17 | 改进「[本地]」歌曲数字 ID 反查：歌名/歌手归一化（忽略大小写、结尾句点、空格）比对，并增加「歌手 + 歌名」兜底搜索，修复 `C.H.A.Y` 与 `C.H.A.Y.` 等差异导致歌词封面无法保存 |
| 1.16 | 修复「[本地]」穿插歌曲无歌词/封面：纯本地歌曲按歌名与歌手经 `/car/search` 反查网易云数字 ID 并缓存映射，联网时自动补存歌词与封面到本地；离线仍直接读本地缓存 |
| 1.15 | 保存 MP3 时同步把歌词与封面落盘到手机（`files/lyrics`、`files/covers`），并为已有 MP3 自动补齐缺失的歌词/封面；后台播放也能完成保存 |
| 1.14 | 播放改为本地优先：按「歌手-歌曲.mp3」命中已下载音频直接播放，歌词与封面先读应用内缓存（`files/lyrics`、`files/covers`），未命中才请求 PC Agent 并回写缓存；本地音频损坏时自动回退服务器 |
| 1.13 | 修复本地穿插播放失败：新增 `READ_MEDIA_AUDIO`（API 33+）/ `READ_EXTERNAL_STORAGE`（API 29–32）运行时申请，本地音频改用 `setDataSource(Context, Uri)` 打开 MediaStore 内容，并补充本地播放诊断日志 |
| 1.12 | 服务器连续连接失败超过 3 次后，自动穿插播放手机已下载音乐：1 首本地 + 3 首服务器循环；网络故障不再误记入 PC Agent 不可播放名单，服务器连续恢复 6 首后自动切回纯服务器播放；PC 端缓存目录统一迁回本目录 `Music/NaviMusic/` |
| 1.11 | `/car/cover` 增加专辑封面回退：优先读 MP3 内嵌 ID3 APIC，无内嵌则取上游 `al.picUrl` 由 Agent 代抓并缓存到 `Music/NaviMusic/.covers`，两者都没有才由 APK 显示渐变红黑 |
| 1.10 | 横屏时进入沉浸式全屏，隐藏顶部系统状态栏与导航栏；竖屏保持系统栏可见 |
| 1.09 | 播放页背景优先显示 MP3 内嵌 ID3 封面（`/car/cover` 从缓存音频解析 APIC/PIC），无内嵌封面时使用渐变红黑背景 |
| 1.08 | 底部播放模式切换与播放列表选曲不再弹出 Toast 提示，仅通过图标状态和实际播放反馈 |
| 1.07 | 歌单页移除「我的收藏」置顶入口，保留「我的喜欢」「我收藏的」「我创建的歌单」 |
| 1.06 | 歌单页顶部置顶「我的收藏」「我的喜欢」「我收藏的」「我创建的歌单」四个入口，数据来自网易云账号「我的」歌单（`/car/my_playlists`） |
| 1.05 | 底部「当前播放列表」与「播放模式」按钮分别锚定到屏幕左右边缘，中间三键保持居中 |
| 1.04 | 首页顶部新增漂浮搜索浮层（`/car/search`，搜出歌曲点击即播、顶部「播放全部」）；上一曲左侧新增当前播放列表入口，下一曲右侧为顺序/单曲/乱序模式图标；修复通知栏点击打开 App |
| 1.03 | 移除公开仓库中的真实域名与 Token，改为占位符；Release 发布安装包 |
| 1.02 | 设置页新增「定时停止播放」，开关 + 1–180 分钟滑动条，到时自动暂停并即时保存 |
| 1.01 | 启动图标字母由 N 改为 M（保持 NaviHa 绿色圆角底 + 橙色圆点风格） |
| 1.0 | NaviMusic 正式命名与 `com.navimusic` 包名、NaviHa 风格图标、歌单点播前 100、播放全部、顺序/单曲/乱序、EQ、环形进度、启动恢复、5 秒超时与黑名单重检、设置自动保存 |

## 安全说明

公开仓库和 Release 安装包均不包含真实域名、Token 或 Cookie：`Prefs.DEFAULT_URL` 使用 `example.com` 占位，`network_security_config.xml` 通用放行明文 HTTP（不包含任何域名），首次安装后请在设置页填写自己的 API 地址与 Token；本机 `NaviMusic_config.json`、`NaviMusic_cache.json`、`NaviMusic_traffic.db`、`NaviMusic_unplayable.json`、`Music/` 含登录态与缓存，已加入 `.gitignore`，请勿提交或分享。

`X-Player-Token` 在 PC Agent 首次启动时由 `secrets.token_hex(12)` 生成（12 字节加密安全随机数，24 位小写十六进制字符，96 bit 熵），写入本机 `NaviMusic_config.json` 的 `token` 字段后长期复用，没有有效期和自动过期机制；Agent 用 `hmac.compare_digest` 做恒定时间比对，接受 `X-Player-Token` 请求头或 URL 中的 `token=` 参数（供 Android `MediaPlayer` 与网页版客户端带鉴权播放）。因此 Token 一旦泄露长期有效，需要手动修改 `NaviMusic_config.json` 的 `token`、重启 Agent，并同步更新 APK 与网页版设置页里的 Token；同时建议更换公网入口或限制来源 IP。

网页版客户端同样只需填写 Agent URL 与 `X-Player-Token`（保存在当前浏览器 localStorage，不写入代码或仓库），不要填写网易云 Cookie / `MUSIC_U`，也不要把真实域名或 Token 写进 `web/` 下的静态文件。

## 目录结构

| 文件 | 作用 |
|---|---|
| `NaviMusic-1.58.apk` | 手机端安装包（版本 1.58，亦发布在 GitHub Releases） |
| `app/` | Android 工程源码（Java、布局、矢量图标、Manifest） |
| `web/` | 网页版客户端静态文件（`index.html`、`app.js`、`style.css`），浏览器直连 PC Agent `/car/*` |
| `NaviMusic_agent.py` | PC 端常驻 Agent，监听 `*:30488`，提供 `/car/*`、30 天流量 GUI、不可播放列表与重检 |
| `NaviMusic_config.json` | Agent 本地配置（Token、Cookie、上游端口、音质、缓存目录；含登录态，已加入 `.gitignore`） |
| `NaviMusic_traffic.db` | SQLite 近 30 天每日流量统计 |
| `NaviMusic_cache.json` | 歌单/歌曲元数据与 MP3 缓存索引 |
| `NaviMusic_unplayable.json` | 不可播放歌曲黑名单（原因、时间、失败次数） |
| `Music/NaviMusic/` | 缓存的 `歌曲名 - 作者.mp3` 文件（含完整 ID3 标签、歌词与封面） |
| `README.md` | 本部署与维护文档 |
| `apk_mockup.svg` / `apk_mockup.png` | 界面示意图 |
| `architecture_flow.svg` / `architecture_flow.png` | 部署结构流程图 |
| `NaviMusic_research_plan.md` / `NaviMusic_research_report.md` | 可行性与落地实现研究报告 |
| `NaviMusic_bluetooth_plan.md` / `NaviMusic_bluetooth_report.md` | 蓝牙推送歌名/歌词到丰田 Linux 车机的研究报告 |

## 部署步骤（可以直接让 AI 按本节执行）

已在 Android 7.0 及以上真机完成端到端验证。不同品牌手机的 USB 安装授权、分屏手势、后台保活、通知权限、蓝牙 AVRCP 版本均有差异，因此部署时请告知 AI 你的手机型号、Android 版本、是否使用域名以及电脑局域网 IP，由 AI 按下列步骤逐项检查和执行。

### 1. 电脑端准备

需要 Node.js 18+（本机已验证 Node 22）与 Python 3.10+；不需要安装或登录 AlgerMusicPlayer。首次部署在项目根目录执行 `npm install --prefix upstream --registry=https://registry.npmmirror.com`（或在 `upstream/` 执行 `npm install`），安装本地网易云 API 依赖（Node 模块位于 `upstream/node_modules/`，已加入 `.gitignore`，不会提交）。确认电脑与手机在同一局域网，并记录电脑局域网 IP（下文用 `<电脑局域网IP>` 代替）。

### 2. 启动 NaviMusic Agent

在电脑上运行：

```bash
pythonw NaviMusic_agent.py
```

默认不弹出命令行窗口，只显示「NaviMusic PC Agent · 监听 *:30488」GUI；如需查看实时请求日志，改用 `python NaviMusic_agent.py --console`。Agent 启动会自动拉起 `upstream/node_modules/NeteaseCloudMusicApi/app.js`（默认 `127.0.0.1:30500`，旧配置 `30489` 自动迁移），并由看护线程在意外退出时重启；登录只保存在本机 `NaviMusic_config.json`，首次使用或登录过期时在 GUI 点「二维码登录」，「检查登录态」可校验当前 Cookie 有效性。Token 位于 `NaviMusic_config.json` 的 `token` 字段，只填到 APK，不要把 Cookie 填进 APK，也不要把真实 Token 写进公开文档或提交到仓库。

GUI 包含近 30 天每日流量图（云端流量与 PC 缓存流量并列双柱）、每日明细分列显示云端下行/上行/合计与 PC 缓存以及标准/较高/极高/无损四档音频请求次数、近 30 天云端与缓存分别合计、云端上行累计、上游端口与中文音质下拉设置（标准/较高/极高/无损，与 APK 设置页通过 `/car/quality` 双向同步），以及「不可播放列表」Treeview、重检不可播放列表、清空列表按钮。点击「重检不可播放列表」会逐首重新探测并缓存，恢复后自动从黑名单移出。点击「打开缓存目录」会进入当前音质对应的子目录。

### 3. 网络与端口转发

在路由器把外网 `30488` 转发到电脑局域网 IP 的 `30488`，域名示例 `你的域名:30488`。APK 的 `network_security_config.xml` 通用放行明文 HTTP，设置页填好自己的域名（含 `http://` 与端口）即可，无需改代码重打包。若路由器端口转发不生效，检查运营商是否封锁入站端口或存在 CGNAT，可改用内网穿透/反向代理把域名 30488 指到电脑 `0.0.0.0:30488`。

### 4. 手机安装与设置

从 GitHub Releases 下载 `NaviMusic-1.58.apk`（或使用本仓库同名文件）安装，包名 `com.navimusic`。首次安装若提示 `INSTALL_FAILED_USER_RESTRICTED`，在小米手机「设置 → 开发者选项 → USB 安装（通过 USB 安装应用）」开启并在弹窗点允许；其他品牌需允许「安装未知应用」。

打开 NaviMusic → 右上角齿轮进入设置：

- 远端 API 地址：`http://你的域名:30488/`（局域网调试可用 `http://<电脑IP>:30488/`）
- 访问密钥 X-Player-Token：`<你的 X-Player-Token>`（与 `NaviMusic_config.json` 一致）
- 点「测试连接」，显示「已连通 · 上游端口 30500 · 音质 higher · 已登录」即为成功
- 音质：标准 128k MP3 / 较高 192k MP3（默认）/ 极高 320k MP3 / 无损 FLAC，切换后同步 PC Agent 与手机端；两端按 `<quality>` 分目录缓存，无损单曲约 30–95MB，切换后对新播放歌曲生效，正在播放的歌曲不中断
- EQ：9 组预设（默认「手机外放 · 清晰（推荐）」，另有车载路噪补偿、人声清晰、流行、摇滚、电子、柔和夜间、关闭），按设备实际 Equalizer 频段自动映射
- 「定时停止播放」：开关 + 1–180 分钟滑动条，开启后按绝对时间倒计时，到时自动暂停并提示「定时停止：已暂停播放」；重启 App 后定时仍有效
- 「无缝播放 / 头尾处理」：三档可选「关闭」（不裁剪、整首播完，仍提前预载下一首）、「跳过空白」（按 PC/手机两端头尾静音 trim 裁剪，缓存于 `files/trim`，无 trim 提前 2 秒切）、「跳过前奏 尾奏」（按首行歌词前 2 秒、末行歌词后 3 秒裁剪，无歌词自动回退跳过空白）；三档均提前预载下一首，切换后立即对当前曲目生效
- 「头尾淡出淡进（交叉淡化）」：当前歌曲尾部淡出与下一首开头淡进分别 0–10 秒可调（默认 3 秒 / 3 秒），对三档无缝模式均生效；两端均大于 0 时重叠交叉播放并在切歌点同时完成淡出与淡进，任一端为 0 秒则改为顺序淡出或淡入
- 「播放后保存到本地」「仅 Wi-Fi 下载」等修改后即自动保存，无需再点保存按钮

要让 AI 协助部署时，可直接说：「按仓库 README 帮我部署 NaviMusic，我手机是 <型号/Android 版本>，电脑 IP 是 <IP>，域名是 <域名>，帮我检查 Agent、端口转发、APK 设置与连接测试。」

### 5. 网页版客户端部署与设置

`web/` 是纯静态网页播放器，无需构建或后端，与 APK 共用同一个 PC Agent。可以直接在浏览器打开 `web/index.html`，或在仓库根目录执行 `cd web && python -m http.server 8080` 后访问 `http://localhost:8080/`；也可把 `web/` 放到同一域名的静态站点/反向代理下（公网建议走 HTTPS，避免 HTTPS 页面加载 HTTP 音频被浏览器拦截）。

首次打开会提示设置，点「立即设置」或右上角设置图标填写两项：

- Agent URL：`http://你的域名:30488/`（局域网调试可用 `http://<电脑IP>:30488/`，需含 `http://` 与端口）
- X-Player-Token：本机 `NaviMusic_config.json` 中的 `token` 字段，与 APK 设置页一致

点「测试连接」显示连通后保存；URL 与 Token 仅保存在当前浏览器的 localStorage，不写入代码或仓库。网页版只填写 Token，不填写网易云 Cookie / `MUSIC_U`，详见「安全说明」。

网页版顶栏设置图标下显示音质下拉，可直接点击切换四档音质；设置弹窗内同样提供音质下拉并双向同步（通过 `/car/quality?level=` 同步 PC Agent 与 APK），切歌时歌曲列表与播放队列的「正在播放」标注同步更新。

## 功能说明

主页面为四行结构：第一行歌名与右上角模式/喜欢/设置图标，第二三行歌词，第四行上一曲、播放/暂停、下一曲半透明大按钮与环形播放进度条。与地图分屏时按窗口高度动态切换紧凑/标准布局（高度低于 320dp 隐藏前后歌词行并缩放按钮）；`android:resizeableActivity="true"` 支持 Android 7 原生分屏。设备横屏时自动进入沉浸式全屏，隐藏顶部状态栏与导航栏，播放界面占满屏幕；竖屏时恢复系统栏。

播放模式图标点击依次切换顺序播放、单曲循环、乱序播放，模式即时保存并在 `PlaybackService.next()` / `onCompletionListener` 生效。设置 →「歌单（点播率前 100）」顶部置顶「每日推荐」（网易云每日推荐歌曲）与「心动模式」（网易云心动模式推荐），下方是「我的歌单（置顶）」的我的喜欢/我收藏的歌单/我创建的歌单，再往下按 `playCount` 顺序列出前 100 个歌单（每页 20 条）；点任一歌曲列表显示全部歌曲与顶部「播放全部（N 首）」按钮。歌单页与歌曲列表页右上角「刷新」按钮可绕过 PC Agent 缓存（我的歌单 10 分钟、歌单歌曲/推荐 30 分钟、点播榜 1 小时）立即重新拉取网易云最新数据。

播放页背景按「MP3 内嵌 ID3v2 APIC/PIC 封面 → 上游歌曲详情 `al.picUrl` 由 PC Agent 代抓并缓存 → 渐变红黑」的顺序选择，图片叠加暗色遮罩保证文字可读。

播放时按歌词时间轴显示 LRC/YRC 逐行歌词，歌词区铺满顶栏与底部控件之间的可用高度并随窗口自适应行数（竖屏 7 行、横屏/窄屏 5 行、30% 分屏仅当前行，当前行居中高亮），配合封面渐变遮罩与文字阴影保证可读性；点击心形图标通过 `/car/like` 标记或取消喜欢；`car/isliked` 从 `/likelist` 精确判断喜欢状态。播放队列、曲目索引与进度持久化到 SharedPreferences，打开 App 自动恢复上次播放状态。

本地优先播放：切歌时先按 `歌曲名 - 作者.mp3` 在手机 `Music/NaviMusic/` 查找已下载音频，命中即直接播放；歌词先读 `files/lyrics/<id>.lrc`、封面先读 `files/covers/<id>.jpg`，未命中才请求 PC Agent 并写入本地缓存。保存 MP3 时一并写入 ID3 标签（标题、艺术家、唱片集、USLT 歌词、APIC 封面）并保存歌词与封面到应用缓存（已有 MP3 缺哪项补哪项），后台播放同样生效；PC 端缓存 MP3 也用 mutagen 写入完整标签与内嵌歌词/封面；连续连接失败超过 3 次后仍按「1 首本地 + 3 首服务器」穿插播放。

无缝播放（设置中可开关，默认开启）：trim 元数据由 PC Agent 用 ffmpeg 解码缓存 MP3 头尾各最多 8 秒的 PCM，以 20ms 窗口 RMS 找出静音/淡出边界并保存到 `Music/NaviMusic/.trim/<songId>.txt`（`startMs,endMs,mtime`）；手机端先读本地缓存 `files/trim/<key>.txt`，未命中则请求 `/car/trim` 获取，PC 端尚未算好时本次先 pass（不裁剪），下次播放或预载时再取。播放当前歌曲时即调用 `/car/prefetch` 让 PC 端把下一首 MP3 提前下载好并后台计算 trim；播放时 `seekTo(startMs)` 跳过头部空白，UI 进度与歌词时间轴按有效区间计算。距有效终点 6 秒时第二个 MediaPlayer 预载已确定的下一首（乱序模式进入时先生成固定洗牌播放列表），与当前播放器共享 AudioSession 并调用 `setNextMediaPlayer()`，到达 `endMs - 80ms` 平滑切换；单曲循环不预载，预载失败自动回退常规切歌。

播放容错：每首歌 HEAD 预检（检查 `Content-Type` 含 audio），检测到 422 无完整 MP3/VIP/试听或 502 缓存失败时自动记入 PC Agent 不可播放列表并提示「该曲异常，即将播放下一曲」；网络不可达、超时或 5xx 视为「服务器连接失败」，不写入不可播放名单，命中本地已下载音频时立即改播本地歌曲，连续失败超过 3 次后自动读取手机 `Music/NaviMusic/` 下已下载的音乐穿插播放（1 首本地 + 3 首服务器循环，本地歌曲在播放列表中标注 `[本地]`），仅在本地无已下载音乐且连续失败时才暂停，服务器连续 6 首成功播放后自动恢复正常纯服务器播放；每首歌启动 5 秒 watchdog（本地歌 10 秒），超时同样提示并自动下一曲；忽略切歌产生的 `-38 MEDIA_ERR_ABORTED` 良性中断；启动与切歌时按黑名单直接跳过不可播放歌曲。成功播放后按「歌曲名 - 作者.mp3」保存到本地（API 29+ 用 MediaStore + RELATIVE_PATH，API 24–28 用公共目录 + MediaScannerConnection），仅 `type=mp3` 且无 `freeTrialInfo` 才保存。

## 不同手机与车机的注意事项

- Android 7–8：无 `FOREGROUND_SERVICE_MEDIA_PLAYBACK` 常量，服务使用普通 `startForeground`；本地保存走 `WRITE_EXTERNAL_STORAGE` 公共目录。
- Android 9–12：前台服务需 `FOREGROUND_SERVICE`；MIUI/HyperOS 需把 NaviMusic 加入后台电池优化白名单与自启动允许，避免锁屏后播放被杀。
- Android 13+：需动态申请 `POST_NOTIFICATIONS`（通知栏控制）与 `READ_MEDIA_AUDIO`（读取手机已下载音乐用于断连交替播放）；Android 10–12 需 `READ_EXTERNAL_STORAGE`。
- 蓝牙车机：标准 AVRCP 1.3–1.6 只传歌名、歌手、专辑、曲目号、流派、时长、进度（1.6 加封面），没有歌词字段；NaviMusic 已把歌名与歌手写入 `MediaSessionCompat`，具体显示取决于车机 AVRCP 版本。逐行歌词建议留在手机分屏或车舱副屏，详见 `NaviMusic_bluetooth_report.md`。
- 分屏比例：上 30% / 下 70% 时播放器进入紧凑布局；不同手机分屏最小高度不同，拖动分屏边界会实时重算布局。

## 常见问题

| 现象 | 原因与处理 |
|---|---|
| `{"code": 401, "msg": "需要有效的 X-Player-Token"}` | 设置页 Token 与 `NaviMusic_config.json` 不一致；Token 也用于音频 URL 的 `&token=` 兜底（MediaPlayer 不能带自定义 Header） |
| 播放失败或 422 无完整 MP3 | 歌曲为 VIP/试听/非 MP3；已自动写入 Agent 黑名单并切下一曲，可在 PC Agent GUI 点「重检不可播放列表」恢复 |
| 打开软件立刻报错 | 上次播放歌曲不可播；启动时按黑名单与 HEAD 预检自动跳过，如仍失败检查 Agent 是否运行与桌面端登录态 |
| 正常切歌误报「请检查网络」 | 已忽略 `-38 MEDIA_ERR_ABORTED` 并用 `ready` 标志避免未就绪调用 `getDuration` |
| `INSTALL_FAILED_USER_RESTRICTED` | 手机 USB 安装权限未允许，见「手机安装与设置」 |
| 看不到 PC Agent 日志窗口 | 默认隐藏控制台；用 `python NaviMusic_agent.py --console` 启动可显示 |

## 开发提交规范

每次修改执行：更新 `app/build.gradle` 的 `versionName`（+0.01）与 `versionCode`（+1）、重新生成 `NaviMusic-<版本>.apk`、更新本 README 版本表、在 GitHub 提交并推送。仓库地址：https://github.com/qicoka/NaviMusic 。

## 免责声明

本项目依赖 AlgerMusicPlayer 及其非官方网易云 API 封装，无 SLA，上游风控与绑定策略可能变化；仅适合个人自用与研究评估，请勿用于商业用途或分发受版权保护的音频内容。`NaviMusic_config.json`、`NaviMusic_cache.json`、`NaviMusic_traffic.db`、`Music/` 含登录态与个人数据，已加入 `.gitignore`，不会提交到仓库。

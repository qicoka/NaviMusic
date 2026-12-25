# NaviMusic 经蓝牙向丰田 Linux 车机推送歌名与歌词的可行性研究

## Executive Summary

歌名、歌手、专辑、时长和播放进度可以通过标准蓝牙 AVRCP 1.3+ 推送到丰田车机，NaviMusic 现有的 `MediaSessionCompat` 已经让歌名与歌手具备上屏条件，补上专辑与时长元数据即可达到丰田官方手册承诺的显示上限。逐行歌词则不存在于任何蓝牙标准中，AVRCP 1.3 至 1.6.3 的曲目属性只有 8 项，LE Audio 的 MCP/MCS 也没有歌词特征，Android 更没有 `METADATA_KEY_LYRICS`。国内音乐 App 的「车载蓝牙歌词」是把当前一句歌词复用写进 AVRCP 的 TITLE 字段，属于需要车机固件配合的私有约定，只能显示单行且会覆盖歌名；丰田部分 2013–2019 年车型实测可用，但原厂手册从未承诺，2019 年后的 Linux 车机缺少可信实测。对当前架构而言，零成本试一次 TITLE 复用、并把歌词显示留在手机分屏或车舱副屏，是唯一稳妥的组合。

## Background / Context

用户已在 Android 7+ 自研车载播放器 NaviMusic（原生 MediaPlayer + MediaSessionCompat + 前台服务）上完成歌名、歌词、环形进度条、EQ、播放状态恢复、5 秒容错与 PC Agent 黑名单，日常以「上 30% 播放器 + 下 70% 地图」分屏使用，手机经蓝牙连接丰田 Linux 车机。本次要确认歌名与歌词能否改由蓝牙推送到车机屏幕，以减少低头看手机的频率。

## 一、标准蓝牙能传什么：AVRCP 属性清单与 Android 映射

蓝牙音频场景中手机是 AVRCP Target（TG），车机是 Controller（CT）。AVRCP 1.3（2007 年 4 月采纳）首次引入元数据传送，定义 `GetElementAttributes (PDU 0x20)` 的 7 个标准曲目属性：0x01 Title、0x02 Artist、0x03 Album、0x04 Track Number、0x05 Number of Tracks、0x06 Genre、0x07 Playing Time（时长，毫秒文本）。播放位置不在曲目属性中，而由 `GetPlayStatus (0x30)` 的 SongPosition 与 `RegisterNotification (0x31)` 的 `EVENT_PLAYBACK_POS_CHANGED (0x05)` 传送。AVRCP 1.4（2008）增加浏览、搜索与绝对音量；1.6（2014）到 1.6.3（2024-10-01）只增加 Number of Items 与 0x08 Default Cover Art（经 OBEX/BIP 取图）。

Android 侧链路在 7–8 为 `Avrcp.java` 中的 `MediaAttributes`，9 以后为 `AvrcpTargetService` + `audio_util/MediaPlayerWrapper`，但两端硬编码提取的字段始终只有同一组：`METADATA_KEY_TITLE`、`ARTIST`、`ALBUM`、`TRACK_NUMBER`、`NUM_TRACKS`、`GENRE`、`DURATION`，进度来自 `PlaybackState.getPosition()`。`android.media.MediaMetadata` 与 `MediaMetadataCompat` 的键白名单中没有 `METADATA_KEY_LYRICS`，`BluetoothAvrcp` 公共 API 也没有歌词接口；往 MediaMetadata 里塞自定义键或 Bundle extra 不会被蓝牙栈下发。LE Audio 的 Media Control Service（MCS v1.0.1）只暴露 Track Title、Track Changed、Position 等特征，同样没有歌词或字幕。

因此结论明确：歌名/歌手/专辑/时长/进度有标准通道且 Android 7 起行为一致；逐行歌词、LRC 时间戳、卡拉 OK 字幕在标准蓝牙协议中完全不存在。

| 数据项 | 标准 AVRCP 支持 | Android 侧来源 | NaviMusic 现状 |
|---|---|---|---|
| 歌名 | 是，0x01（1.3+） | `METADATA_KEY_TITLE` | 已设置 |
| 歌手 | 是，0x02（1.3+） | `METADATA_KEY_ARTIST` | 已设置 |
| 专辑 | 是，0x03（1.3+） | `METADATA_KEY_ALBUM` | 未设置，可补 |
| 时长 | 是，0x07（1.3+） | `METADATA_KEY_DURATION` | 未设置，可补 |
| 播放进度 | 是，GetPlayStatus（1.3+） | `PlaybackState.position` | 已定时更新 |
| 封面 | 仅 1.6+ 且需 BIP/OBEX | 蓝牙栈处理 | 无 |
| 逐行歌词 / LRC | 否，全版本无此属性 | 无 API | 仅在手机界面显示 |

## 二、「车载蓝牙歌词」的真实机制与实测证据

QQ 音乐、网易云音乐、酷狗等 App 的「车载蓝牙歌词」并不是新协议。网易技术文章与相关专利 CN118708756A 均确认：开启后 App 按播放进度把当前一句歌词写入 AVRCP 的 TITLE（0x01）字段，每换一句触发 `EVENT_TRACK_CHANGED` 让车机重新 `GetElementAttributes`；车机不做歌词解码，只是把不断刷新的「歌名」显示出来。专利还明确记录了该做法的副作用：歌词模式不属于 AVRCP 协议范畴，会导致车机无法判断切歌、歌名被覆盖、UI 显示混乱。抓包示例中 `AVRC Get Element Attributes` 的 Title 值即为整句歌词文本。

丰田车主实测与这一机制吻合。汽车之家 2016 年 RAV4 帖给出具体路径：QQ 音乐左上角「QPlay 与车载音乐 → 车载蓝牙歌词 → 品牌选丰田」，2013/2014 款原装电装机头屏幕即可同步出歌词；2017 款雷凌 185T 原厂大屏、2018 款八代凯美瑞、2019 款卡罗拉 YY040 大屏也有多名车主报告用 QQ 音乐或酷狗可显示歌词，而网易云需先下载匹配歌词。失败案例通常与未开 App 开关、歌曲标签不全、手机系统升级后蓝牙协商变化有关；雷克萨斯 ES300h 与十代思域车主实测把开发者选项「蓝牙 AVRCP 版本」从 1.6 改为 1.4 后信息/歌词恢复正常。

丰田官方手册方面的证据方向一致：Toyota Display Audio 10.1 英寸手册写明蓝牙显示「Track Information：当前曲目、艺术家、专辑、设备名、曲目序号」，另有 Cover Image（如有），并声明「并非所有设备都支持显示曲目名等功能」；Display Audio PT546-00170/PT546-1C182、2017 C-HR、2014 兰德酷路泽手册 likewise 只列曲名、艺人、专辑、封面与长文本换行，零处提及歌词。新一代 Toyota Audio Multimedia 基于 Automotive Grade Linux（丰田 2025-10-13 新闻稿确认 2026 RAV4 沿用 AGL 架构），国内 TNGA 车型原厂电装天大屏也普遍被认为是闭环 Linux 系统，不能安装第三方 App。2019 年后国内主力车型（亚洲龙、RAV4 荣放、汉兰达、赛那）缺少高质量蓝牙歌词逐条实测，因此这些新机头能否兼容 TITLE 复用只能标为推测，需实车验证。

## 三、替代路径评估

若不依赖 TITLE 复用，剩余路径的可用性差异很大。Android Auto 对媒体应用只开放标题、副标题、艺人、封面与进度，UI 由 Google 与车厂渲染，没有歌词模板；社区方案 AAMediaMate、NuomiPlayer 也是把歌词塞进歌名显示，且 Android Auto 官方支持国家列表不含中国大陆，国内丰田 Linux 车机一般不提供 Android Auto，因此基本不可行。Apple CarPlay 更明确，《CarPlay App Programming Guide》直书「Never show song lyrics on the CarPlay screen」，且属 iOS 专属；国内教程里所谓 CarPlay 歌词实际仍是蓝牙 TITLE 复用。

华为 HiCar 是唯一存在官方歌词键 `hicar.media.metadata.LYRICS` 的映射，文档定义其内容是「一般为一句歌词」的实时歌词，通过 MediaSession.setMetadata 刷新；但端到端限制极严：音频元数据歌词仅在 HarmonyOS 6.0 及以上支持，且 6.0 中仅华为音乐与 QQ 音乐在白名单内，并要求车机支持 HiCar，自研播放器拿到车机渲染的机会很低。百度 CarLife+ 公开接入文档无歌词字段，实测本地音乐即便放同名 LRC 也只显示封面不显示歌词；亿连/ICCOA Carlink 走的是界面投屏而非歌词元数据 API。

USB 方面，丰田手册承诺 ID3 的专辑、曲名、艺人、注释与封面，但没有 LRC 解析器记载，U 盘同名 `.lrc` 显示歌词无丰田可信实测，且会把用户从 NaviMusic + PC Agent 的动态曲库中剥离。蓝牙 SPP/BLE 自定义通道虽在 Android 7+ 端可实现，但丰田车机的 SPP 属于固件内部配对栈，无开放 SDK 让第三方推送任意字符串并绘制窗口；原厂闭环 Linux 车机没有应用安装接口，root/刷机存在变砖、失保与影响 CAN/仪表/倒车影像的风险，不建议。

按改造成本、可靠性与驾驶安全性综合，最现实的顺序是：保留手机分屏歌词并可升级为车舱副屏（旧手机或小平板通过本地 HTTP/WebSocket 浏览器全屏显示大字单行歌词，不触碰原车）；花约 10–30 行代码做一次 AVRCP TITLE 复用开关实测；其余映射与车机破解均不推荐。Apple 明确以驾驶安全为由禁止 CarPlay 歌词，建议歌词默认限驻车或乘客模式，行车时最多单行并自动隐藏，切歌控制走方向盘按键或语音。

## Analysis / Synthesis

三个独立方向的证据彼此收敛：协议层证明歌词无标准通道，Android 栈证明自定义元数据键不会下发，丰田车机侧证明官方只承诺歌名/歌手/专辑/封面，而国内实测中唯一能出歌词的路径恰好就是协议层所述的 TITLE 复用 hack。这一交叉验证排除了「升级 AVRCP 版本即可获得歌词」这类常见误解（1.6 相对 1.5 只增加条目数与封面），也解释了为何同一首歌在不同 App、不同安卓版本、不同车型上表现不一致——它取决于 App 是否改写 TITLE、车机是否实时刷新 TITLE、以及两者协商的 AVRCP 版本是否稳定。

对 NaviMusic 而言，可直接执行的低成本动作有两项：其一，在 `app/src/main/java/com/alger/carplayer/PlaybackService.java` 的 `updateSession()` 中补齐 `METADATA_KEY_ALBUM` 与 `METADATA_KEY_DURATION`（当前只写了 TITLE 和 ARTIST），使车机稳定显示歌名、歌手、专辑、时长与进度；其二，增加一个默认关闭的「车载蓝牙歌词（实验）」开关，开启时把 `METADATA_KEY_TITLE` 临时设为 `lyrics.at(lyricLoop 当前行)` 并触发 `updateSession()`，配合手机开发者选项在 AVRCP 1.4/1.6 之间实测车机是否识别，不识别则保持关闭。前者无副作用，后者需明确提示会覆盖歌名且不保证车型兼容。

## Conclusion

歌名与歌手通过蓝牙推送到丰田 Linux 车机可行，NaviMusic 已有基础，补齐专辑和时长后即可达到丰田官方手册的显示能力。逐行歌词无法通过任何标准蓝牙方式推送：标准 AVRCP 与 Android MediaSession 均无歌词字段，所谓蓝牙歌词只是把当前一句塞进歌名 TITLE 字段的私有 hack，仅在部分丰田车型配合 QQ 音乐/酷狗等 App 时实测成功，会牺牲歌名且不稳定。建议保留手机分屏或增加车舱副屏显示歌词，并把 AVRCP TITLE 复用做成默认关闭的实验开关做实车试探。

## Limitations

本轮按规范调用 `wechat-article-search` 并带 `--days 365` 时间参数检索「丰田 车机 蓝牙 歌词」「AVRCP 蓝牙歌词 车机」，搜狗微信通道返回 0 条结果，中文公众号证据未纳入结论。2019 年后国内丰田主力 Linux 车机的蓝牙歌词实测样本不足，TITLE 复用在这些车型上的效果属推测；具体车型是否支持 CarPlay/CarLife/HiCar/ICCOA 及是否与地图分屏互斥，需按用户实际年款配置核实。Bluetooth SIG 官方 PDF 直链在环境中无法完整抽取正文，AVRCP 属性 ID 与版本号由 SIG 版本变更说明及 AOSP、BlueZ、Zephyr 多套协议栈实现交叉确认。

## References

1. [Audio/Video Remote Control Profile v1.6.3 (Bluetooth SIG)](https://files.bluetooth.com/wp-content/uploads/dlm_uploads/2024/10/AVRCP_v1.6.3.pdf)
2. [Audio/Video Remote Control Profile v1.5.1 (Bluetooth SIG)](https://files.bluetooth.com/download/avrcp_v1-5-1/)
3. [A/V Remote Control Profile 1.3 (Bluetooth SIG)](https://www.bluetooth.com/specifications/specs/a-v-remote-control-profile-1-3/)
4. [Bluetooth SIG Specifications and Documents](https://www.bluetooth.com/specifications/specs/)
5. [Media Control Service v1.0.1 (Bluetooth SIG, LE Audio)](https://files.bluetooth.com/download/mcs_v1-0-1/)
6. [AOSP Avrcp.java（旧版 AVRCP TG，MediaAttributes 映射）](https://android.git.googlesource.com/platform/packages/modules/Bluetooth/+/37e24eeb30d5f5c4bec9dee8b47833f491cc7dbc/android/app/src/com/android/bluetooth/avrcp/Avrcp.java)
7. [AOSP avrc_defs.h（AVRC_MEDIA_ATTR_ID_*）](https://android.googlesource.com/platform/system/bt/+/ba0e694/stack/include/avrc_defs.h)
8. [AOSP AvrcpTargetService.java（新版 AVRCP TG 服务）](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/80c4bfeb512959a18a96fa0cc7e80e81d030b178/android/app/src/com/android/bluetooth/avrcp/AvrcpTargetService.java)
9. [Android Developers: MediaMetadata](https://d.android.com/reference/android/media/MediaMetadata)
10. [蓝牙音乐之歌词同步（网易技术号，TITLE 字段复用抓包）](https://www.163.com/dy/article/FQGK3VV80531D155.html)
11. [CN118708756A 歌曲识别方法、装置和车辆（Google Patents）](https://patents.google.com/patent/CN118708756A/zh)
12. [Toyota Pressroom: The Latest Evolution of Toyota's Multimedia (2025-10-13)](https://pressroom.toyota.com/?generate_pdf=109970)
13. [TOYOTA DISPLAY AUDIO 10.1 英寸车主手册（Toyota Malaysia PDF）](https://www.toyota.com.my/content/dam/malaysia/servicing-support/owners-manual/yaris-cross/om-display-audio-10.1-inch.pdf)
14. [Toyota Display Audio System Owner's Manual OM2086da (PDF)](https://assets.sia.toyota.com/publications/en/omnav-s/OM2086da/pdf/OM2086da.pdf)
15. [汽车之家：偶然发现 RAV4 屏幕可以显示歌词了](https://club.m.autohome.com.cn/bbs/thread/f0ace329b6f94e6b/51010563-1.html)
16. [汽车之家：17 款雷凌 185T 多媒体怎么弄歌词能显示出来](https://club.m.autohome.com.cn/bbs/thread-c-3462-71116402-1.html)
17. [汽车之家：8 代凯美瑞蓝牙时中控大屏歌名显示问题](https://club.autohome.com.cn/bbs/thread-c-110-70994054-1.html)
18. [汽车之家：雷克萨斯 ES 蓝牙播放不显示歌曲信息（AVRCP 1.6→1.4）](https://club.autohome.com.cn/bbs/thread/af773c75ac7e2ac8/81137921-1.html)
19. [Apple CarPlay App Programming Guide](https://developer.apple.com/carplay/documentation/CarPlay-App-Programming-Guide.pdf)
20. [Android Auto 支持国家地区（Google Support）](https://support.google.com/androidauto/answer/6348019?hl=zh-Hant)
21. [华为 HiCar《更新播放曲目》— hicar.media.metadata.LYRICS](https://developer.huawei.com/consumer/cn/doc/HiCar-Guides/update-song-0000001078467008)
22. [华为 HiCar《应用元数据》— HarmonyOS 6.0 歌词限制](https://developer.huawei.com/consumer/cn/doc/hicar-guides/app-metadata-0000001375873862)
23. [百度云平台问答：CarLife 本地音乐 LRC 无法显示歌词](https://cloud.baidu.com/ask/8512)
24. [AAMediaMate（GitHub，Android Auto 标题复用歌词桥接）](https://github.com/gululu1235/AAMediaMate)
25. [一汽丰田官网：27 款全新亚洲龙配置表（CarPlay/HiCar/ICCOA Carlink）](https://www.ftms.com.cn/next/car-type/car-detail/95?spu=biz%3D0%26ci%3D3953511%26si%3De4af8ce3-db86-4a7f-96c9-73acf768eddd%26ts%3D1797874036%26zid%3D3)

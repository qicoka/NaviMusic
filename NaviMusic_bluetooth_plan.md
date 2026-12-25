# 研究计划：Android 车载播放器经蓝牙向丰田 Linux 车机推送歌名与歌词的可行性

## 1. 需求拆解
用户现有 NaviMusic（Android 7+ 原生 MediaPlayer + MediaSessionCompat + 前台服务，配合 PC Agent 提供音频与歌词）已通过蓝牙连接车载音响，希望确认能否把「歌名」和「歌词」推送到丰田 Linux 车机屏幕显示。需回答：
1. 蓝牙协议栈中哪些标准通道可传曲目元数据，Android 侧如何映射；
2. 歌词是否存在蓝牙标准通道（AVRCP 1.6 / 扩展 / LE Audio / 其他）；
3. 丰田 Linux 车机（国内常见车型/后装/原厂）实际支持到什么程度；
4. 若蓝牙不能直接传歌词，可行的替代路径与改造成本（Android Auto / CarPlay / CarLife / HiCar / USB / 车机端自定义 App / SPP）。

## 2. 查询类型判断
属于**广度优先（breadth-first）**查询：可拆为蓝牙协议与 Android 实现、丰田 Linux 车机实测能力、替代显示路径三个独立子题，适合并行委派。

## 3. 信息检索策略（必须含微信公众号检索）
- 使用 `wechat-article-search` skill（`scripts/sogou_search.py`），**务必带时间参数 `--days 365`**，关键词包括：`丰田 车机 蓝牙 歌词`、`AVRCP 歌词 车机`、`丰田 Linux 车机 蓝牙 歌名`、`Android Auto 歌词 车机`，并与 Web 检索结果交叉核验；若搜狗通道不可用则记录限制并改以 Web 一手规范为主。
- 一手来源优先级：Bluetooth SIG AVRCP 规范文档、Android 官方文档（MediaSessionCompat / MediaMetadataCompat / Bluetooth）、AOSP 蓝牙 AVRCP 实现、丰田官方车主手册/车型配置、车友实测与 XDA/Reddit 记录。低可信来源（营销软文、无依据论坛结论）仅作线索不作为结论。

## 4. 子代理分工（并行 3 个）
- A：AVRCP 协议与 Android 元数据推送机制，明确歌名/歌手/专辑/时长/进度如何到达车机，以及规范中是否存在歌词传输能力。
- B：丰田 Linux 车机（原厂/后装、国内与海外）的蓝牙 AVRCP 版本与屏幕显示能力，重点查是否显示歌名、是否显示歌词。
- C：替代路径评估（Android Auto/CarPlay/CarLife/HiCar/USB/SPP 自定义协议/车机端安装 App），给出对本项目的可行性与改造量。

## 5. 综合与产出
汇总三路结果，给出「歌名能否推送」「歌词能否推送」「推荐落地方案」三段式结论，并更新 `research_report_alger_car_player.md` 或输出专题报告，同时结合现有 APK 代码（`PlaybackService.updateSession()` 已写入 METADATA_KEY_TITLE/ARTIST）给出具体改动建议。

# 研究计划：基于 AlgerMusicPlayer API 的 Android 车载极简播放器可行性评估

## 1. 需求拆解
用户要在 Android 手机（minSdk 24 / Android 7.0）上做一个开车时使用的极简播放器：
- 主页面四行：第一行歌曲名 + 右上角设置按钮；第二三行歌词；第四行上一曲 / 播放暂停 / 下一曲。
- 设置页可配置远端 AlgerMusicPlayer API 地址、喜好、歌曲类别（如我的收藏、我的喜好等）。
- 音乐数据来自 https://github.com/algerkong/AlgerMusicPlayer，默认地址 http://127.0.0.1:30488/，后期通过域名远程访问。
- 播放后把歌曲保存到本地，命名 `歌手-歌曲.mp3`。
- 本轮交付：可行性判断 + APK 界面示意图 + 结构流程图（不写完整 App 代码）。

## 2. 查询类型判断
 breadth-first 为主（API 协议、Android 平台约束、车载 UI/架构三条独立研究流），辅以 depth-first 的综合可行性论证。适合 3 个并行子代理分工，最后综合。

## 3. 信息检索策略（必须包含微信公众号检索）
- 使用 `wechat-article-search` skill（scripts/sogou_search.py，必须带时间参数）：
  - "AlgerMusicPlayer" --days 365（部署/API/使用经验）
  - "Android 车载 音乐播放器" --days 365（交互与适配经验）
  - "Android 分区存储 MediaStore 保存音频" --days 365（本地落盘合规写法）
- 同时使用 WebSearch / WebFetch 获取 GitHub 源码、Android 官方文档（developer.android.com）、ExoPlayer/Media3 文档。
- 综合方法：以 GitHub 源码和 Android 官方文档为一手事实基准，微信公众号文章用于补充中文社区实践与踩坑经验；有冲突时以官方/源码为准。

## 4. 子代理分工
- Agent A（API 协议）：查清 AlgerMusicPlayer 30488 端口服务实现、全部相关路由与请求/响应结构（音乐列表、搜索、歌单/收藏/喜欢、歌曲播放地址、歌词、登录鉴权/CORS），并判断手机端直连的可行性；使用 wechat-article-search 补充中文资料。
- Agent B（Android 平台约束）：minSdk 24 下播放引擎、前台服务、通知栏、音频焦点、明文 HTTP/LAN/域名连通性、Android 10+ 分区存储与 `歌手-歌曲.mp3` 落盘、权限与后台限制，给出具体 API 与最低版本要求；使用 wechat-article-search 补充中文实践。
- Agent C（车载 UI 与架构）：结合开车场景给出主界面布局/字号/触控热区/高对比度方案、设置页信息架构、播放队列与缓存/收藏状态的数据流，以及结构流程图所需节点；使用 wechat-article-search 补充车载交互资料。

## 5. 交付物
- `research_report_alger_car_player.md`：可行性结论、API 事实清单、Android 约束与风险、架构与实现路线图、参考来源（Markdown 链接）。
- `apk_mockup.svg`：手机 APK 主界面与设置页示意图。
- `architecture_flow.svg`：结构流程图（API → 客户端 → 播放 → 本地落盘）。
- `preview.html`：在浏览器中合并展示示意图与流程图（可选，便于用户直接查看）。

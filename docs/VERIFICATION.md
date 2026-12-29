# TV 兼容性与实机验证

## 验证环境

| 项目 | 值 |
| --- | --- |
| 设备 | JMGO S621 投影仪，Android 13 |
| 分辨率 | 1920×1080 |
| 应用版本 | 1.1.13（versionCode 10113） |
| 应用包名 | `com.edwinpzy.hongguoduanju` |
| 连接方式 | ADB TCP `192.168.1.47:5555` |
| 输入方式 | ADB 注入 `DPAD_UP/DOWN/LEFT/RIGHT`、`DPAD_CENTER`、`MENU` 和 `BACK`；长按确认通过 `/dev/input/event9` 注入 1 秒持续按键；搜索词使用 ADB 文本注入；账号登录由手机红果 App 实际扫码确认 |

## 已验证

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 冷启动与首页 | PASS | 首页数据加载完成，初始卡片有可见焦点 |
| iOS 风格界面重设计（Debug） | PASS | 黑底蓝/粉静态光晕、浮层玻璃导航、白色焦点胶囊、紧凑标题层级和详情 Hero 均正常；账号入口仍在 |
| 紧凑内容网格（Debug） | PASS | 首页货架、短剧/漫剧/AI/榜单与搜索结果均为 7 列；卡片宽度、间距和页面边距一致 |
| 矩形海报比例（Debug） | PASS | 首页、短剧、榜单、搜索结果、详情季卡与相关剧集统一为固定 2:3 竖向矩形，不再按剩余高度压缩成近方形 |
| 首页信息精简（Debug） | PASS | 移除“发现”、副标题、焦点标题预览和操作提示；货架仅保留“接着看 / 短剧 / 漫剧 / AI剧” |
| 统一加载界面（Release 1.1.2） | PASS | 原生白色圆圈已替换为三点加载；榜单切换时先显示 7 列海报骨架与“正在同步”，焦点保持在榜单按钮；分页加载使用列表底部的同款三点提示 |
| 卡片焦点移动 | PASS | 左右移动会切换白色焦点描边与卡片标题，不再显示额外焦点标题预览 |
| 详情与播放 | PASS | OK 进入详情，再按 OK 启动 1080P 播放 |
| 播放画面（S621 Overlay 兼容） | PASS | 修复前仅声音无画面时，日志持续出现 `HWComposerMMVideo::present: hwc overlay number exceed limit`；播放器改为 `TextureView` 后，Release 包首次播放、从 `douyinTV` 切回、左右快进和下键切集均持续正常出画，日志无 Overlay 超限或播放失败 |
| 播放合成性能 | PASS | Release 包 1080P 播放 30 秒，`gfxinfo` 共 865 帧，Janky 45 帧（5.2%），90 分位 13 ms |
| 弹幕渲染优化（Release 1.1.2） | PASS | 弹幕层由全屏改为顶部 45%，刷新上限 30fps；同机 4 分钟 1080P 播放由 1.1.1 的 Janky 17.50%（中位 18ms、99 分位 42ms）降至 5.04%（8ms、23ms）；弹幕正常显示且无裁切 |
| 解码器失控清理（Release 1.1.2） | PASS | S621 重启前发现旧版播放会话遗留的 `k.tv.bm.preload` 线程连续空转约 10.5 小时、单核 80–94%，`C2BqBuffer` 峰值约 20 万行/3 秒；重启后 1.1.1 连播 12 分钟、1.1.2 连播 4 分钟均无刷屏；退出播放后 `C2BqBuffer` 0 行/3 秒、解码服务 CPU 0% |
| 播放器默认界面（Debug） | PASS | 进入播放器默认只显示视频和弹幕，不显示进度条、标题、集数或操作提示 |
| 播放器缓冲态（Release 1.1.2） | PASS | 首帧准备期间显示居中的深色胶囊 + 三点加载，不再出现系统白色圆圈；首帧就绪后自动隐藏并恢复视频 |
| 播放器菜单（1.1.2 历史） | PASS | 1.1.2 包按 `MENU` 呼出单一合并面板，包含标题、集数、进度、暂停、上一集、下一集、选集和播放设置；该布局已在本轮分支替换，新布局见下节 |
| 播放控件 | PASS | 默认界面 OK 暂停/继续；ExoPlayer 获取音频焦点，播放进度正常 |
| 预加载与上下集切换（1.1.3 Debug） | PASS | 预取窗口为后 20 集；前 3 集按缓冲 10 秒快速补齐，之后要求缓冲 25 秒并每集间隔 8 秒，缓冲时暂停 15 秒。S621 日志连续出现 `Prepared episode ... progress=1/20` 至 `20/20`，自动切集 `preloaded=true`，首帧约 0.83–1.06 秒，90 秒观察期内无丢帧或缓冲停预取日志 |
| 播放中途卡顿（1.1.3 Release） | PASS（改进） | 实测单次 768KB 网络读取常阻塞 1–1.8 秒，预取每集还会额外抢 1MB；改为播放读取 256KB 小块、预取只保留流校验与首块缓存。S621 Release 连续播放 2 分钟无慢读取告警、中途 `STATE_BUFFERING`、丢帧、音频断流或播放失败；Debug 三分钟及 120 秒录屏亦未检出异常冻结 |
| 续播过渡（1.1.3 Debug） | PASS（部分） | 入场改为先显示封面占位，首帧渲染后再淡出，避免等待播放地址时整屏纯黑；S621 冷启动续播首帧仍约 2.9–3.8 秒，黑屏已被封面覆盖，但首帧耗时未压缩，待后续优化 |
| 弹幕去重与完整拉取（1.1.3 Debug） | PASS | 按弹幕文本（忽略空白、零宽字符和大小写）在单集内去重，同时保留原有 ID 去重；移除“耗尽后循环重放旧弹幕”的补位池。S621 日志出现 `Danmaku deduplicated raw=3 unique=2`，并确认 0/30/60/90/120 秒窗口连续拉到片尾，不再只有开头一段 |
| v5 播放通道（2026-11-16） | PASS | 移植 N3urda 0.16.5 的 `POST /novel/player/multi_video_model/player/v1` gzip 签名链路；S621 上《借你一生来还》第 73–81 集真实出画，720P/1080P HEVC 均可播放；最终 Release 1.1.1 覆盖安装后再次播放第 74 集正常出画 |
| 连续播放与自动连播（2026-11-16） | PASS | 约 8 分钟内自动从第 73 集连播到第 81 集；另在 Release 包中从第 88 集连续播到第 93 集，并从《少夫人来自东北3》第 1 集自动连播到第 3 集；切集首帧约 1.1–1.9 秒，未出现 `ERROR_CODE_DECODING_FAILED`；期间使用 ADB 注入暂停、播放、快进和切集 |
| 解码失败学习（2026-11-16） | PASS | 失败记录把 `hvc1/hev1/bytevc1/hevc/h265` 归并为同一 HEVC 家族，并迁移旧 `hvc1|1920|1080` 记录；新增 JVM 单测覆盖 API 档位与 MP4 track 四字码互相命中 |
| 单档 1080P 兼容 | PASS | Debug 包注入 `hevc|1920|1080` 失败记录后，《借你一生来还》第 73 集日志确认 `forced best effort`，随后仍正常出画；全部档位被学习记录阻挡时不再直接报 `NoPlayableQualityException` |
| 双击返回彻底退出（Debug） | PASS | 首页卡片第一次返回仍停留应用，第二次返回回到投影仪桌面；`dumpsys activity activities` 无红果短剧任务记录 |
| 选集侧栏 | PASS | 最新 Debug 包从更多面板进入 iOS 玻璃侧栏，当前集自动获得焦点，集数网格、分组按钮和关闭入口均可操作 |
| 通用选择弹窗 | PASS | 最新 Debug 包中清晰度、倍速、定时和播放设置使用深色玻璃选择面板；当前值有蓝色标记与白色焦点描边 |
| 长列表与按键隔离 | PASS | “播放设置”8 个选项可向下滚动到末项；连续方向键不会穿透播放器或触发切集 |
| 返回栈 | PASS | 播放器返回详情，再返回首页 |
| 断点续播 | PASS | 返回首页后“接着看”显示第 3 集和观看进度 |
| 搜索输入（Debug） | PASS | 使用系统 `EditText` 和系统输入法，保留“搜索”按钮；移除“语音 / 手机输入 / 清空”三个按钮；系统输入法语音键由用户实测可用 |
| 搜索 | PASS | 电视端输入 `BFLC`，出现联想并返回 17 条结果 |
| 搜索结果卡片与焦点（Release 1.1.1） | PASS | 从搜索历史触发“东北阿姨成了他靠山”，返回 18 条结果；7 列卡片宽度与首页一致，焦点停在首张结果卡片，未跳回首页 |
| 榜单首次加载（Release 1.1.1） | PASS | 点击“榜单”首次进入即自动加载 AI剧榜，显示 7 列卡片与热度；加载遮罩正常移除，无“本页没有更多内容”空态 |
| 榜单滚动追加（Release 1.1.1） | PASS | 首屏 20 条后移动焦点到末行，成功追加后续页面，新增卡片继续显示排名与热度 |
| 设置与对话框 | PASS | 设置页、版本信息和 GPL 许可对话框可读，无文字截断 |
| 二维码登录入口 | PASS | 未登录时点击“红果账号”直接打开深色扫码登录弹窗，不显示手机号/验证码入口 |
| 二维码显示与可识别性 | PASS | 白色二维码框完整无裁切，“关闭”按钮初始聚焦；本地离线解码成功，目标域名为 `reading.snssdk.com`，未上传到第三方扫码服务 |
| 手机扫码登录 | PASS | 手机红果 App 扫码并确认后，TV 恢复账号昵称和登录态，设置页账号行立即更新；强制停止并覆盖安装后仍可恢复 |
| 启动自动同步 | PASS | 登录态恢复后自动同步 50 部观看记录和 5 部收藏，无需打开账号页或手动刷新 |
| 前台周期同步 | PASS | 最终 Release 包保持前台时，`17:54:10` 与 `17:55:40` 各自动同步一次，间隔约 90 秒，记录仍为 50 部观看记录、5 部收藏 |
| 账号菜单 | PASS | 只显示“云端继续观看（最近 50 部 · 自动同步）”“退出红果账号”和“同步状态”，无手动刷新入口 |
| 预约自动同步 | PASS | “我的预约”显示“自动同步手机红果 App 的预约 · 已读取 1 部预约记录”，页面无“刷新预约”按钮 |
| 桌面入口 | PASS | 启动器显示“红果短剧”、自定义图标和 `免费短剧 · Android TV` |
| Release 覆盖安装 | PASS | Release APK 已成功覆盖 debug 安装并启动 |
| 干净安装 | PASS | 卸载测试包和原 App 后安装最终 Release，冷启动和首页加载正常 |
| 旧播放接口（2026-11-16 复查） | BLOCKED | 旧 `video_tab` GET 与旧 POST 仍返回 HTTP 200 + 0 字节；已由 v5 签名通道替代，保留为次级回退 |
| 官网完整片源兜底 | PASS（有限） | `fallback-play-info` 对部分公开老剧返回完整未加密 H264 MP4（《少夫人来自东北3》第 1 集 178.966 秒 / 约 17.5 MB）；对新剧常返回 403，因此只作为有限兜底 |

构建验证：`core` 与 `app` JVM 测试共 228 项，0 失败、0 错误、9 跳过（需显式开启的联网探针）；`:app:lintVitalRelease`、`:app:assembleRelease` 和 `:app:bundleRelease` 均通过。最终 APK 版本为 `1.1.2 / 10102`，v2 签名校验通过。

## 2026-11-17 播放器与首页加载改造（代码 + 实机验证）

本轮基于 `codex/player-ui-refresh`，完成代码、JVM 测试、构建验证和 S621 Release 实机验证；设备输入均为 ADB 注入，不是物理遥控器。

本地门禁：`:app:testDebugUnitTest :core:test` 共 238 项，0 失败、0 错误、9 跳过；`:app:assembleRelease` 与 `:app:lintVitalRelease` 通过。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 1080P 设置却显示 360P | PASS（单测） | 根因是网页 360P 兜底被静态能力检查视为可用，导致单档 1080P HEVC 尚未真实尝试就被降级。现在主片源先尝试，网页兜底只在全部主档失败后启用；HUD 显示实际档位与编码尺寸，兜底时标注“网页兜底” |
| 选流回归测试 | PASS | `PlaybackSelectionTest` 覆盖 1080P HEVC 优先于 360P 兜底、已学习失败不重复强试、有可用高档不强制、仅兜底档不产生主片源尝试 |
| 播放器侧栏与设置合并 | PASS | Release 包中 `MENU` 打开右侧侧栏，选集与播放设置分页、清晰度档位、定时停止弹窗均可操作；关闭侧栏后恢复播放 |
| 首页标签静默加载 | NOT_RUN | 代码不再用全屏遮罩阻塞标签切换，分类与榜单先显示缓存/内置内容并在后台刷新；需实机确认焦点、滚动位置和请求取消行为 |
| 切集保画面与缓冲策略 | PASS | Release 包第 49→55 集自动连播和手动切集均正常出画；切集首帧约 0.3–0.6 秒；不再使用 `TextureView` |
| Range 续读与有限重试 | PASS（单测/编译） | 合法 206 分段从断点续读，5xx/408/429、超时和 EOF 有限重试，最多 16 次分段请求；实际网络抖动与长播表现未实机验证 |

## 2026-11-17 播放掉帧修复（Release 实机）

验证包为 `1.1.2 / 10102`，v2 签名通过；S621 使用 Release 覆盖安装。输入均为 ADB 注入。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 1080P HEVC 连续播放 | PASS | 《少夫人来自东北3》第 49–55 集，`1080x1920@25fps`、`c2.mtk.hevc.decoder`，自动连播加手动切集约 12 分钟；日志无 `Dropped video frames`，帧处理偏移保持正向 |
| 25fps 刷新率匹配 | PASS | 25fps 视频进入播放后活动显示模式为 50Hz；离开播放器时恢复系统默认，返回后重新匹配 50Hz |
| 渲染路径 | PASS | 播放器改为 `SurfaceView`；`dumpsys SurfaceFlinger` 中视频层为 `DEVICE`、应用 UI 层为 `CLIENT`，活动 `HWComposer Layer Count` 为 2 |
| 弹幕与 HUD | PASS | 弹幕开启并持续绘制；首帧后自动收起进度/标题 HUD，仅保留视频和弹幕；暂停时按 OK 可重新显示控制层 |
| 播放侧栏与定时弹窗 | PASS | 打开选集/播放设置侧栏及“定时停止”二级弹窗后关闭，视频恢复播放，日志无 `hwc overlay number exceed limit` |
| 应用切换 | PASS | 从 `douyinTV` 切回后重新创建播放器并出画；显示模式先恢复默认、再按 25fps 切回 50Hz，无持续掉帧 |
| 单档 1080P 兼容 | PASS | 当前集仅提供 1080P 时，即使清晰度上限设为 720P，HUD 标注“兼容资源”并实际播放 1080P；恢复 1080P 上限后正常重载 |

## 2026-11-17 加载态与播放器视觉统一（Release 实机）

验证包仍为 `1.1.2 / 10102`，使用本地 Release 签名覆盖安装；设备输入均为 ADB 注入。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 榜单加载骨架屏 | PASS | 从 AI 剧榜按方向键切到真人剧榜后，内容区立即显示 7 列海报骨架、标题占位和三点“正在同步”，无空白页或系统白色转圈；焦点保持在真人剧榜按钮 |
| 播放器缓冲态 | PASS | 从详情启动第 56 集后，黑场阶段显示居中深色胶囊内的白色三点；视频首帧到达后自动消失并正常出画 |
| 播放器侧栏视觉统一 | PASS | `MENU` 打开选集侧栏，深色面板由墨绿/金色改为石墨黑、蓝色选中和白色焦点，与首页、榜单、搜索页一致 |
| 分页加载提示 | PASS（代码共用/编译） | 无限滚动底部改为同款三点“正在加载更多”；本轮未单独触发第二页截图 |
| 首页 / 搜索 / 详情骨架屏 | PARTIAL | 三处都已接入同一骨架组件且完整门禁通过；接口响应过快，本轮仅稳定截到榜单骨架屏，未单独截到另外三处的加载瞬间 |
| 屏幕阅读器与物理遥控器 | NOT_RUN | 加载组件已标记加载语义；本轮只使用 ADB 方向键和截图，未做 TalkBack 或物理遥控器人工验证 |

构建验证：`:app:testDebugUnitTest :core:test` 共 238 项，0 失败、0 错误、9 跳过；`:app:assembleRelease`、`:app:lintVitalRelease` 通过。APK v2 签名校验通过，SHA-256 为 `2B4212B5A1C72164E92558FB4BBEB89DD98FB758A7AC9909CD72730DAA9375FD`。

## 2026-11-17 独立“推荐”标签页与页面头部精简（历史；卡片流已被 2026-11-18 推荐视频流替换）

验证包为 `1.1.2 / 10102`，使用本地 Release 签名覆盖安装；S621 输入均为 ADB 注入。

本地门禁：`:app:testDebugUnitTest :core:test` 共 241 项，0 失败、0 错误、9 跳过；`:app:assembleRelease`、`:app:lintVitalRelease` 通过。APK v2 签名校验通过，SHA-256 为 `2CE2FDD0A5B346BEE386D59300490E7303DAB04E91D96A836B67BA7D391C1000`。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 独立推荐入口 | PASS | 顶部导航新增平级“推荐”，顺序为首页、推荐、短剧、漫剧、AI剧、搜索、榜单、收藏、历史、预约、设置；11 个入口在 1920×1080 下完整显示 |
| 账号推荐首屏 | PASS | 登录账号走官方签名推荐流，首屏聚合为 14 部、两行 7 列；会员偏好说明缺失时仍能正常出图 |
| 游客推荐兜底 | PASS（JVM/接口） | 单测覆盖短剧、漫剧、AI剧三类交错混排；匿名接口探针返回 3 部可展示内容。未在已登录设备上清除账号做游客实机验证 |
| 页面头部精简 | PASS | 推荐、榜单、收藏、历史、预约页的重复大标题和说明行已移除；仅保留“换一批 / 刷新榜单 / 检查更新 / 管理收藏 / 管理记录”等功能入口 |
| 推荐直接播放 | PASS | 推荐页选中卡片按 OK 后跳过详情页直接启动第一集或续播位置；S621 输出视频画面，暂停/返回正常 |
| 换一批 | PASS | 按“换一批”后首卡内容变化，重新返回 14 部推荐且焦点落回首卡 |
| 焦点与返回链 | PASS | 推荐卡片 → “换一批” → 顶部“推荐” → 首页；榜单筛选栏与刷新按钮、收藏和历史的操作按钮焦点未被布局精简破坏 |
| 推荐续页 | PARTIAL | 本次账号推荐池在 14 部后未再返回新作品；焦点移到第二行后客户端停止追加并保持界面稳定。其他账号的更长推荐池、游客实机续页和长时间连续刷新未验证 |

## 2026-11-18 推荐视频流启动与播放器频道栏（Debug 实机）

验证包使用当前 `codex/recommend-tab` 工作区构建并覆盖安装到 S621；设备输入均为 ADB 注入。本轮重点修复推荐首屏被旧首页骨架和方向键拦截造成的“卡在推荐页”，并在播放条呼出时显示可切换频道的顶部标签栏。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 推荐首屏预热 | PASS | 启动后后台预热账号推荐首屏及首条详情；首次进入日志 `Recommendation start items=6 warmDetail=true elapsedMs=30` |
| 切换推荐不再卡旧页面 | PASS | 切到“推荐”后立即清除旧首页骨架，进入黑场视频层；180ms 截图显示顶部频道栏，约 4.8 秒后视频首帧出画 |
| 推荐重复进入 | PASS | 从短剧返回推荐日志 `Recommendation start elapsedMs=30`，约 2.7 秒后视频首帧出画，不再重复等待推荐接口聚合 |
| 推荐清晰度 | PASS | 推荐播放与预取均使用 1080P；横屏与竖屏片源日志分别确认 `1080P/bytevc1/1920x1080`、`1080P/bytevc1/1080x1920` |
| 播放条顶部频道栏 | PASS | 推荐预览按 OK 进入正常播放条后，顶部显示首页、推荐、短剧、漫剧、AI剧、搜索、榜单、收藏、历史、预约、设置；按上键可进入频道栏 |
| 播放中切换频道 | PASS | 播放条呼出后按上键进入频道栏，聚焦“短剧”“搜索”“设置”并按 OK 均能关闭播放器并进入对应页面；短剧页日志 `Display mode restored to system default`，无播放器画面或音频残留 |
| 推荐预览 MENU 隔离 | PASS | 推荐预览按 MENU 不弹出侧栏；按 OK 进入正常播放器后 MENU 仍打开原选集侧栏 |
| 推荐首屏缓存 | PASS（单测） | `RecommendationFeedTest.fetchedPagesStayWarmAfterPagingAdvances` 验证第二页推进后再次读取第一、二页不再发起网络请求，返回内容不跳页 |
| 推荐无缝换片 | PASS | 预览按 ↓ 后旧画面保持到新媒体就绪，日志显示 `Playback first frame episode=2 preloaded=true reused=true elapsedMs=2230` |

本轮实机输入均为 ADB 注入，不是物理遥控器。长时间连续推荐滑动、弱网重试、更多账号推荐池长度和播放中频道切换后的二次播放仍待验证。

最终 1.1.3 Release 候选复测：账号恢复前会预热当前身份，恢复后按账号身份再预热；从短剧返回推荐日志 `elapsedMs=30`，首帧约 `2.7s`，首次进入首帧约 `4.5s`。完整门禁 `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过，242 项测试、0 失败、0 错误、9 跳过；Release APK/AAB 的最终签名摘要见 v1.1.3 GitHub Release。

## 2026-11-18 推荐页仅播放横屏视频（Debug 实机）

验证分支为 `codex/landscape-recommendation`。账号推荐流逐条读取 `video_list[0].vertical`：`true` 的竖屏作品在入队前剔除，未知值保留；剔除后继续翻页凑满首屏，服务端游标仍按原始条目推进。设备输入均为 ADB 注入。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 横屏推荐过滤 | PASS（单测） | 新增单测覆盖显式竖屏剔除、未知方向保留、纯竖屏首批继续翻页并保持原始 `offset` |
| S621 连续换片 | PASS | 推荐页连续切换 6 条，日志均为 `1080P/bytevc1/1920×1080`，未出现 `1080×1920` |
| 完整门禁 | PASS | `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；247 项测试、0 失败、0 错误、9 跳过 |

## 2026-11-19 每次切入推荐页刷新新一批（Debug 实机）

验证分支为 `codex/recommend-fresh`。进入推荐标签页时重开账号推荐会话并清空当前批页面缓存，同时保留已看 ID 过滤；原先的启动期首屏预热不再使用，避免把上一次的推荐页缓存重新播放。设备输入为 ADB 注入的点击与返回键。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 连续切入刷新 | PASS | S621 连续 3 次从首页切入推荐，日志均为 `Recommendation start items=6 fresh=true`；首批首个 ID 分别为 `7690038018282884120`、`7700436138195962904`、`7699769748476677144`，每次都是不同批次 |
| 旧页缓存不复用 | PASS（单测） | `resetStartsNewBatchWithoutReplayingSeenItems`：`reset()` 后重新请求 `offset=0` 且不带 `session_id`，服务端重复返回的旧条目被已看 ID 过滤，只输出新条目 |
| 稳定性 | PASS | 三次切入及返回均正常，日志无 `FATAL EXCEPTION` / `ANR` |
| 本地回归 | PASS | `:core:test :app:testDebugUnitTest :app:assembleDebug` 通过；247 项测试、0 失败、0 错误、9 跳过 |

限制：本轮只验证登录账号路径；未在已登录设备上清除账号复测游客混排，长时间连续切换与弱网重试未覆盖。

## 2026-11-19 v1.1.4 Release 发布验证

版本升级为 `1.1.4 / 10104`。完整门禁 `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；247 项测试、0 失败、0 错误、9 跳过。Release APK v2 签名校验通过，签名证书 SHA-256 为 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| Release 覆盖安装 | PASS | S621 从 1.1.3 Debug 覆盖安装 `1.1.4 / 10104` Release，应用数据与登录态保留 |
| Release 连续切入 | PASS | 连续 2 次从首页切入推荐，日志均为 `fresh=true`；首批首个 ID 为 `7688736133714299928`、`7704513023825693720`，批次不同，约 6.6 秒进入首屏 |
| Release 稳定性 | PASS | 切入、返回和播放均正常，日志无 `FATAL EXCEPTION` / `ANR` |
| 产物摘要 | PASS | 正式包 APK SHA-256 `FC3A38F504F48C7038F6130F350C6729190D3042AD9A61BD73AC9FF5BCECD689`；AAB SHA-256 `3491364B8B4333751ABA6595275AE596E9716F1279CABFCCCF24DEDE3AD6AD39` |

## 2026-11-19 账号观看历史与播放进度双端同步

验证包基于 `1.1.4 / 10104` 任务分支构建，使用原 Release 签名覆盖安装到 S621；输入仍为 ADB 注入。本轮修复“电视历史和手机历史互不同步”：历史读取改用 `/reading/bookapi/read_history/list/v`，播放进度继续兼容 `/read_progress/list/v1/`；上报时先写 `/read_history/update/v`，再写 `/read_progress/upload/v1/`。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 云端完整历史读取 | PASS | 修复前启动日志为 `auto sync history=50`；修复后为 `auto sync history=500 favorites=11`，说明电视已能读取手机历史列表而不只是 50 条进度窗口 |
| 历史与进度双写 | PASS | 播放《大唐：这小子路子太野》后日志为 `upload result=true err=-`；首次实测的错误 `100103` 已定位为 `is_multi_season` 应为整数，修正后上报成功 |
| 云端回读闭环 | PASS | 强制停止并重启后重新同步，首页“接着看”显示该剧第 9 集、`00:19`，确认更新后的集数和秒数已从云端重新取得 |
| 历史合并与去重 | PASS（单测） | 覆盖历史分页、历史与进度较新者合并、保留历史标题/封面、本机较新时上传、同时间戳不反复上传，以及删除 tombstone 阻止复活 |
| 完整门禁 | PASS | `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；255 项测试、0 失败、0 错误、9 跳过 |
| 签名 | PASS | APK v2 签名通过，证书 SHA-256 为 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5` |

限制：本轮没有直接操作手机红果 App 的“观看历史”页面。已确认电视读取完整云端历史、历史/进度双写成功且重启后可从云端回读；手机端最终展示仍需用户在同一账号下人工核对。物理遥控器未使用，按键均为 ADB 注入。

## 2026-11-19 v1.1.5 Release 发布验证

版本升级为 `1.1.5 / 10105`。完整门禁 `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；255 项测试、0 失败、0 错误、9 跳过。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| Release 覆盖安装 | PASS | S621 从 `1.1.4 / 10104` 覆盖安装 `1.1.5 / 10105` Release，应用数据与登录态保留；冷启动约 0.7 秒进入首页 |
| 完整历史同步 | PASS | 启动后日志为 `auto sync history=500 favorites=12`，历史页正常显示云端观看记录及集数、进度 |
| 播放与进度双写 | PASS | 从历史页播放《千年待我归》第 1 集，实际出画；日志 `upload result=true err=-`，进度持续上报到约 49 秒 |
| 稳定性 | PASS | 启动、同步、播放与返回过程中无 `FATAL EXCEPTION` / `ANR` |
| 签名 | PASS | APK v2 签名通过，证书 SHA-256 为 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5` |
| 产物摘要 | PASS | APK SHA-256 `D2C30FA726EA9ECFE571DA32B74D12162878FA73894ADD707A3190F739B58266`；AAB SHA-256 `4286D9AB9C5914464D9E59DC9FDB96259D0EEC6544D201CE2DB82CD5AA4E3137` |

限制：本轮仍未直接操作手机红果 App 的“观看历史”页面，手机端最终展示需在同一账号下人工核对；S621 输入均为 ADB 注入，未使用物理遥控器。

## 2026-11-20 v1.1.6 Release 发布验证

版本升级为 `1.1.6 / 10106`。完整门禁 `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；255 项测试、0 失败、0 错误、9 跳过。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 列表管理按钮移除 | PASS | 收藏页不再显示“检查更新”和“管理收藏”，历史页不再显示“管理记录”；顶部操作栏整体移除，海报网格直接从导航栏下方开始 |
| 选中预览移除 | PASS | 历史、收藏及各列表页焦点移动到焦点居中后，均不再显示剧名、观看进度和分类预览区域 |
| Release 覆盖安装 | PASS | S621 从 `1.1.5 / 10105` 覆盖安装 `1.1.6 / 10106` Release，应用数据与登录态保留 |
| 播放回归 | PASS | 从历史页播放《阳谋正道：开局入宫，从内廷开始颠覆王朝》第 1 集实际出画，日志 `Playback first frame ... elapsedMs=3414`、`Playback ready` |
| 稳定性 | PASS | 启动、切换列表、移动焦点、播放和返回过程中无 `FATAL EXCEPTION` / `ANR` |
| 签名 | PASS | APK v2 签名通过，证书 SHA-256 为 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5` |
| 产物摘要 | PASS | APK SHA-256 `BB1D9A5F90496DBE6027E2F344D80C8ABC84F0AD10473E189F929A0910FB60A7`；AAB SHA-256 `CB431C90164833EB24DD76381A2586C2A4A68A4711A7299D1143F27A5BFA3` |

限制：S621 输入均为 ADB 注入，未使用物理遥控器；收藏卡片底部的“尚未检查更新”是内容状态，不是已移除的顶部操作按钮。

## 2026-11-20 v1.1.7 Release 发布验证

版本升级为 `1.1.7 / 10107`。完整门禁 `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；255 项测试、0 失败、0 错误、9 跳过。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 集数分组宽度 | PASS | 分组按钮改为按内容自适应宽度；超出侧栏宽度时改为横向滚动，焦点切换时自动滚动到可见位置 |
| Release 覆盖安装 | PASS | S621 从 `1.1.6 / 10106` 覆盖安装 `1.1.7 / 10107` Release，应用数据保留 |
| 稳定性 | PASS | 启动后无 `FATAL EXCEPTION` / `ANR` |
| 签名 | PASS | APK v2 签名通过，证书 SHA-256 为 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5` |
| 产物摘要 | PASS | APK SHA-256 `32897950ECF3D58DDAF77690FB8BB639ACF9352167D1471F85FE7515B54F3A0E`；AAB SHA-256 `0C6A58BAFF8FC9483AADCD01AAC87D98071E1FC8D1521E72F96F27FA8E590CD5` |

## 2026-11-21 v1.1.8 播放超时与 S621 黑屏修复（Release 实机）

版本升级为 `1.1.8 / 10108`。验证分支为 `codex/playback-connection-timeout`，验证包使用原 Release 签名覆盖安装到 S621。

根因有两层：

- 《阳谋正道》第 37 集只返回单一 `1080P/bytevc1/1922x1080` 档位。解码器实际支持 1080P，但旧的持久化失败记录按原始编码宽度 `1922` 保存，后续选流又按 `1920` 查询，单档被全部过滤后抛出 `NoPlayableQualityException`（R8 映射为 `J1`）；网页兜底同时返回 HTTP 403。
- S621 的 `SurfaceView` 会被平台 HWComposer Overlay 路径丢弃，播放器仍在走时只有声音、没有可见视频层。

本轮修复：

- 播放 API、设备注册、网页兜底和媒体分段请求各自限时（播放通道 8 秒、媒体分段 15 秒），单个卡死线路不再耗尽整轮恢复预算。
- 媒体分段可对 Socket/EOF/异常正文截断续读；取消请求不再被当作网络故障或继续尝试其他档位；主链路真实网络错误不再被误报成“无可播放清晰度”。
- `1922x1080`、`1282x720`、`962x540` 等对齐尺寸按 `1920x1080`、`1280x720`、`960x540` 探测解码能力并共享同一条失败记录。
- 同一档位首次解码失败只进入观察期，重复失败才持久化拒绝；连续播放 15 秒后，成功记录会清除该档位的旧失败记录，避免“首帧能放、10 秒后解码失败”的档位被误判为健康。
- 某集的主档位全部被过滤时，仍允许最优档位进行一次真实 ExoPlayer 尝试；只有真实解码失败才进入恢复流程。
- S621 播放视图改回 `TextureView`，避免 Overlay 层被系统丢弃导致黑屏。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 单一 1080P 档位 | PASS | 第 37 集选流为 `1080P/bytevc1/1922x1080`，`Playback first frame episode=37 ... elapsedMs=1135`；持续播放后旧失败记录被 `Cleared stale decoder failure after successful frame: hevc|1920|1080` 自动清除 |
| 重复验证 | PASS | 重新进入第 37 集，`Playback candidates ...=true`，首帧 `elapsedMs=1310`，画面正常 |
| 1080P 恢复播放 | PASS | 首页“接着看”第 38 集从 19.8 秒恢复，首帧 `elapsedMs=2901`，画面正常 |
| 连续切集 | PASS | 第 37→38→39 集连续切换，后两次均 `preloaded=true reused=true`，首帧分别为 `233ms`、`266ms` |
| 远距离拖动 | PASS | 拖到约 74 秒触发 `STATE_BUFFERING`，`stalledMs=1484` 后恢复；继续拖到 91.9 秒，`stalledMs=795` 后恢复，未出现播放失败 |
| 黑屏回归 | PASS | `SurfaceView` 版本在同一集上仅声音无画面；改为 `TextureView` 后，恢复播放、单档 1080P、连续切集和拖动后 ADB 截图均持续显示视频画面 |
| 完整门禁 | PASS | `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；263 项测试、0 失败、0 错误、9 跳过 |
| 签名与产物 | PASS | APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`；最终 APK/AAB 摘要见 v1.1.8 GitHub Release |

限制：S621 输入均为 ADB 注入，未使用物理遥控器；ADB `screencap` 与日志已确认视频层出画，但未用外部相机对投影幕布做独立人工拍摄确认。

## 2026-11-22 v1.1.15 选集分组平铺与播放条精简（Debug 实机）

版本升级为 `1.1.15 / 10115`。验证分支为 `codex/episode-flat-grid`，验证包为同签名 Debug 构建，覆盖安装到 S621。

本轮改动：

- 详情页选集的 20 集分组标签改为一行横向平铺，点选即切换到该组集数；移除“上一组 / 下一组 / 跳转集数”。
- 分组按钮宽度按文字自适应，不再按等分撑满整行。
- 播放条移除常驻的“当前 / 总时长 · 分辨率 · 编码尺寸 · 片源码率”信息，保留片名、简介、进度、播放/暂停和右侧集数；缓冲、结束、定时停止等临时状态提示不受影响。
- 修正选集焦点映射：分组标签左右移动在组之间循环，第一行集数向上回到当前选中的组。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 分组平铺 | PASS | 《灵气崩塌》（45 集）显示“第 1—20 集 / 第 21—40 集 / 第 41—45 集”三个标签同一行，无上一组、下一组、跳转集数 |
| 分组切换 | PASS | 《嫌疑人的秘密2藏金生死线》（88 集）选中“第 41—60 集”后，下方正确显示 41–60，焦点落在第 41 集 |
| 按钮宽度自适应 | PASS | 分组标签按文字宽度收紧排列，不再等分占满整行 |
| 播放条精简 | PASS | 播放《嫌疑人的秘密2藏金生死线》第 43 集，OK 呼出播放条后不再出现“当前时长 / 总时长 · 1080P · 1920×1080 · 片源码率”一行 |
| 编译 | PASS | `:app:compileDebugKotlin`、`:app:assembleDebug` 通过 |
| 回归测试 | PASS | `:core:test` 通过 |
| 实机焦点 | PARTIAL | 分组标签与集数的上下左右焦点移动已用 ADB 注入按键验证；未使用物理遥控器 |

限制：分组切换仍会重建详情页，超长剧集可能出现轻微闪烁；本轮只验证了 45 集和 88 集两部剧，未覆盖全部 1000 集和不同 TV 型号。S621 输入均为 ADB 注入。
## 2026-11-21 推荐预览与正常播放按键分离（Debug 实机）

验证分支为 `codex/recommendation-player-mode`，S621 覆盖安装 `1.1.13 / 10113` Debug 包。设备输入均为 ADB 注入，不是物理遥控器。推荐预览采用专用方向键映射：`↑/↓` 换片，`←/→` 按顶部标签顺序切页，不依赖焦点寻路。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 推荐预览常显界面 | PASS | 每部推荐的预览都同时显示顶部“首页/推荐/短剧/…/设置”菜单和底部片名、单行简介；截图中没有播放/暂停按钮、时间或进度条 |
| 推荐预览上下换片 | PASS | 预览按 `↓` 后从《少夫人来自东北3》切到《穿越八零，我把娘俩宠成宝》，顶部菜单与底部片名/简介立即随新片更新，没有把白色焦点交给顶部标签 |
| 推荐预览左右切页 | PASS | 推荐预览按 `←` 直接回首页；重新进入推荐后按 `→` 直接进入“短剧”，按顶部标签顺序切页，而不是移动菜单焦点 |
| OK 进入正常播放器 | PASS | 按 OK 后出现片名、集数、播放/暂停按钮、时间和进度条，流不重新打开 |
| 正常播放器隐藏顶栏 | PASS | 顶栏仅在推荐预览出现；按 OK 进入第 1 集、收起后重新呼出控制条的第 2 集，以及按 `↓` 切到的第 3 集，均只显示播放按钮、时间和进度条，顶部“首页/推荐/…”标签栏完全隐藏 |
| 正常播放器上下切集 | PASS | 推荐确认后的《穿书反派成了女主白月光》先按 `↓` 到第 2 集，再按 `↑` 回第 1 集；日志依次为 `Playback first frame episode=2`、`episode=1`，未切换到其他推荐 |
| 界面无返回按钮 | PASS（代码/界面） | 详情页标题、收藏/历史合集页、推荐错误页和播放错误页均不再渲染返回按钮；手机号登录失败弹窗的恢复动作改为“关闭”。物理遥控器 BACK 键仍执行原有返回/退出逻辑 |
| 编译与单测 | PASS | `:app:compileDebugKotlin :core:test` 通过 |
| 稳定性 | PASS | 推荐进入、换片、确认播放和上下切集期间无 `FATAL EXCEPTION` / `ANR` |

## 2026-11-21 v1.1.11 播放取流超时修复（Release 实机）

版本升级为 `1.1.11 / 10111`。验证分支为 `codex/playback-timeout-diagnosis`，Release 包使用原签名覆盖安装到 S621。

根因不是单纯的 CDN 超时：旧取流接口在服务端软拦截下返回 HTTP 200 + 0 字节；旧逻辑把它当作可重试超时，再叠加多条通道、身份轮换和媒体读取重试，最终形成数分钟等待。当前有效入口为：

`GET https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/video_tab/multi_video_model/v1/`

本轮修复：

- `video_tab` 使用 v5 carrier（`x-khronos` / `x-helios` / `x-medusa`），并把 v5 Signer 提升为进程级共享实例；主播放和预加载不再表现为两个进程身份。
- 取流链改为 `video_tab` 优先，共享约 10 秒前台预算；空响应最多刷新一次匿名身份，普通超时不会被包装成确定性失败。
- 匿名注册超时不再错误设置线程中断；一次注册超时不会再让后续请求被判定为取消。
- 媒体分段支持短 `206` 续读、302 跟随、单请求 6 秒和单逻辑 Range 12 秒预算；总预算临近结束时，单请求超时同步缩短。
- 首帧 watchdog 绑定当前播放器；迟到的旧播放器事件不会清掉新播放器的 watchdog，暂停恢复后会重新计时。
- 网站完整 H264 兜底失败时，不丢弃已签名且设备可解码的 HEVC 档位；避免把可播放剧集误报为 `source-unavailable`。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 冷启动“接着看” | PASS | 第 351 集 `1080P/bytevc1`，首帧 `elapsedMs=3794`；随后自动续播第 352 集首帧 `elapsedMs=1000` |
| 目标第 350 集 | PASS | `1080P/bytevc1/1922x1080`，首帧 `elapsedMs=1329`，画面与字幕正常；后续自动推进到第 352、353 集，首帧分别为 `185ms`、`178ms` |
| HEVC-only + 网页 403 | PASS | 第 366 集 v5 仅返回 `1080P/bytevc1/1920x1080`，网站完整片源返回 403；应用继续播放 HEVC，首帧 `elapsedMs=1332`，不再显示 `source-unavailable` |
| 暂停恢复 | PASS | ADB 注入暂停 3 秒再恢复，画面继续出画，无 watchdog 误报 |
| 稳定性日志 | PASS | 第 350–353 集连续播放及第 366 集复测后，日志无 `FATAL EXCEPTION`、`ANR`、`source-unavailable`、`NoPlayable`、watchdog 误报或播放失败 |
| 完整门禁 | PASS | `:app:testDebugUnitTest :core:test` 共 269 项，0 失败、0 错误；`:app:assembleRelease`、`:app:bundleRelease`、`:app:lintVitalRelease` 通过 |
| 签名与产物 | PASS | APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`；APK SHA-256 `0C4679593E46A74A20E319A1FD6BCDF2559A51AA26A86AC7FF0121142D3962AC`；AAB SHA-256 `A3444324569A4FC5F6B9E49D250D4A1774FC576C03258EA56E63D87AEC437554` |

限制：S621 输入均为 ADB 注入，未使用物理遥控器；未完整播放全部 1000 集，也未覆盖数小时连续播放、所有网络环境和全部 TV 型号。分辨率/选集弹窗的“定位”按钮在 S621 上可能被挤出可视区域，这是非播放 UI 问题，本轮未修。

## 2026-11-21 v1.1.12 画质标注与真实码率修正（Release 实机）

版本升级为 `1.1.12 / 10112`。验证分支为 `codex/playback-timeout-diagnosis`，Release 包使用原签名覆盖安装到 S621。

本轮不是简单地把 1080P 标签改成更高数值，而是修正了“标签与真实片源不一致”的根因：

- 服务端存在 `definition=1080p`、但编码尺寸只有 `854×480`、码率 `323084 bps` 的片源。旧逻辑优先信任 `definition`，因此 HUD 会显示 1080P，实际解码却只有 480P。
- 即使是真实的 `1922×1080` 片源，当前剧集部分集数也只有约 `0.38–0.59 Mbps`，明显低于常见高码率 1080P，因此主观上会显得偏软。
- 新逻辑优先用 `vwidth` / `vheight` 计算实际清晰度，只有尺寸缺失时才回退到服务端 `definition`；同时解析 `real_bitrate` / `bitrate` 和帧率，同一分辨率优先选择高码率源。
- 播放条和播放侧栏现在显示真实解码尺寸与片源码率，例如 `1080P · 1922×1080 · 片源码率 508 kbps`；设置项改为“分辨率上限”，避免把分辨率标签误当成最终锐度。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 真实 1080P 播放 | PASS | 第 391 集选流 `1080P/bytevc1/1922x1080/508371bps`，首帧 `elapsedMs=1673`；ADB 截图中的播放条显示 `1080P · 1922×1080 · 片源码率 508 kbps`，播放侧栏同步显示相同参数 |
| 片源无 1080P 档 | PASS | 第 395 集服务端只返回 `480P/bytevc1/854x480/337670bps` 及更低档位；最终 1.1.12 播放条如实显示 `480P · 854×480 · 片源码率 338 kbps`，不再用设置上限冒充实际片源 |
| 服务端标签错标 | PASS | 实测同一剧集存在 `definition=1080p`、`854×480`、`323084bps` 的片源；新增单测确认新逻辑将其归类为 `480P / qualityValue=480`，不再显示为 1080P |
| 同分辨率高码率优先 | PASS | 新增单测用两条 1080P 片源验证：`2000000bps` 排在 `800000bps` 前，且兼容缺少码率字段的旧片源 |
| 预加载切集 | PASS | 第 391→392 集使用已预加载片源，首帧 `elapsedMs=224`；最终 1.1.12 包第 395→396 集首帧 `elapsedMs=297`，均无黑屏、超时或解码失败 |
| 完整门禁 | PASS | `:app:testDebugUnitTest :core:test` 共 273 项，0 失败、0 错误、9 跳过；`:app:assembleRelease`、`:app:bundleRelease`、`:app:lintVitalRelease` 通过 |
| 签名与产物 | PASS | APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`；APK SHA-256 `810D52435977309F9A06CC4D29375623659495820A314EEFC6D23B83AAA23F56`；AAB SHA-256 `BBEBEF489BA980B49CC8FDEB55546D8B5C6F6164DD664BC1C734A04C9023C49E` |

限制：服务端无法提供更高码率片源时，App 不会用锐化滤镜伪造“更清晰”；同一个 1080P 标签仍可能只有约 0.5 Mbps。连续探测期间匿名播放身份曾短暂返回空响应，等待约 60 秒后同一集恢复并真实出画，这是服务端额度/空响应限制，不是本轮播放超时回归。S621 输入均为 ADB 注入，未使用物理遥控器。

## 2026-11-21 v1.1.13 推荐预览与正常播放器分离（Release 实机）

版本升级为 `1.1.13 / 10113`。验证分支为 `codex/recommendation-player-mode`，已合入 `v1.1.12` 的播放取流、超时和真实码率修复。Release 包使用原签名覆盖安装到 S621，应用数据与登录态保留；设备输入均为 ADB 注入，不是物理遥控器。

推荐预览采用专用方向键映射：`↑/↓` 换片，`←/→` 按顶部标签顺序切页，不依赖焦点寻路；`OK` 进入正常播放器。正常播放器显示播放按钮、时间和进度条，顶部频道标签始终隐藏，`↑/↓` 切换上下集。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 推荐预览常显界面 | PASS | 推荐预览同时显示顶部“首页/推荐/短剧/…/设置”菜单和底部片名、单行简介；截图中没有播放/暂停按钮、时间或进度条 |
| 推荐预览上下换片 | PASS（Debug） | 预览按 `↓` 后从《少夫人来自东北3》切到《穿越八零，我把娘俩宠成宝》，顶部菜单与底部片名/简介立即随新片更新，没有把白色焦点交给顶部标签 |
| 推荐预览左右切页 | PASS（Debug） | 推荐预览按 `←` 直接回首页；重新进入推荐后按 `→` 直接进入“短剧”，按顶部标签顺序切页，而不是移动菜单焦点 |
| Release 预览与确认 | PASS | S621 Release 预览《夜晚的答案》显示顶部标签和底部片名/简介；按 OK 后仍为《夜晚的答案》第 1 集并正常出画，没有串片 |
| 正常播放器隐藏顶栏 | PASS | 按 OK 后出现片名、集数、播放按钮、时间和进度条，顶部标签栏消失；Debug 实机另行验证了控制条收起/重呼与第 3 集切换时顶栏均保持隐藏 |
| 正常播放器上下切集 | PASS（Debug） | 推荐确认后的《穿书反派成了女主白月光》先按 `↓` 到第 2 集，再按 `↑` 回第 1 集；日志依次为 `Playback first frame episode=2`、`episode=1`，未切换到其他推荐 |
| 界面无返回按钮 | PASS（代码/界面） | 详情页标题、收藏/历史合集页、推荐错误页和播放错误页均不再渲染返回按钮；物理 BACK 键仍执行原有返回/退出逻辑 |
| Release 覆盖安装 | PASS | S621 覆盖安装 `1.1.13 / 10113` Release 成功，应用数据与登录态保留 |
| 完整门禁 | PASS | `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；273 项测试、0 失败、0 错误、9 跳过 |
| 签名与产物 | PASS | APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`；APK SHA-256 `C09F56745CBD74B18B4467DF14A2924AA4835D5F79D652CB48E4B8589EFAB16E`；AAB SHA-256 `DABAD8F7BE0E6E0A62DAAF68AB92A852E140E8E1F5830F84319967411BC61C4D` |

限制：Release 仅完成推荐预览、OK 进入正常播放器和首次控制条显示验证；随后用户要求停止测试，未继续复跑 Release 控制条重开和上下切集。测试期间系统投屏应用 `com.jmgo.holacast.x` 曾抢占前台并显示其自身的“打开链接失败”，不是红果短剧崩溃；红果短剧进程保持运行，日志无 `FATAL EXCEPTION` / `ANR`。

## 2026-11-21 v1.1.14 弹幕拉取恢复（Release 实机）

版本升级为 `1.1.14 / 10114`。验证分支为 `codex/recommendation-player-mode`，Release 包使用原签名覆盖安装到 S621，应用数据与登录态保留；设备输入均为 ADB 注入。

本轮定位到两个叠加问题：

- 弹幕循环连续失败 5 次后会直接退出，且失败路径没有日志；短暂网络抖动或服务端限流后，本集后续弹幕会永久停止。
- 弹幕请求直接复用共享 `OkHttpClient`，没有单次调用截止时间；连接/TLS 路由被挂住时会在 `execute()` 内长时间等待，重试逻辑根本得不到异常。

修复为：

- 每次弹幕请求设置 8 秒调用超时，卡住的请求会进入失败路径。
- 失败后按 2 秒起步、最高 15 秒的退避持续重试，不再累计 5 次后退出；成功一页后重置失败计数。
- 增加开始、线程启动、重试、窗口完成和到达片尾日志，便于下次直接区分“服务端无数据”和“客户端未拉取”。
- 从推荐预览按 OK 进入正常播放器时，如果拉取任务已经结束，会补启动一次。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 服务端数据核对 | PASS | 《朝夕至爱》第 37 集 0–60 秒接口返回 180 条；《穿书反派自救指南》第 7 集仅 4 条，时间点为 3.4s、12.1s、14.9s、19.9s |
| 稀疏弹幕解释 | PASS | 第 7 集播放到 30 秒时 4 条均已飘过，因此画面为空并非拉取失败；客户端不会循环重放旧评论 |
| Debug 弹幕渲染 | PASS | 《穿书反派自救指南》播放中截图可见“好熟悉的剧情”“后面把男主当成拯救他的神”等滚动弹幕 |
| Release 弹幕渲染 | PASS | S621 覆盖安装 `1.1.14 / 10114` 后播放《朝夕至爱》，截图可见“这家庭也太和睦了吧，无条件赞”“瞬间放心了”等滚动弹幕 |
| 覆盖安装 | PASS | Release 包覆盖安装成功，`versionName=1.1.14`、`versionCode=10114`，应用数据与登录态保留 |
| 完整门禁 | PASS | `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；273 项测试、0 失败、0 错误、9 跳过 |
| 签名与产物 | PASS | APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`；APK SHA-256 `E5A901BF60A629BF04726005D8093B573D4E55B57F27D2FDDA3DE2906757D5EE`；AAB SHA-256 `CFC6D59B3F629FCD97B8E3223972BC547F885C79E288FDDAE5381576218167A8` |

限制：上游每集弹幕数量差异很大，部分集数只有个位数甚至 0 条；当前设计不会循环重放旧评论，也不会生成虚假弹幕。S621 输入均为 ADB 注入，未使用物理遥控器。

## 2026-11-22 弹幕分页游标修复（本地）

用户反馈弹幕只在开头出现。本轮仅检查本地代码和公开接口，未连接投影仪，未安装或发布新版本。

- 旧请求每页都发送空 `cursor`，只依赖 `next_query_danmaku_list_time`；该时间跳到片尾时会提前结束，无法继续真实分页。
- 现在同时解析并传递 `common_list_info.cursor` / `has_more`，时间游标停滞时只前进 1 秒并保留列表游标；由服务端明确返回 `has_more=false` 后结束。
- 本地公开接口样例验证了首页与后续页的服务端游标续取。截图对应《妹妹重生后当众让我抢婚》第 2 集的服务端计数只覆盖 0–30、30–60、60–90 秒；两分钟后是否有可见弹幕仍取决于该集真实评论，不能通过重放旧弹幕伪造。
- 本地新增状态机单测，覆盖跨 120 秒续页、时间提示跳到片尾但仍有分页、时间游标停滞、明确终页与预读节流。实机画面和长时间播放未验证。

## 2026-11-22 弹幕后台线程与连播修复（Debug 实机）

- 根因是弹幕后台线程直接读取 Media3 的 `duration/currentPosition`，触发 `Player is accessed on the wrong thread`，任务立即退出；切换集数时该问题会再次出现。
- 主线程保存真实时长和播放位置快照，后台只读快照；新集在播放器 READY 前等待，不再使用默认 600 秒或上一集的播放位置。
- 切集开始即取消旧任务，清理工作线程残留中断状态，并增加后台异常日志。播放器 HUD、历史与云端进度忽略 Media3 的 `TIME_UNSET`。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 单集后续分页 | PASS | 第 6 集真实时长 325 秒，弹幕按播放进度持续拉取至片尾 |
| 自动连播 | PASS | 第 7 集预加载切集后重新从 0 秒取弹幕，持续至 240–267 秒终页；第 8 集再次正常取到 90–120 秒窗口 |
| 实机弹幕画面 | PASS | 第 7、8 集截图均显示多条真实滚动弹幕；连续自然播放约 9 分钟 |
| 构建与回归 | PASS | `:core:test :app:testDebugUnitTest :app:assembleDebug` 通过 |
| 版本发布 | NOT_RUN | 仅覆盖安装 `1.1.14 / 10114` Debug 验证包；未构建或发布新 Release |

设备输入为 ADB 注入，不是物理遥控器。

## 未验证或有限制

| 项目 | 状态 | 说明 |
| --- | --- | --- |
| 物理遥控器按键 | NOT_RUN | 本次使用 ADB 注入按键；S621 是实体设备，但没有人工按物理遥控器 |
| 投影画面人工确认 | PARTIAL | ADB 截图、SurfaceFlinger 合成状态和播放日志均正常，但本轮没有独立人工/相机观察投影输出；`screencap` 不能替代物理画面确认 |
| 二维码取消与过期 | NOT_RUN | 最终 Release 验证时账号已登录；为避免清除已确认的登录态，未在最终包上重复执行退出后取消/等待过期 |
| 长时间连续播放 | PARTIAL | 2026-11-16 完成约 8 分钟、9 集自动连播；2026-11-17 完成 1.1.1 的 12 分钟连播和 1.1.2 的 4 分钟连播；数小时播放、内存和解码热稳定性仍未验证 |
| 多应用同时硬解 | NOT_RUN | 已验证从 `douyinTV` 切回红果后正常出画，但未验证两个应用同时在前台硬解播放器 |
| 其他 TV 型号 | NOT_RUN | 仅验证 S621；其他厂商的 D-pad、解码器和音频输出可能不同 |
| 手机扫码输入 / 备份 | NOT_RUN | 未在本轮做手机端联调 |
| 应用内更新 | N/A | 本分支已禁用上游自动更新，改由 GitHub Release 手动发布 |
| 当前视频播放 | PASS | v5 签名通道已恢复正片；部分新剧只提供单一 1080P HEVC 档，且官网完整 H264 兜底返回 403，播放能力仍受服务端片源限制 |

## 复现命令

```powershell
$adb = 'C:\Users\63054\AppData\Local\Android\Sdk\platform-tools\adb.exe'
& $adb -s 192.168.1.47:5555 install -r app\build\outputs\apk\release\app-release.apk
& $adb -s 192.168.1.47:5555 shell am start -n com.edwinpzy.hongguoduanju/com.hongguotv.nativeapp.MainActivity
& $adb -s 192.168.1.47:5555 shell input keyevent 20
& $adb -s 192.168.1.47:5555 shell input keyevent 23
& $adb -s 192.168.1.47:5555 shell input keyevent 19
& $adb -s 192.168.1.47:5555 shell input keyevent 20
```

> 本轮长按确认使用 `sendevent /dev/input/event9 1 28 1`、等待 1 秒后发送 `1 28 0`，用于模拟真实持续按键。以上均为 ADB / 输入子系统注入，不等同于人工按物理遥控器。

## 2026-11-22 v1.1.16 推荐预览回归恢复与发布合并（Release 实机）

版本升级为 `1.1.16 / 10116`。验证分支为 `codex/episode-flat-grid`，S621 覆盖安装原签名 Release。该分支从 `main` 创建时未带入推荐预览提交，导致预览被当成普通播放器显示；本轮将推荐预览/正常播放器模式分离、预览保留顶部标签栏的修复，与 `codex/recommendation-player-mode` 上的弹幕分页、重试和连播修复合并，保留选集分组平铺与精简播放条。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 推荐预览界面 | PASS | 《心动梨子》和《攻略诡异：我有一个女鬼催眠APP》预览均显示顶部频道标签栏、底部片名和单行简介；没有播放/暂停按钮、时间或进度条 |
| 预览上下换片 | PASS | 预览按 `↓` 从《嫌疑人的秘密2藏金生死线》切到《穿越八零，我把娘俩宠成宝》，没有进入平铺卡片区；顶部标签和底部信息持续随片更新 |
| 预览左右切页 | PASS | 从“推荐”按 `→` 切到“短剧”，白色焦点仍停在顶部标签栏；按 `←` 回到“推荐”并恢复预览界面 |
| OK 进入正常播放器 | PASS | Release 预览《攻略诡异：我有一个女鬼催眠APP》按 OK 后仍为同剧第 1 集，没有串片；顶部频道标签栏消失，播放/暂停按钮、时间、进度条和集数出现 |
| 正常播放器上下切集 | PASS | Release 播放器按 `↓` 从第 1 集切到第 3 集（连续两次按键均生效），仍为同一部剧，未切回推荐预览；Debug 另验证第 13→14 集 |
| BACK 层级 | PASS | 正常播放器第一次 BACK 收起播放控制层，第二次返回剧集详情；预览 BACK 返回频道页。详情页和预览均不渲染返回按钮 |
| 完整门禁 | PASS | `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；280 项测试、0 失败、0 错误、9 跳过 |
| 签名与产物 | PASS | APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`；APK SHA-256 `BB359AA05F028C34ED240C603F32B3D87024E9D47B7B99454E9556E089F710B7`；AAB SHA-256 `CBC4EA4C52DF1DF517BB5AE22C592C21A3D71362F8F7C1B565762669AE90E6D3` |
| 覆盖安装 | PASS | S621 覆盖安装 Release `1.1.16 / 10116` 成功，应用数据保留 |
| 稳定性 | PASS | 预览进入、OK 播放、上下切集和 BACK 退出期间无 `FATAL EXCEPTION` / `ANR` |

限制：S621 输入均为 ADB 注入，不是物理遥控器；本轮未继续排查弹幕显示问题，也未验证全部推荐片源、数小时连续播放和不同 TV 型号。发布验证只覆盖预览、同剧确认、播放器上下切集和退出层级。

## 2026-11-22 v1.1.17 仅 ByteVC2 片源的 HEVC 兜底恢复（Release 实机）

发布版本为 `1.1.17 / 10117`。验证分支为 `codex/episode-flat-grid`；下列 S621 实机证据来自同一修复提交 `b71f76a` 的 Release 构建，构建时版本名仍为 `1.1.16`，`1.1.17` 包已完成覆盖安装但未重复导航复测。

根因：目标剧集《硬核求生恋爱指南》第 6 集（videoId `7708197063116196888`）的 `video_tab` 响应 5 档全部为 `bytevc2`（H.266/VVC），S621 只有 `c2.mtk.hevc.decoder`，没有 VVC 解码器。服务端 `fallback_api` 自带 `codec_type=4`；原兼容请求使用 `codec_type=0&force_codec=h264`，实测仍返回全部 `bytevc2`，所以重试和“尝试 720P”都无效。

修复：当模型全部为 `bytevc2/bvc2` 时，把 `fallback_api` 的 `codec_type` 改为 `3`（ByteVC1/HEVC）；若仍不可播放，再尝试 `1`（H.265）。兼容请求不再附加无效的 `force_codec`，且最多两次请求。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 接口实测 | PASS | 第 6 集 `codec_type=3` 返回 5 档 `bytevc1`：1080P/720P/576P/480P/360P；`codec_type=4` 与 `0+force_codec=h264` 均仍为 `bytevc2` |
| S621 第 6 集首帧（修复构建） | PASS | 同一提交 `b71f76a` 的 Release（版本名 `1.1.16`）覆盖安装后从第 5 集按 `↓` 进入第 6 集，`Playback selected: 1080P/bytevc1/1920x1080`，`hvc1/1920x1080 supported=true`，`Playback first frame episode=6 ... elapsedMs=264` |
| 画面确认（修复构建） | PASS | 第 6 集截图显示正常剧集画面与字幕，不再出现 `source-unavailable` 错误页 |
| 播放稳定性 | PASS | 第 5→6 集切换后无 `FATAL EXCEPTION` / `ANR` / `Playback failure` |
| 单元回归 | PASS | `MultiVideoModelRotationTest` 覆盖 `3` 成功、`3` 失败后 `1` 成功，以及保留原 URL 其他参数 |
| 完整门禁 | PASS | `:app:testDebugUnitTest :core:test :app:assembleRelease :app:bundleRelease :app:lintVitalRelease` 通过；282 项测试、0 失败、0 错误、10 跳过 |

限制：S621 输入均为 ADB 注入，不是物理遥控器；实机证据来自版本名 `1.1.16` 的同一修复构建，`1.1.17` 只完成覆盖安装，用户要求发布前不再实机复测。本轮只验证第 6 集及紧随切集，未遍历全部仅返回 `bytevc2` 的剧集，也未验证其他 TV 型号的 HEVC 能力。

## 2026-11-22 v1.1.18 弹幕后续分页游标保留（Release 实机）

发布版本为 `1.1.18 / 10118`。验证分支为 `codex/danmaku-continuous-v118`，基于 `v1.1.17 / 671f0a3` 的最新发布线修复，保留此前的播放器主线程状态快照、请求重试和自动连播修复。

根因：`DanmakuFetchPlan.next()` 虽把服务端 `common_list_info.cursor` 放入 `Advance.Request`，但实际工作线程只消费 `waitMs`；下一轮调用 `request()` 时仍固定得到空 cursor。后续分页因此不能继承服务端列表游标，可能重复首页或提前结束，去重后表现为“开头有弹幕，后续没有”。修复后在拉取状态机内持久化 cursor，`request()` 每轮返回当前时间窗和服务端游标；新增断言直接覆盖下一轮的 `request()`，不只检查未被工作线程消费的 `Advance.Request`。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 后续请求游标回归 | PASS | `DanmakuFetchPlanTest` 断言连续两页之后的 `plan.request()` 分别保留 `page-1` 和 `page-2`；现有 120 秒续页、时间提示停滞和明确终页测试继续通过 |
| S621 后续分页 | PASS | Release 实机《夜晚的答案》自动连播至第 3 集，日志显示 `0 / 30 / 60 / 90 / 120 / 150 / 180s` 窗口依次获取，后续响应 `cursor=true more=true`；180 秒窗口取得 6 条新弹幕并继续到 210 秒 |
| S621 可见真实弹幕 | PASS | 同版本《夜晚的答案》连续自然播放约 1 分钟、3 分钟及后续多次采样可见“这俩太有意思了”“这不火上浇油吗”“有原则是对的”“人穷志不穷”等真实滚动弹幕；未循环重放旧评论或生成虚假弹幕 |
| 完整干净门禁 | PASS | `clean :core:test :app:testDebugUnitTest :app:assembleRelease :app:bundleRelease :app:lintVitalRelease --no-build-cache` 通过；282 项测试、0 失败、0 错误、10 跳过（显式联网探针） |
| 签名与产物 | PASS | APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`；APK SHA-256 `C29689DFD97E03BE36CFDAB0FC372BC8DA255A807018FE2F39964A032A7B0D79`；AAB SHA-256 `6154B283A2B1DCA2EE2314051F125DD1FE069598AB5ED56A3A591A084B1677FF` |
| 覆盖安装 | PASS | S621 覆盖安装 Release `1.1.18 / 10118` 成功，应用数据与登录态保留；发布后使用同一 APK 复核安装和播放 |

限制：S621 输入均为 ADB 注入，不是物理遥控器；验证是自然连续播放和多次采样，不是每一帧都有弹幕。稀疏窗口可能没有真实评论，单张无弹幕截图不能证明拉取失败；数小时播放、全部剧集及其他 TV 型号仍未验证。

## 2026-11-23 v1.1.19 播放空响应恢复（Release 实机）

发布版本为 `1.1.19 / 10119`。验证分支为 `codex/playback-empty-response`，基于 `main@e311a76` 创建；S621 覆盖安装同签名 Release，应用数据与登录态保留。

根因：S621 播放《红兜落处是良人》第 4 集（videoId `7704127035085425726`）时显示 `source-unavailable`。该集在旧 `video_tab` 与 `multi_video_model/player/v1` 两条 App 通道均返回 HTTP 200 且正文 0 字节，官网完整 H264 兜底返回 403，并非网络超时或解码失败。与上游 N3urda `ef328f3a`（0.16.14）做同请求 A/B 后，差异收敛到 v5 Medusa 第 21 字段：旧值 `377` 返回空正文，`312` 恢复模型；同时当前 App 已使用 `7.4.5.32` profile 和 `POST /novel/player/multi_video_model/preload/v1`（`dr_scene=preload`、`device_level=2`）。

修复：

- v5 签名第 21 字段由硬编码 `377` 改为 `V5Constants.field21 = 312`，并增加回归断言。
- `mobile-v5` 主请求改为 `preload/v1`（gzip 正文、`x-ss-stub`、v5 三头）；空正文时用同一设备身份请求 `video_tab`，签名覆盖空字节的 MD5（`MD5("")`），移除 `x-ss-stub`、`Content-Type`、`Content-Encoding`，且不携带 Cookie。
- 模型仅含 `bytevc2` 时改用 App 自带 `fallback_api`，依次尝试 `codec_type=1`、`3`，不依赖官网播放器。
- 默认通道顺序改为 `mobile-v5`、`multi-video-model`、`app-api`、`web-fallback`、`public-mp4`。
- 新增 `MobilePlaybackStreamSourceTest`（空响应回退、ByteVC2 兼容、默认顺序）和显式联网探针 `PlaybackRecoveryLiveProbeTest`（默认跳过，`HONGGUOTV_LIVE_PROBE=1` 启用）。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 同请求 A/B | PASS | 第 21 字段 `377`：HTTP 200 + 0 字节；`312`：恢复完整模型。 |
| 核心联网探针 | PASS | `RECOVERY episode=7704127035085425726 quality=1080P codec=bytevc1 1920x1080 key=16`；媒体 `HTTP 206 bytes=131072`。 |
| S621 第 4 集与连播 | PASS | 最终 Release 从“接着看”第 4 集 `01:00` 起播，`Playback selected: 1080P/bytevc1/1920x1080/587121bps`，首帧 `elapsedMs=2745`；随后自动连播第 5 集（首帧 1233 ms）和第 6 集（预热首帧 278 ms），未出现 `source-unavailable` 或 `Playback failure`。 |
| 画面确认 | PASS | 播放截图显示正常剧集画面与字幕；`screencap` 不能替代投影物理画面的人工确认。 |
| 完整干净门禁 | PASS | `clean :core:test :app:testDebugUnitTest :app:assembleRelease :app:bundleRelease :app:lintVitalRelease --no-build-cache` 通过；287 项测试、0 失败、0 错误、11 跳过（显式联网探针）。 |
| 签名与产物 | PASS | APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`；APK SHA-256 `D4A06757B24FF8D3CBC14505288E7A5A8A05F8A6A8D4C7EE71B84E7D0B7914A8`；AAB SHA-256 `123B27A3D13E74A778A3C91D6ADD90223E70EDEE6ABEC8D84AA7B6C68E8E5213`。 |
| 覆盖安装 | PASS | S621 覆盖安装最终 Release `1.1.19 / 10119` 成功，应用数据与登录态保留。 |

限制：S621 输入均为 ADB 注入，不是物理遥控器；本轮只验证该剧第 4–6 集的起播与自动连播，未遍历全部空正文剧集、数小时连续播放及其他 TV 型号。实机过程中曾出现一次 `进度上传失败：云端观看历史写入失败：账号接口不可用（错误码 100）`，与片源恢复无直接关系，未纳入本次播放验收；账号与云端历史链路仍待单独排查。

## 2026-11-24 v1.1.20 长剧集详情页与 1080P 播放平滑度（Release 实机）

发布版本为 `1.1.20 / 10120`。验证分支为 `codex/detail-section-overflow`，基于 `v1.1.19 / 6400c18`；S621 覆盖安装同签名 Release，应用数据与登录态保留。

根因有两层：

- 详情页分组按钮原先直接放在水平 `LinearLayout`。331 集剧集有 17 个分组，最后一个可见按钮被压缩成很窄的宽度，文字换行后把分组行撑到约 385px 高，下面因此出现大面积空白。
- 播放器使用 `TextureView` 时，1080P 每一帧都要先复制到 GPU，再由应用 UI 合成。S621 能硬解 1080P HEVC，但这条复制路径会错过 30fps 的帧截止时间。同机 A/B 中 `TextureView` 的帧间隔为 `p50=32.7ms / p90=46.6ms / p99=61.9ms`，126 个间隔有 24 个超过 40ms；`SurfaceView` 直接交给 Hardware Composer，结果为 `p50=33.33ms / p90=33.33ms / p99=33.43ms`，126 个间隔没有一个超过 40ms。

修复：

- 分组按钮放入水平 `HorizontalScrollView`，保持每个按钮的自然宽度；选中分组时自动滚动到可见位置，不再挤压文字或撑高整行。
- 播放视图改回 `SurfaceView`，让 1080P 视频使用独立 Hardware Composer 视频层，避免每帧 GPU 复制。播放器在生命周期变化时释放并重建唯一的视频 Surface，继续满足 S621 的两层 HWC 上限。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 331 集详情页 | PASS | 《人间忽又逢春》显示全 331 集，17 个分组横向平铺；分组行高度正常，下方集数网格紧接显示，不再出现用户截图中的大面积空白 |
| 1080P/30fps 帧节奏 | PASS | 《人间忽又逢春》第 2 集 `hvc1/1920x1080@30fps`，连续采样 127 帧：`p50=33.33ms`、`p90=33.33ms`、`p99=33.43ms`，`>40ms=0` |
| HWC 合成路径 | PASS | `dumpsys SurfaceFlinger` 的活动 HWC 层数为 2：视频层 `SurfaceView ... Comp Type=Device`、Buffer `YCRCB_420_SP`，应用 UI 层为 `Client` |
| 1080P/25fps 显示匹配 | PASS | 《少夫人来自东北3》第 49 集 `1080x1920@25fps`，日志 `Display mode 50.0Hz`；首帧 `elapsedMs=1015`，视频层仍为 HWC `Device` |
| 25fps 帧节奏与连播 | PASS | 连续采样 127 帧：`p50=40ms`、`p90=40ms`、`p99=56.67ms`；除自动切集边界 2 个间隔外均为 40ms，无 `Dropped video frames` 或音频 underrun；第 50 集预热首帧 `elapsedMs=197` |
| 菜单叠加 | PASS | 播放中打开 MENU 选集侧栏，视频在侧栏后持续出画；HWC 仍为视频层 `Device` + UI 层 `Client`，未出现 `hwc overlay number exceed limit` |
| 后台恢复 | PASS | 播放中按 HOME，5 秒后重新进入；第 10 秒截图正常显示视频与弹幕，HWC 恢复为 2 层且视频层为 `Device`，无黑屏或仅声音 |
| 手动切集 | PASS | 播放中按 `↓` 切换下一集，首帧 `elapsedMs=311`，缓冲 `stalledMs=240`；画面、字幕与弹幕正常 |
| 完整干净门禁 | PASS | `clean :core:test :app:testDebugUnitTest :app:assembleRelease :app:bundleRelease :app:lintVitalRelease --no-build-cache` 通过；287 项测试、0 失败、0 错误、11 跳过（显式联网探针） |
| 签名与产物 | PASS | APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`；APK SHA-256 `53D8EC83DB4F1ED207B4E6D8DE2F66559C291D97D33891215D51413E3F1A8660`；AAB SHA-256 `053DA936F439ACEFAB7394198195C7C8F7E4431D8E24DDC092BE7648BF2C4D41` |
| 覆盖安装 | PASS | S621 从 `1.1.19 / 10119` 覆盖安装 `1.1.20 / 10120` 成功，应用数据与登录态保留 |

限制：S621 输入均为 ADB 注入，不是物理遥控器；截图和 SurfaceFlinger 不能替代投影幕布的人工观察。本轮验证了 30fps/60Hz、25fps/50Hz、菜单、后台恢复、手动切集和自动连播，但未覆盖数小时连续播放、全部 331 集、弱网抖动及其他 TV 芯片/固件。其他设备若仍出现卡顿，应优先核对 `Dropped video frames`、`Frame offset`、`Playback buffering`、`VideoDataSource slow read` 和 HWC 视频层是否仍为 `Device`。

## 2026-11-24 推荐返回当前预览、首尾续页与播放侧栏简介（Debug 实机）

验证分支为 `codex/player-synopsis`，S621 覆盖安装同签名 Debug 包，应用数据与登录态保留；设备输入均为 ADB 注入，不是物理遥控器。推荐预览按 OK 进入正常播放器后不再丢失当前批次；BACK 恢复同一视频的预览界面与播放位置。预览在批次首条继续按 `↑`、或在末条继续按 `↓` 时，会请求下一页并自动切到新批次。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 正式播放返回当前预览 | PASS | 预览《拐个新郎回老街》按 OK 进入第 1 集，播放条显示 `00:53`；BACK 两次后回到同名预览，顶部标签和底部片名/简介恢复，画面继续推进，未重新取流或回到批次首条 |
| 顶部边界续页 | PASS | 首批 8 条，起点《阳谋正道：开局入宫，从内廷开始颠覆王朝》时按 `↑`，自动加载下一页并切到新批次首条《拐个新郎回老街》 |
| 底部边界续页 | PASS | 同批翻到第 8 条《丈母娘百万招婿，我的冰山老婆》后按 `↓`，自动加载下一页并切到《星落清黎时》；日志首帧 `preloaded=true`、`elapsedMs=516`，未停在“已经是最后一条推荐” |
| 续页失败可重试 | PASS（代码） | 下一页请求仅对 `NoNewRecommendationsException` 标记批次耗尽；普通网络异常保留 `hasMore` 并提示稍后重试，不再永久关闭续页 |
| 播放侧栏简介 | PASS | 同分支前一提交已实机确认：播放侧栏头部显示当前剧集 3 行简介，技术参数行移除；分辨率上限、倍速仍在“播放设置”页 |
| 编译与单测 | PASS | `:core:test :app:testDebugUnitTest :app:assembleDebug` 通过 |

限制：S621 输入均为 ADB 注入，不是物理遥控器；本轮只验证两个推荐批次与一次返回链路，未覆盖弱网续页失败、数小时连续滑动、全部账号推荐池及其他 TV 型号。未运行 Release 构建和 `lintVitalRelease`。

## 2026-11-24 官方图标与 TV 横幅（Debug 实机）

验证分支为 `codex/player-synopsis`；S621 覆盖安装同签名 Debug 包，应用数据与登录态保留；设备输入为 ADB 注入。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 主页品牌图标 | PASS | 顶部左侧由旧透明标替换为官方橙绿渐变圆角图标，24dp 显示清晰，无拉伸或白边 |
| 系统桌面横幅 | PASS | 桌面长方形卡片显示官方横向标识，副标题已移除；标识完整无裁切，左右留白均衡 |
| 启动图标资源 | PASS | `mipmap-mdpi` 至 `mipmap-xxxhdpi` 五档图标与 `drawable-xhdpi/tv_banner.png` 已替换；旧 `app_logo_transparent.xml` 删除，代码无残留引用 |
| 编译与单测 | PASS | `:core:test :app:testDebugUnitTest :app:assembleDebug` 通过 |

限制：仅验证 S621 及其当前桌面；未覆盖其他 TV 启动器、桌面图标缓存异常、Release 构建和 `lintVitalRelease`。

## 2026-11-24 v1.1.21 推荐预览返回、侧栏简介与官方横幅（Release 实机）

发布版本为 `1.1.21 / 10121`。验证分支为 `codex/player-synopsis`，基于 `v1.1.20 / 2804ffd`；S621 从 `1.1.20 / 10120` 覆盖安装同签名 Release，应用数据与登录态保留。设备输入均为 ADB 注入，不是物理遥控器。

本版汇总三类改动：推荐预览按 OK 交给正常播放器后，BACK 可回到当前视频的预览；预览在推荐批次首尾继续按 `↑` / `↓` 会自动续页；播放器侧栏头部显示剧集简介；应用图标与 TV 横幅改为官方素材，横幅为无副标题的横向标识。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 推荐预览返回 | PASS | Release《明末：我以毒士为子入残局》预览按 OK 进入正式播放，两次 BACK 后回到同名预览，顶部标签与底部片名/简介恢复；日志首帧 `episode=2 preloaded=false reused=false elapsedMs=5420`，未重新取流 |
| 侧栏简介与分组 | PASS | Release 正常播放器按 MENU 打开侧栏，头部显示 3 行简介；分组标签横向平铺（`1-60`、`61-120` … `421-…`），不再压缩换行 |
| 桌面长方形横幅 | PASS | S621 桌面卡片显示官方横向标识，副标题已移除；标识完整无裁切，左右留白均衡 |
| HWC 视频层 | PASS | `dumpsys SurfaceFlinger` 显示 `SurfaceView[...] (BLAST)` 为 `Comp Type=Device`，Buffer `YCRCB_420_SP`、`640x360`；首帧与自动连播日志正常 |
| 截图限制 | NOTE | S621 的 `screencap` / `screenrecord` 不包含 HWC `SurfaceView` 视频层；同机 `1.1.20` Release A/B 截图同样为黑帧，不能据此判断播放黑屏 |
| 稳定性 | PASS | 预览、正式播放、侧栏和返回链路无 `FATAL EXCEPTION` / `ANR` |
| 完整干净门禁 | PASS | `clean :core:test :app:testDebugUnitTest :app:assembleRelease :app:bundleRelease :app:lintVitalRelease --no-build-cache` 通过；287 项测试、0 失败、0 错误、11 跳过 |
| 签名与产物 | PASS | APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`；APK SHA-256 `5997816B69CA872E747E603FE48077A162470CC157C96347166B1D8C8D9AB2CA`；AAB SHA-256 `E1FE5F7EC3630119B44C52DAAF7925AE1E1E1D9F0026E3A153AF59373B7C9121` |
| 覆盖安装 | PASS | S621 从 `1.1.20 / 10120` 覆盖安装 `1.1.21 / 10121` 成功，应用数据与登录态保留 |

限制：S621 输入均为 ADB 注入；Release 只验证推荐预览返回、侧栏简介/分组、桌面横幅和稳定性，首尾自动续页的完整翻页证据来自同分支 Debug 实机（见上一节），未在 Release 重跑长列表；未覆盖数小时连续播放、弱网、其他 TV 型号。S621 截图不包含 HWC 视频层，视频出画由首帧日志、SurfaceFlinger 硬件层和自动连播状态共同确认，未用截图宣称视频画面通过。

## 2026-11-24 v1.1.22 S621 低清与兜底片源黑屏（Debug 实机）

根因是 S621 的低清网页兜底流仍进入 `SurfaceView` 的 HWC 路径；解码器和首帧状态正常，但视频输出为纯黑。修复按设备与已打开片源的真实参数选择视频视图：S621 的网页兜底流及面积不超过 `640×360` 的低清流使用 `TextureView`；高清流及其他设备仍使用 `SurfaceView`。换档只替换视频视图，保留播放器的弹幕、海报、进度和选集层。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 修复前基线 | FAIL | `1.1.21 / 10121` 的推荐页仅导航和片名可见，视频区域纯黑 |
| 低清网页兜底 | PASS | 《明末：我以毒士为子入残局》第 2 集选择 `360P/640x360`，日志为 `Playback surface: TEXTURE_VIEW ... fallback=true`；ADB 截图显示真实剧集画面与字幕 |
| 侧栏、恢复与切集 | PASS | MENU 侧栏后方持续出画；HOME 后恢复仍显示视频；下键切到第 3 集正常出画，无 `FATAL EXCEPTION`、`ANR` 或播放器线程错误 |
| 高清路径 | PENDING | 继续验证 S621 高清片源仍为 `SURFACE_VIEW`，不回归为全量 `TextureView` |
| 编译与单测 | PASS | `:app:testDebugUnitTest :app:assembleDebug` 通过；新增 S621 低清/兜底和其他机型路由测试 |

限制：设备输入均为 ADB 注入，不是物理遥控器。低清 `TextureView` 可进入系统截图，因此本节截图能直接证明视频出画；高清 `SurfaceView` 黑截图仍不能单独作为黑屏证据。正式包的完整门禁、签名、安装与最终回归结果将在发布前补记。

## 2026-11-24 签名片源空响应与网页 403 回退

《大明：我真不是万寿帝君》第 17 集在 `1.1.22` 上稳定复现：签名播放通道刷新身份后仍返回空响应，受保护网页完整片源返回 HTTP 403，最终错误地被标记为不可重试。修复后，签名通道重试耗尽才尝试公开 MP4；该来源会先读取 MP4 时长并拒绝已知试看片段，且其失败不会覆盖签名通道的可重试错误。正常签名档位仍优先，不会被低清公开地址替代。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 失败基线 | FAIL | `1.1.22` 第 17 集两条签名通道连续空响应、网页 HTTP 403，界面显示停止自动重试 |
| 完整公开片源回退 | PASS（单测） | 签名重试耗尽后仅调用一次公开来源，返回 `isFallback=true` 的完整集地址；正常高清档位与预加载路径不变 |
| 试看片段保护 | PASS（单测） | 公开来源拒绝试看后，不把它作为可播放档位，也不覆盖签名通道的错误分类 |
| 原集恢复 | PASS | 同机修复版第 17 集 `7696061484610096190` 取得 `bytevc1/1920x1080` 正式片源，首帧 `elapsedMs=2566`，网页 403 未阻断正式片源 |
| 核心回归与 Debug 构建 | PASS | `:core:test :app:assembleDebug` 通过 |

限制：设备输入均为 ADB 注入，不是物理遥控器；本轮公开完整 MP4 的实际回退路径由单测覆盖，原集后来恢复了正式 1080P，未伪称实机命中公开回退。上游空响应与网页 403 仍可能发生。

## 2026-11-25 V5 设备信封与 S621 黑屏修复（Debug 实机）

验证分支为 `codex/source-unavailable-1125`，基于 `v1.1.23 / 95cb473`。S621 覆盖安装同签名 Debug `1.1.23 / 10123`，应用数据与登录态保留；设备输入均为 ADB 注入，不是物理遥控器。

根因有两层：

- 《抱歉，又夺魁了》第 4 集 `7703467407741832216` 的 `mobile-v5`、`multi-video-model`、`app-api` 均返回 HTTP 200 + 0 字节，网页完整片源 HTTP 403，公开 MP4 HTTP 404。客户端因此显示 `source-unavailable`，并非 ExoPlayer 等待超时。
- 上游 0.16.15 / PR #122 的受控 A/B 表明，Medusa V5 的设备信封只有 14 个字段时会被服务端静默丢弃。补齐到字段 38 的 36 个设备字段、进程令牌、计数器块和 flags 后，同一 `7.4.5.32 / 74532` 请求恢复返回模型。本仓库只移植该签名修复，不引入账号设备替换或原生 SDK。
- 片源恢复后发现 S621 的 `SurfaceView` HWC 路径持续报 `hwc overlay number exceed limit`，解码器和首帧日志正常但用户只听到声音。S621 改为一律使用 `TextureView` 后画面可见；1080P/30fps 的 30 秒 `gfxinfo` 为 906 帧、13 帧 janky（1.43%）、p90 9ms。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 失败基线 | FAIL | `1.1.23` 在 S621 点“立即重试”仍约 5 秒进入 `source-unavailable`；日志无 `Playback ladder`，确认失败发生在取流阶段 |
| 上游逐通道复现 | FAIL | 修复前同一集 `mobile-v5` / `multi-video-model` / `app-api` 为 `HTTP 200 / 0B`，网页 403，公开 MP4 404；相邻集同时为空 |
| 签名信封回归 | PASS（单测） | `SignerV5EnvelopeTest` 使用上游 PR #122 的合成 wire fixture，逐字节校验最终 URL、headers、body 和 `x-medusa` |
| 目标集取流 | PASS | 修复后第 4 集返回 `1080P/720P/576P/480P/360P` 五档 `h265`；首段媒体 `HTTP 206`、`131072` 字节 |
| 目标集首帧 | PASS | S621 最终 Debug 包切换第 4 集：`Playback selected: 1080P/h265/1920x1080`，`Playback first frame episode=4 ... elapsedMs=1700`，无 `source-unavailable` |
| 黑屏对照 | FAIL → PASS | HWC `SurfaceView` 截图/实拍仅字幕与弹幕，系统日志持续 `hwc overlay number exceed limit`；改用 `TextureView` 后 1080P/30fps 截图显示真实剧集画面和字幕 |
| 帧节奏 | PASS | 1080P/30fps `TextureView` 连续 30 秒：906 帧、13 帧 janky（1.43%）、p50 5ms、p90 9ms、p99 16ms、Missed Vsync 0 |
| 编译与单测 | PASS | `:core:test :app:testDebugUnitTest :app:assembleDebug` 通过 |

限制：本轮只安装 Debug 包，未生成或发布 Release，未运行 `lintVitalRelease`。ADB 输入、截图和 `gfxinfo` 仍不能替代投影幕布的人工长时间观察；未覆盖数小时连播、弱网、其他 TV 型号。网页完整片源对本集仍返回 403，但签名通道已恢复，不影响播放。

## 2026-11-26 播放取流超时优化（单测，未实机）

对照上游桌面客户端 `yangbin1322/hongguo-player v1.2.32` 的网络层（Go 二进制静态反汇编，非运行时抓包）：其 `video_tab` 读取为 250ms 错峰的多路竞速、首个可用结果即取消其余；主机健康记忆 600s、失败拉黑 120s；注册走 `log.snssdk.com` 等多主机；前台取源总预算 25s。本仓库此前为严格串行：ladder 10s 预算之外，每档 MP4 header 探测另有 12s/档且无总上限。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| tab GET 延迟对冲 | PASS（单测） | `HedgedCallTest`：首路 1.2s 内成功只发 1 个请求；首路挂起则 1.2s 后放第二路并取消首路；首路空响应不算赢；全部空返回 null；全部失败抛最后错误；预算耗尽立即停止 |
| 现有 mobile-v5 行为不变 | PASS（单测） | `MobilePlaybackStreamSourceTest` 原断言“POST 空 → GET 主机 b 成功恰 2 个请求”仍通过，健康路径请求数不变 |
| MP4 header 并行探测 | PASS（单测） | `TierProbeTest`：两档各 300ms 的探测总耗时 < 550ms（串行为 600ms）；单档失败不遮蔽其它档；取消会中断整个选择 |
| 切集总预算 | PASS（单测） | `openStream` 现由 `PlaybackBudget.run` 包住：前台 18s、预取 10s；`RemoteVideo.range` 取 `min(媒体预算, 剩余播放预算)`，ladder 与 header 共享一个截止时间 |
| 设备注册主机轮换 | PASS（单测） | `DeviceRegister` 由单主机改为 `log5-applog-lf.fqnovel.com → log.snssdk.com → is.snssdk.com`；超时换下一家，服务端明确拒绝（`device_id=0`）则直接返回不重试 |
| 回归 | PASS | `:core:test` 271/271、`:app:testDebugUnitTest` 30/30、`:app:lintVitalRelease`、`:app:compileReleaseKotlin` 通过 |

限制：本轮未做 S621 实机验证，未测弱网/长时间连播；`assembleRelease` 因验证 worktree 无 `.keys/` 签名材料未运行。对冲在首路健康时零额外请求，但首路慢于 1.2s 时会多发 1–2 个 GET，对每身份请求配额的影响需实机观察。

## 2026-11-26 v1.1.24 S621 投影仪实机冒烟（Release 签名包）

`v1.1.24 / 10124`（PR #29 合并后首个版本号）覆盖安装 JMGO S621，同签名覆盖、登录态与观看记录保留。设备输入均为 ADB 注入，不是物理遥控器。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 签名与版本 | PASS | `aapt2` 读取 `versionCode=10124 / versionName=1.1.24`；`apksigner` 显示 v2 签名、证书 SHA-256 `403BDDBE...13A5`，与已发布 `v1.1.23` 完全一致，`install -r` 返回 Success |
| 完整门禁 | PASS | `:core:test`、`:app:testDebugUnitTest`、`:app:lintVitalRelease`、`:app:assembleRelease` 一次通过 |
| 冷启动与首页 | PASS | `Home displayed cached=true elapsedMs=823`；截图显示导航栏、`接着看` / `短剧` 货架与封面正常，无 FATAL EXCEPTION、ANR |
| 首集起播 | PASS | 第 1 集取到 `720P/bytevc1/1280x720`，`Playback first frame episode=1 elapsedMs=4255`；截图确认剧集画面与字幕出画 |
| 并行档位探测生效 | PASS | 日志 `Playback trying` 顺序交错（如 `720P → 540P → 480P → 360P`）而非串行，说明 PR #29 的多档并行探测在实机路径上真实生效 |
| 预取与切集 | PASS | 第 2 集命中预取复用，`first frame episode=2 preloaded=true reused=true elapsedMs=213`；第 4 集重新取流 `1080P/1920x1080`，`first frame episode=4 elapsedMs=2178`，截图确认 1080P 画面 |
| 弹幕分页 | PASS | `Danmaku window=0s ... cursor=true more=true` 随播放推进到 `window=120s items=1 next=240s` |
| 异常扫描 | PASS | 全量 logcat 无 `FATAL EXCEPTION`、`ANR in`、`source-unavailable`、`ExoPlaybackException`、`hwc overlay number exceed limit` |

限制：设备输入与截图均来自 ADB 注入，不能替代投影幕布上的人工长时间观察；未覆盖弱网、长时间连播、数小时播放和其他 TV 型号；对冲在首路健康时零额外请求，慢于 1.2s 时会多发 1–2 个 GET，对每身份请求配额的长期影响未实测。

## 2026-11-27 上游桌面端 v1.2.33 逆向对照、详情接口迁移与备用设备（Debug 实机）

验证分支为 `codex/playback-timeout-rea`，基于 `v1.1.24 / 3eb30fa`。S621 覆盖安装同签名 Debug 包（`versionName 1.1.24`，Debug 签名与 Release 一致），应用数据与登录态保留；设备输入均为 ADB 注入，不是物理遥控器。

逆向对象为 `yangbin1322/hongguo-player` v1.2.33 的 Windows 发布产物（SHA-256 与 Release digest 一致）。该仓库不含源码；用静态解析恢复 Go pclntab 的 22,659 个函数名后定向反汇编，未执行二进制。观察到上游 `videoTabModel` 只用 `sinfonlineb`/`sinfonlinec` 两个 tab 主机、`SpareDevice` 备用设备池、`tabDeviceErr` 对 `110001` 的设备级归因，以及 `SeriesDetails` 走 App API `/novel/player/multi_video_detail/preload/v1`。

实机首先暴露了一个比取流超时更靠前的阻塞点：网站 `/detail` 页不再暴露数字 `vid`，只返回前 5 集的 `v1_` 令牌，`detail()` 抛“分集数据异常”，任何剧都无法进入播放。按上游做法把详情改为 App API 优先（实测返回全部 785 集）后播放恢复。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 修复前基线 | FAIL | `1.1.24` 两部不同剧进入详情均显示“暂时无法加载 · 分集数据异常”；网站 `/detail` 实测 `vid_list` 为 5 个 `v1_*` 令牌 |
| App 详情接口 | PASS | JVM live probe 请求 `/novel/player/multi_video_detail/preload/v1` 返回 HTTP 200，`video_list` 785 项，首集 `7697465535398677529` |
| 详情页与首帧 | PASS | S621 “接着看”进入第 4 集，`Playback first frame episode=4 preloaded=false elapsedMs=3579`，1080P HEVC 出画，截图确认画面与字幕 |
| 切集与预取 | PASS | 下键切到第 6 集 `preloaded=true reused=true elapsedMs=402`；后台 `Prepared episode 8 quality=1080P progress=2/20` |
| 备用设备路径 | PASS（单测） | `MobilePlaybackStreamSourceTest.emptyMainTabAnswersAreRetriedOnASpareIdentity`：主身份 tab 全空后用预注册备用身份取回模型 |
| tab 主机顺序 | PASS（单测） | `videoTab` 对冲顺序为 `sinfonlineb → sinfonlinec`，健康路径仍为 1 个请求 |
| 回归 | PASS | `:core:test`（272 项）与 `:app:testDebugUnitTest` 通过；`Ep46DiagTest` 首轮因搜索临时为空失败，重跑通过 |

限制：设备输入与截图均来自 ADB 注入，不能替代投影幕布上的人工长时间观察；未覆盖弱网、备用设备在真实风控下的命中、数小时连播和其他 TV 型号。上游为 Go + WebView2 桌面应用，可迁移的是网络层策略，媒体解码路径不同。

## 2026-11-27 v1.1.25 S621 投影仪实机冒烟（Release 签名包）

`v1.1.25 / 10125` 覆盖安装 JMGO S621，同签名覆盖、登录态与观看记录保留。设备输入均为 ADB 注入，不是物理遥控器。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 签名与版本 | PASS | `apksigner` 证书 SHA-256 `403BDDBE...13A5`，与已发布版本一致；`aapt2` 读取 `versionCode=10125 / versionName=1.1.25`；`install -r` 返回 Success |
| 完整门禁 | PASS | `:core:test`（272 项）、`:app:testDebugUnitTest`、`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` 一次通过 |
| 冷启动与首页 | PASS | `Home displayed cached=true elapsedMs=665`，无 FATAL EXCEPTION、ANR |
| 详情与首帧 | PASS | “接着看”进入第 9 集，`Playback first frame episode=9 preloaded=false elapsedMs=3363`，`1080P/bytevc1/1920x1080`，截图确认画面 |
| 预取 | PASS | `Prepared episode 10 quality=1080P progress=1/20` |
| 异常扫描 | PASS | 全量 logcat 无 `FATAL EXCEPTION`、`ANR in`、`source-unavailable`、`ExoPlaybackException` |

产物：APK SHA-256 `6D1033C6EF095D1B9A7EBFCFBFFEE1FB93D307B7BC2F8084564779D9F86E34F9`；AAB SHA-256 `4C010F0A24C84AD644227DD94BF33BCE2E1BBC7FB0FC01468CC26F9887B80123`。

限制：设备输入与截图均来自 ADB 注入，不能替代投影幕布上的人工长时间观察；未覆盖弱网、备用设备在真实风控下的命中、数小时连播和其他 TV 型号。

## 2026-11-27 播放超时无感重试（Debug 实机）

验证分支为 `codex/playback-silent-timeout-retry`，基于 `v1.1.25 / 80bb3b8`。S621 覆盖安装同签名 Debug `1.1.25 / 10125`，应用数据与观看进度保留；设备输入均为 ADB 注入，不是物理遥控器。

根因：S621 的 `c2.mtk.hevc.decoder` 在 1080P HEVC 中途偶发 `previous call to queue exceeded timeout`，Media3 随后报 `ERROR_CODE_DECODING_FAILED`。旧逻辑先显示完整错误面板，再依赖恢复倒计时；单档 1080P 时也无法自动降档。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 旧版失败基线 | FAIL | 用户实拍 `1.1.25` 显示“电视无法解码当前视频”及 `恢复 0/3 · exo=ERROR_CODE_DECODING_FAILED` |
| 错误分类 | PASS（单测） | 网络超时、Media3 timeout、解码器错误均归类为瞬时恢复；容器损坏与无可用档位保持确定性失败 |
| 无感重建 | PASS（实机） | `19:41:34.580` MTK 解码器 `queue exceeded timeout`，`19:41:35.522` 记录 `Silent playback recovery scheduled (attempt 1/3)`，`19:41:36.546` 在 `57501ms` 原地重建播放器并继续出画；未进入错误面板 |
| 恢复后 HUD | PASS（实机） | 修复静默恢复把进度条设为 `GONE` 后未恢复的问题；播放器回到 `READY` 或重新打开 HUD 时恢复进度条，S621 截图确认 `00:25` / `-00:34` 与进度轨道正常显示 |
| 自动降档决策 | PASS（单测） | 1080P → 720P、720P → 480P；不修改用户保存的清晰度设置。本轮 1080P 首次重建已恢复，未在实机命中降档分支 |
| 回归与 Debug 构建 | PASS | `:app:testDebugUnitTest`（32 项）与 `:app:assembleDebug` 通过 |

限制：本轮只安装 Debug 包，未生成 Release；自动降档和连续 3 次恢复耗尽后的兜底只由单测覆盖。设备输入和截图来自 ADB 注入，未覆盖数小时连播、弱网、其他 TV 型号。

## 2026-11-27 弹幕空页恢复（Debug 实机）

用户反馈播放中的弹幕消失。排查确认不是弹幕层被关闭：`1.1.25` 实机日志显示，当前集请求 HTTP 成功后返回 `items=0 next=60s more=false`，旧逻辑立即把该集判定为已到片尾，后续不再请求。

同一集 60 秒窗口的 JVM 签名探测出现完全相同的空页：解析结果为 `items=0 total=0 more=false`；紧接着对同一地址重新签名请求，返回了真实弹幕。服务端的 `common_list_info.cursor` 仍包含 `danmaku_window_count`（如 `0:1`、`30000:9`），说明“本页空”是瞬时响应，而不是该集没有评论。

修复为：

- `DanmakuPage` 同时保留 `total` 和服务端 cursor 中当前窗口的 `danmaku_window_count`。
- 当本页为空但服务端声明该窗口有评论时，不推进时间游标，原地重试同一窗口 3 次（1/2/4 秒退避）；成功拿到数据后恢复正常分页。
- 增加空页判定和 cursor 计数解析单测，保留真正无评论时的终页行为。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 瞬时空页复现 | PASS（接口） | 当前集 60 秒窗口首次请求 `items=0 total=0 more=false`；立即重试收到真实评论，证明旧逻辑会提前结束 |
| 空页重试判定 | PASS（单测） | `total=0` 但 cursor 的当前窗口计数大于 0 时判定为可重试；无 cursor、无计数时保持终页 |
| S621 真实弹幕 | PASS（实机） | 覆盖安装最新 Debug 后，日志出现 `Danmaku window=0s items=35 next=30s cursor=true more=true duration=123s`，后续窗口继续取到 19、24 条；截图可见多条滚动弹幕 |
| 回归与 Debug 构建 | PASS | `:core:test` 相关测试、`:app:testDebugUnitTest`、`:app:assembleDebug` 通过 |

限制：空页重试的实机分支受服务端瞬时响应影响，当前实机样本主要证明正常分页和可见弹幕；1/2/4 秒重试循环由代码与单测覆盖。设备输入为 ADB 注入，未覆盖数小时连播、弱网及其他 TV 型号。

## 2026-11-27 v1.1.26 无感恢复正式发布（Release 实机）

版本为 `1.1.26 / 10126`，基于任务分支 `codex/playback-silent-timeout-retry` 的发布构建；本轮未合并 `main`。正式包使用原有签名，覆盖安装到 JMGO S621，应用数据与观看记录保留。

本次发布包含：

- 瞬时播放超时、网络错误和解码器失败不再先弹出错误面板，改为原地静默重建播放器并恢复失败位置。
- 连续解码失败时临时降档，用户保存的清晰度设置不被修改；恢复稳定 20 秒后重置重试预算。
- 静默恢复后进度条在播放器 `READY` 或重新打开 HUD 时恢复。
- 弹幕服务端返回“HTTP 200 + 空 data_list”时，按服务端 cursor 的窗口计数原地重试同一窗口，避免整集弹幕被提前结束。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 完整门禁 | PASS | `:core:test`、`:app:testDebugUnitTest`、`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` 通过 |
| 版本与签名 | PASS | `aapt2` 读取 `versionCode=10126 / versionName=1.1.26`；证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`，与已发布版本一致 |
| S621 覆盖安装 | PASS | `adb install -r` 返回 Success；应用数据与观看记录保留 |
| Release 播放冒烟 | PASS | S621 画面显示第 20 集、进度条和滚动弹幕；未出现 FATAL EXCEPTION / ANR |
| APK 产物 | PASS | `hongguotv-1.1.26.apk`，SHA-256 `8CBCBFFE85FDAC08C4A4B5429A132F82CC73C23435E13C6C091D9D5879F4C2AE` |
| AAB 产物 | PASS | `hongguotv-1.1.26.aab`，SHA-256 `DA8163CCD06E37CBBCF4B8182B8035E01C993CA9F8706B3808C7E794F308EADC` |

限制：设备输入和截图来自 ADB 注入，不是物理遥控器；本次只验证 S621 和当前播放样本，未覆盖弱网、数小时连播和其他 TV 型号。空页重试仍受服务端实际可返回评论限制，某些集数没有可展示评论时不会伪造弹幕。

## 2026-11-27 播放控制层自动隐藏（Debug 实机）

验证分支为 `codex/playback-silent-timeout-retry`，S621 覆盖安装同签名 Debug `1.1.26 / 10126`，应用数据与观看进度保留；设备输入均为 ADB 注入，不是物理遥控器。

根因：正常播放器的 `showPanel()` 只负责显示 HUD，没有任何自动收起计时；控制层会一直保留，只有返回键、快进/后退或切集才会隐藏。

修复为：播放中的控制层在最后一次呼出或按键后 4 秒自动收起；暂停、缓冲、播放错误、播放器侧栏、设置弹层和 Activity 失焦时取消或延后收起。恢复播放后重新计时，`STATE_READY` 只恢复进度条可见性，不重新打开已收起的 HUD。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 播放中呼出 | PASS（实机） | `21:14:21` 通过遥控 OK 呼出控制层，截图确认片名、集数、播放按钮、时间和完整进度条出现 |
| 自动收起 | PASS（实机） | 同一轮 `21:14:25` 自动收起，截图仅保留视频与弹幕，顶部和底部控制层均消失；Debug 日志记录 `Playback controls auto-hidden` |
| 再次呼出 | PASS（实机） | 收起后再次按 OK，控制层与进度条重新出现，4 秒后再次自动收起 |
| 暂停保持 | PASS（实机） | `21:16:21` 显示控制层并暂停，等待超过 4 秒后进度条、时间和播放按钮仍保持可见 |
| 最终构建复测 | PASS（实机） | 最终 Debug 包 `21:21:02` 再次记录自动收起；随后暂停 5 秒，控制层保持可见 |
| 回归 | PASS | `:app:testDebugUnitTest` 与 `:app:assembleDebug` 通过，无 `FATAL EXCEPTION` / ANR |

限制：只验证 S621 与当前播放样本；设备输入和截图来自 ADB 注入。弹层延后收起由代码路径与实机暂停场景覆盖，未逐一测试所有设置弹层。

## 2026-11-27 v1.1.27 自动隐藏与静默上传正式发布（Release 实机）

版本为 `1.1.27 / 10127`，基于任务分支 `codex/playback-silent-timeout-retry` 的发布构建；本轮未合并 `main`。正式包使用原有签名，覆盖安装到 JMGO S621，首次安装时间仍为 `2026-11-22 15:03:54`，应用数据与账号登录态保留。

本次发布包含：

- 正常播放器控制层在播放中最后一次呼出或按键后 4 秒自动收起；暂停、缓冲、错误和弹层打开时不隐藏。
- 自动播放进度与批量观看记录上传失败不再弹悬浮 Toast，只保留账号页状态和日志；后台重试逻辑不变。
- 同步更新 README 中的播放器控制与账号同步行为说明。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 完整门禁 | PASS | `:core:test`、`:app:testDebugUnitTest`、`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` 通过 |
| 版本与签名 | PASS | `aapt2` 读取 `versionCode=10127 / versionName=1.1.27`；证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`，与已发布版本一致 |
| S621 覆盖安装 | PASS | `adb install -r` 返回 Success；版本升级到 `1.1.27`，首次安装时间与应用数据保留 |
| Release 播放冒烟 | PASS | 预取切集连续出画，日志记录 `Playback first frame episode=54`；账号播放进度上传返回成功 |
| 控制层自动收起 | PASS（实机） | `21:43:18` 记录 `Playback controls auto-hidden`；截图仅保留视频与弹幕 |
| 上传失败悬浮提示 | PASS（代码路径） | 自动进度与批量观看记录失败路径不再调用 Toast；失败只更新账号状态并写日志，后续同步继续重试 |
| APK 产物 | PASS | `hongguotv-1.1.27.apk`，SHA-256 `6BE466864F84BA901D04A0FD94922D016F07141CD070FFA30AD2DAC70146726D` |
| AAB 产物 | PASS | `hongguotv-1.1.27.aab`，SHA-256 `753F11BBB95BDEFDCDDDA1B48F361AD394686319ECD766EFD6A4B3C18537F3E4` |

限制：设备输入和截图来自 ADB 注入，不是物理遥控器；上传失败提示移除由源码路径和构建门禁验证，未在实机人为切断账号接口模拟真实失败。未覆盖弱网、数小时连播和其他 TV 型号。

## 2026-11-28 v1.1.28 播放页系列剧选集正式发布（Release 实机）

版本为 `1.1.28 / 10128`，基于任务分支 `codex/player-series-episodes` 的发布构建；本轮未合并 `main`。正式包使用原有签名，覆盖安装到 JMGO S621，首次安装时间仍为 `2026-11-22 15:03:54`，应用数据与账号登录态保留。

本次发布包含：

- 播放页“选集”侧栏通过官方相关作品接口读取同剧系列季，仅在同名系列超过一季时显示“系列剧”横栏；当前季标“本剧”，待上线季标“待上线”并给出提示。
- 可直接切换可播放的其他季；切换后使用目标季详情重新进入播放器并继续播放，不会把不同季的集数混在当前季里。
- 系列剧按季号去重，过滤同 IP 衍生剧，优先采用官方“第 N 季”条目；相关作品请求轮换接口域名并缓存结果。
- 侧栏焦点顺序固定为“系列剧 → 集数分页 → 集数”，系列剧异步加载不阻塞详情和播放请求；刷新后保留当前分页、滚动位置和焦点。
- 同步更新 README 中的播放页选集与系列剧切换说明。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 完整门禁 | PASS | `:core:test`、`:app:testDebugUnitTest`、`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` 通过 |
| 版本与签名 | PASS | `aapt2` 读取 `versionCode=10128 / versionName=1.1.28`；证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`，与已发布版本一致 |
| S621 覆盖安装 | PASS | 版本升级到 `1.1.28 / 10128`，首次安装时间 `2026-11-22 15:03:54` 与应用数据保留，最后更新时间 `2026-11-28 01:24:33` |
| Release 侧栏展示 | PASS（实机） | 《持械入宋：第二季》显示“系列剧 共 12 季”，第 2 季选中并标“本剧”，下方同时显示当前第 3 集、分页和集数网格 |
| 遥控焦点 | PASS（实机） | 从集数区向上移动可进入系列剧横栏，白色焦点框落在第 3 季；系列剧、分页和集数三行均可正常导航 |
| 跨季切换与播放 | PASS（实机） | 选中第 3 季后标题和简介切换为《持械入宋：第三季》，视频重新出画；再次打开侧栏时第 3 季标“本剧”，当前集回到第 1 集 |
| 崩溃与 ANR | PASS | 切换与播放后检查 crash buffer 和 `dumpsys activity lastanr`，没有目标应用的 `FATAL EXCEPTION` / ANR 记录 |
| APK 产物 | PASS | `hongguotv-1.1.28.apk`，3,002,095 bytes，SHA-256 `552158E22420F6B2BB09EAD8F1B409ACE7A6CA7374F12F9736532A543E16E1D9` |
| AAB 产物 | PASS | `hongguotv-1.1.28.aab`，4,426,056 bytes，SHA-256 `14A246EB6493DD89572ED621DDA8BD816C88E363246128AB4872F4534F28C79F` |

限制：设备输入和截图来自 ADB 注入，不是物理遥控器；Release 实机样本只覆盖《持械入宋》12 季及 S621，未覆盖其他 TV 型号。原反馈截图中的《狩妖传》官方相关作品接口返回零个同系列季，因此不会伪造系列剧条目；同 IP 衍生剧过滤、待上线分支和接口失败缓存仍由单测及代码路径覆盖。

## 2026-11-28 推荐页同剧多季去重（Debug 实机）

反馈“推荐页重复太多”。实测官方推荐流会把同一部剧按季拆成不同 `series_id`，例如 `7643706500782771224`《大明，李景隆的别样人生第二季》和 `7677979299084782616`《大明，李景隆的别样人生第六季》；旧逻辑只按 `series_id` 去重，且去重记录仅存进程内存，重启后同一批剧会再次出现。

本次修改：

- 新增季号与标点无关的标题族键：忽略空格、标点、“第 N 季/部”和纯数字季后缀（如《母凭子贵后被皇家宠上天3》），`1983` 这类年份数字不误删。
- 去重同时匹配 `series_id` 和标题族，单批响应里同族的其他季直接丢弃。
- 已展示的 ID 和标题族写入 `native-recommendation-v1` 偏好，重启后继续生效；保留 7 天后过期，避免长期使用后推荐池被永久掏空。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 完整门禁 | PASS | `:core:test`、`:app:testDebugUnitTest`、`:app:assembleDebug` 通过 |
| 单测覆盖 | PASS | `sameSeriesAcrossSeasonsWithDifferentIdsIsDeduplicated`、`persistedSeenIdsAndFamiliesSurviveANewFeedInstance`、`familyKeyIgnoresSeasonSuffixSpacingAndPunctuation`、`familyKeyIgnoresTrailingSeasonNumberOnly` |
| 跨页不重复 | PASS（实机） | S621 日志 `Recommendation page=2 raw=4 fresh=4 duplicates=`，第二页 4 条全部为新剧集 |
| 重启后不重放 | PASS（实机） | 首轮记录 16 个 ID/16 个标题族后强制停止并重启，再进推荐日志 `Recommendation start items=8 fresh=true`，8 条全部是未出现过的新剧集 |
| 去重记录持久化 | PASS（实机） | `run-as` 读取 `native-recommendation-v1` 可见 `seenIds`、`seenFamilies`（含去季后的“我家仙妻不太正经”“系统催人恶状元也疯狂”“我的小团子徒弟”）和 `seenSavedAt` |
| 播放与稳定性 | PASS | 最终 Debug 包覆盖安装后进入推荐自动出画；`crash` buffer 与 `lastanr` 无目标应用 `FATAL EXCEPTION` / ANR |

限制：设备输入为 ADB 注入而非物理遥控器，只覆盖 S621；标题族按名称合并，同名但实际无关的两部剧可能被误判为同族；7 天过期窗口为经验值，长时间连播耗尽推荐池的边界未做小时级压测。

## 2026-11-28 播放 DNS 解析失败不再直接弹失败面板（Debug 实机冒烟）

用户反馈推荐播放出现“播放失败，可重试或切换清晰度”，诊断行为 `S621 · Android 13 · v1.1.28 · 恢复 0/3 · UnknownHostException`。根因是 `UnknownHostException` 没有列入 `isTransientPlaybackFailure`：它不匹配任何超时/重置关键字，恢复预算一次都没有消耗，失败面板直接出现。

本次修改：

- `UnknownHostException` 归入可自动恢复的网络故障，沿用现有 1s / 2.5s / 5s 三次静默重试；重试期间不抢占画面。
- 三次仍失败时面板改为“网络域名解析失败，请检查网络或 DNS 后重试。”，不再使用笼统的“播放失败”。
- 断网场景仍由网络回调等待联网后自动续播，不消耗恢复次数。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 单测 | PASS | `PlaybackSelectionTest` 新增 `UnknownHostException` 断言，18 项全部通过 |
| 构建 | PASS | `:app:testDebugUnitTest`、`:app:assembleDebug` 通过 |
| S621 覆盖安装 | PASS | Debug 包覆盖安装成功，应用数据与账号登录态保留 |
| 推荐播放冒烟 | PASS | 安装后进入推荐自动出画（《反派魔君太疯狂，整治女频靠装糖》），无 `FATAL EXCEPTION` |

限制：DNS 故障无法在不影响 S621 的 ADB 无线连接的前提下稳定注入，本轮的“DNS → 静默重试 → 恢复”链路由单测和代码路径验证，未做真机 DNS 断链复现；重试 3 次仍失败时失败面板仍会出现（这是最后兜底，不再代表首错即弹）。

## 2026-11-28 封面整页空白：设备解码器泄漏导致过载（Debug 实机）

用户反馈 AI 剧、短剧页全部没有封面，只剩标题和集数。排查确认不是接口或解析问题：

- 本地缓存的 `home-ai` / `home-comic` 快照里 `cover` 字段完整，PC 用同一 User-Agent 抓取分类页也返回 `p3-novel.byteimg.com` 的 JPEG。
- 设备侧 DNS 正常，`toybox nc` 连接三个封面/接口域名的 443 端口均成功（139–422 ms）。
- `top` 显示 load average 54、内存 1.7G/1.9G，`android.hardware.media.c2@1.1-mediatek` 累计占用 818 分钟 CPU 且持续 100%+，`logd` 也被拖到 40%+。App 的封面请求在资源耗尽时被静默丢弃，`ArtworkLoader` 又把失败标记为终态，所以整页一直是空框。

处理与验证：

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 重启 S621 | PASS | 重启后首页“接着看”、短剧货架封面全部恢复，AI 剧同样正常 |
| 构建与单测 | PASS | `:app:assembleDebug`、`:app:testDebugUnitTest` 通过 |
| 自动重试 | 代码路径 | 每个封面绑定失败后 3 秒自动重试一次，仍失败才保持空框 |
| 失败可观测 | PASS（代码） | 下载失败、非 2xx、解码失败、慢于 1.5 秒的封面都会写 `HongguoTV` WARN 日志 |

限制：解码器泄漏的客户端没有定位（重启后 `mediacodec` 计数清零）；若再次出现封面全空，先看 `top` 里的 `mediacodec` 和 `dumpsys media.codec` 客户端，而不是重复清缓存。图片重试逻辑未在故障现场复现，只验证了正常网络下不影响出图。

## 2026-11-28 v1.1.29 推荐去重、DNS 自动恢复与封面重试正式发布（Release 实机）

版本为 `1.1.29 / 10129`，基于任务分支 `codex/release-v1.1.29` 的发布构建，包含 `v1.1.28`、推荐标题族去重、DNS 失败静默重试和封面加载失败重试；本轮未合并 `main`。正式包使用原有签名覆盖安装到 JMGO S621，首次安装时间仍为 `2026-11-22 15:03:54`，应用数据与账号登录态保留。

本次发布包含：

- 推荐流同时按 `series_id` 与去季号/标点后的标题族去重，官方以不同 ID 返回的同一剧不同季不会再连续出现；已展示记录本地保留 7 天，应用重启后不重放。
- `UnknownHostException` 纳入瞬时播放故障，先按 1s / 2.5s / 5s 静默重试；只有三次恢复耗尽后才显示失败面板，并明确提示检查网络或 DNS。
- 封面下载或解码失败后 3 秒自动重试一次；非 2xx、下载异常、解码失败和慢请求写入 `HongguoTV` WARN 日志，便于继续定位设备过载。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 完整干净门禁 | PASS | `clean :core:test :app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease :app:bundleRelease --no-build-cache` 通过；313 项测试、0 失败、0 错误、12 跳过（显式联网探针） |
| 版本与签名 | PASS | `aapt2` 读取 `versionCode=10129 / versionName=1.1.29`；APK v2 签名通过，证书 SHA-256 `403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5`，与已发布版本一致 |
| S621 覆盖安装 | PASS | `adb install -r` 返回 Success；版本升级到 `1.1.29 / 10129`，首次安装时间与应用数据保留，最后更新时间 `2026-11-28 06:34:35` |
| 首页与 AI 剧封面 | PASS（实机） | Release 首页“接着看”和短剧货架封面正常；AI 剧页两排 14 张封面全部显示，不再只剩标题和集数 |
| 推荐第二页去重 | PASS（实机） | 连续下移到批次尾并自动续页，日志为 `Recommendation page=2 raw=6 fresh=6 duplicates=`，第二页 6 条全部为新剧集 |
| 重启后不重放 | PASS（实机） | 强制停止并冷启动后再次进入推荐，首批 `items=5 fresh=true first=7671288964023602238`；与重启前首批 `first=7706577334110784537` 不同，未重放旧内容 |
| 推荐播放 | PASS（实机） | 首批自动选择 `1080P/bytevc1/1920x1080`，`Playback first frame episode=1`；重启后再次自动出画，未进入失败面板 |
| 崩溃与 ANR | PASS | `crash` buffer 与 `dumpsys activity lastanr` 均无目标应用记录；冷启动约 625 ms，进程保持前台 |
| APK 产物 | PASS | `hongguotv-1.1.29.apk`，3,003,669 bytes，SHA-256 `508BF402324968CB3F1D55247C01CB9EC94A2E84FD9060B3F9186A6F0AD430CE` |
| AAB 产物 | PASS | `hongguotv-1.1.29.aab`，4,430,512 bytes，SHA-256 `F706CD66FE23E7393785E87F808BD7B57B22507F39643A23F891FEE22B108FC8`；`jarsigner -verify` 通过 |

限制：设备输入和截图来自 ADB 注入，不是物理遥控器。DNS 断链无法在不影响 ADB 无线连接的前提下稳定注入，本轮“DNS → 静默重试 → 恢复”链路由单测和代码路径覆盖，未做真机故障注入；封面 3 秒重试也没有在解码器过载现场复现，只验证正式包在正常网络下不影响出图。S621 的媒体解码器高负载来源仍未定位，设备测试结束后系统 `loadavg` 仍偏高；若封面再次整页空白，应先检查 `mediacodec` 客户端和系统负载，而不是清空应用缓存。

## 2026-11-30 推荐重复过滤补强（单测/静态检查）

用户再次反馈“很多视频经常反复推荐”。本轮在 v1.1.29 的 ID + 标题族去重基础上补两处边界：标题族键同时忽略“番外/前传/续集/特别篇”等常见续作后缀；游客推荐混排从只按 ID 去重改为分别按 ID 与标题族过滤，避免同一作品跨短剧/漫剧/AI 分类重复出现。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 定向单测 | PASS | \:core:test --tests RecommendationFeedTest --tests ContentRepositoryTest\，68 项通过；新增续作后缀标题族断言和游客跨分类去重断言 |
| App 单测与 Kotlin 编译 | PASS | \:app:testDebugUnitTest\、\compileDebugKotlin\、\compileReleaseKotlin\ 通过 |
| 静态检查 | PASS | \:app:lintVitalRelease\ 通过 |
| Debug APK 打包 | BLOCKED | \:app:packageDebug\ 因当前 worktree 缺少 delivery 签名配置 \storeFile\ 失败；签名材料不入库，未复制密钥 |
| S621 实机 | NOT_RUN | 本轮 ADB \devices\ 无在线设备，未安装/未截图/未验证真实遥控器连续滑动 |

限制：标题族依赖剧名文本，改标题、别名或完全不同的同 IP 衍生剧仍可能漏判；本轮没有实机证据，不能替代发布门禁。

## 2026-11-30 v1.1.30 推荐重复过滤补强正式发布（Release 实机）

版本为 1.1.30 / 10130，基于任务分支 codex/recommend-dedupe 的发布构建；本轮未合并 main。正式包使用原有签名覆盖安装到 JMGO S621，应用数据与账号登录态保留，设备输入均为 ADB 注入，不是物理遥控器。

本次发布包含：

- 推荐标题族去重扩展到“番外/前传/后传/续集/特别篇/特别版/完整版/合集”等常见续作后缀；账号推荐按 ID + 标题族过滤。
- 未登录三类热门混排不再只按 ID 去重，改为分别按 ID 与标题族过滤，避免同一作品跨分类重复出现。
- 版本从 1.1.29 / 10129 提升到 1.1.30 / 10130。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 完整干净门禁 | PASS | \clean :core:test :app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease :app:bundleRelease --no-build-cache\ 通过；core 283 项、app 32 项，共 315 项测试、0 失败、0 错误、12 跳过 |
| 版本与签名 | PASS | \apt2\ 读取 \ersionCode=10130 / versionName=1.1.30\；APK v2 签名通过，证书 SHA-256 \403BDDBE570501BB7B1081DF340D92F4750F8CDA69231C563B1D1BD07A3F13A5\，与已发布版本一致 |
| S621 覆盖安装 | PASS | \db install -r\ 返回 Success；版本升级到 \1.1.30 / 10130\，应用数据与账号登录态保留，最后更新时间 \2026-11-30 20:59:08\ |
| 推荐首屏与播放 | PASS（实机） | 强制停止并冷启动后进入推荐，日志 \Recommendation start items=7 fresh=true first=7698671972049243161 elapsedMs=4685\，随后 \Playback first frame episode=1 ... elapsedMs=2046\ |
| 推荐续页去重 | PASS（实机） | 连续向下切 16 次，日志 \Recommendation page=2 raw=4 fresh=4 duplicates=\、\page=3 raw=6 fresh=6 duplicates=\、\page=4 raw=4 fresh=4 duplicates=\，续页无重复条目 |
| 播放与稳定性 | PASS（实机） | 多次切片均出现 \Playback first frame\，耗时 873–2081 ms；\HongguoTV\ 与 crash buffer 无 \FATAL EXCEPTION\ / \ANR\ / \Danmaku worker failed\ |
| APK 产物 | PASS | \pp-release.apk\，3,003,863 bytes，SHA-256 \9264680E0AB6261216D96A9D799D391FF0AD5CA1FFF2F2C4BAC83E4D5F368CDE\ |
| AAB 产物 | PASS | \pp-release.aab\，4,430,612 bytes，SHA-256 \CED5A075F8FF1DD6CA4FA998A1223A3E763EED17AF7B5D5E0F9E954F4772E2DA\ |

限制：设备输入为 ADB 注入而非物理遥控器；标题族依赖剧名文本，改标题、别名或完全不同的同 IP 衍生剧仍可能漏判；未覆盖数小时连续滑动、弱网和更多 TV 型号。自动合并所需的 \git-workflow\ Skill 文件在本机不存在，本轮按项目 Quick Card 手工执行。

## 2026-12-02 推荐页冷启动首帧慢：对冲路由在空体后白等 1.2s（Debug 实机）

用户反馈投影仪上“视频加载很慢”。在 S621（v1.1.30，`loadavg≈51–62`，Wi‑Fi 5G RSSI ‑61 / 链路 585 Mbps，公网 28 ms 零丢包）上实机抓取日志，结论分两层：

- 预加载命中时首帧 0.27–0.40 s；未命中时 4.6–8.6 s。差距全在“解析播放地址”，解码与首帧缓冲只占 0.3–0.5 s。
- 给 OkHttp 加 `EventListener` 后看到每次 API 调用 HTTP 本身只有 100–320 ms，时间花在调用之间：`HedgedCall` 收到路由 0 的 `Verdict.Empty`（风控空体）后只 `empties++`，然后回到 `poll()` 等 `nextSlot`，整段 1.2 s 的 stagger 延迟过去才发路由 1。实机 `sinfonlineb → sinfonlinec` 间隔正是 1.2 s。

本次修改：

- `HedgedCall`：`Empty`/`Failed` 是该路由的最终答案，不是“还在想”，立刻启动下一条路由；只有尚未回答的路由才保留 stagger。新增单测 `emptyFirstRouteLaunchesTheNextRouteWithoutWaitingForTheHedgeDelay`（stagger 设 5 s，整次读取必须远小于 5 s）。
- 推荐页流预取去掉 1.5 s 空闲 + 5 s 已缓冲门槛，切台当下即触发；普通播放器预取去掉 2 s 空闲等待。保留缓冲门槛与 `STATE_BUFFERING` 时停止预取的保护。
- `Playback ladder(Xms)` / `Playback selected(Yms)` 带累计耗时；慢 API 调用（>500 ms）打一行 `Http host/path dns/tcp/tls/ttfb/total`。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 对冲时序（实机） | PASS | 修复后 `sinfonlineb`（空体）→ `sinfonlinec` 间隔 0.14 s，修复前 1.2 s |
| 单测 | PASS | `:core:test --rerun-tasks` 282 项，0 失败，12 跳过（显式联网探针）；`:app:testDebugUnitTest` 通过 |
| 构建 | PASS | `:app:assembleDebug` 通过，证书 `403bddbe…` 与已发布版本一致 |
| S621 覆盖安装 | PASS | `install -r` Success，v1.1.31/10131，首次安装时间 `2026-11-22 15:03:54` 不变 |
| 推荐页播放 | PASS | 冷启动进入推荐自动出画，↓ 切台正常换片 |

限制与遗留：

- 一次冷解析在 S621 上仍要 2.1 s，且最终由网页兜底拿到单档 1080P。时间线显示主身份和 spare 身份的 tab GET 对两个 host 都返回空体，之后 `MultiVideoModelStreamSource` 又独立重复一轮 tab GET 才轮到网页兜底。这是服务端对该设备身份的风控，不是客户端时序；两个通道各自实现 tab GET + 身份轮转导致的重复请求属于跨通道协议行为，本次未改。
- `VideoDataSource slow read 262144 bytes elapsedMs=850–2267`：CDN 吞吐实测 1–2.5 Mbps，接近 1080P 码率（0.5–1.3 Mbps）。这会拉长首帧缓冲，但本次未处理。
- 设备 `logd` 在 `loadavg≈60` 下会丢日志（ring buffer 256 KiB），本轮部分时间线靠设备侧 `grep` 即时抓取；设备输入来自 ADB 注入，不是物理遥控器。
- 本次只构建 Debug 包并推送分支 `codex/cold-start-prefetch`，未开 PR、未合并、未发 Release。

## 2026-12-02 推荐页只推横屏 AI 剧 + 下一条预取不再等当前出画（Debug 实机）

用户要求推荐页只推荐横屏 AI 剧，并继续优化切换速度。

数据源判定（JVM 联网探针，未登录 unsigned 路径，一次请求 6 行）：账号推荐流的 raw row 带 `ai_usage_type`（AI 剧 = 1，真人剧“初见玫瑰”= 0）和 `video_list[0].vertical`（横屏 = false）。`category_schema.genreType=130` 不可靠（真人剧也有），`video_platform=3` 两者皆有，均不采用。

本次修改：

- `RecommendationFeed.parse()`：只保留 `ai_usage_type==1 && vertical==false`；竖屏、真人剧、无方向标记的行都剔除，但仍记入 seen/seenFamilies，避免服务器反复推同一批。
- 未登录 `popularRecommendations`：改为 App `ai_series` landpage 频道（`feedPage`），不再混排三个网站分类页；同样只留横屏。
- `Series` 新增可空 `landscape`；`card()` 从 `video_list[].vertical` 填；`MainActivity` 推荐页再过滤一次，持久化恢复的旧行没标记也进不来。
- 下一条流预取去掉 `playbackReady` 前置条件：冷解析和预取各要 2–4 s，等当前出画再预取永远赶不上用户按 ↓。保留 `STATE_BUFFERING` 时不抢带宽的保护。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 单测 | PASS | `:core:test` 282 项，0 失败；新增/改写 `portraitAndUnknownOrientationAreDroppedWhileLandscapeAiStays`、`guestRecommendationsServeLandscapeAiDramasOnly` |
| 构建 | PASS | `:app:assembleDebug`，证书与已发布版一致 |
| S621 覆盖安装 | PASS | `install -r` Success，v1.1.31，首次安装时间不变 |
| 推荐内容（实机） | PASS | 进入推荐第一条《全民领主抽到人族但来自战锤》，按 ↓ 第二条《末世躺赢指南：到末世十年后第一季》；两条均为 AI 动画风、16:9 横屏，截图确认 |
| 切换速度（实机） | 未量化 | 设备 `loadavg≈60`，`logd` 丢弃应用日志，`Playback first frame elapsedMs` 拿不到；只能从截图看到按 ↓ 后 6 s 内已换片播放 |
| 推荐流首屏耗时 | 已修，未量化 | 过滤后每轮 6 行只剩 2–4 条合格，`PAGE_TARGET=4` 要跑 3–4 轮：实测 `elapsedMs=11261`。改为 `PAGE_TARGET=2`（一轮即可出画，下一页后台补）；改后设备 logd 丢日志，无法重测耗时 |

限制与遗留：

- 首屏目标降到 2 条后，推荐页首批只有 2 条，第三条起靠 `loadNextRecommendationFeedPage` 自动补；用户快速连按可能遇到“正在加载更多推荐…”。
- 切换速度的改进（预取不等出画、上一轮的对冲 1.2 s）只有代码和单测证据；实机时序数据需在设备负载正常后重测。
- 两个播放通道各自重复一轮 tab GET 的身份风控问题（上一轮遗留）未处理，仍是冷解析 2 s 的主因。

## 2026-12-02 推荐不重复 + 系列剧“期”字季单位（单测 / JVM 联网探针）

用户两条反馈：推荐页不能重复、之前看过的也不行；以及《悍妇边关第二期》侧栏没有“选季”。

**推荐不重复（未登录路径）**：账号流本来就有 seen 持久化，未登录的 `ai_series` 频道路径之前完全不看 seen。现在：

- 新增 `guestRecommendationCursor`，复用同一个 `RecommendationSeenStore` 持久化（与账号流共用存储，语义都是“已看过的剧”）。
- 过滤在 `feedPage` 的收集循环内进行（新增 `accept`/`target` 参数）：按 ID 与标题族剔除已看过，并持续拉取直到凑够 4 条未看过的（上限 3 轮），而不是先凑满一页再丢掉大半。首页/主题页的默认 `target`（首页 12 条、后续页 1 轮）行为不变。
- 推荐页使用独立游标 `recommend:ai_series`，不再把 AI 剧 tab 的翻页游标推走。

**系列剧“期”字**：侧栏“选季”走 `RelatedWorks.seasons()`，季单位正则只认 `季|部`。《悍妇边关第二期》的 stem 带着“第二期”，与官方相关作品接口返回的《悍妇边关第一期》stem 不相等，全部剔除后只剩本剧（`size==1`），区块不渲染。`RelatedWorks` 与 `SearchSuggest` 两处季单位正则都扩展为 `季|部|期|篇|卷`。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| JVM 联网探针（悍妇边关） | PASS | `repo.related(7712778612130188350)` 返回 1 条（第一期，tag=第1季）；修复后 `RelatedWorks.seasons` 由 1 条变 2 条（第一期 + 本剧第二期） |
| 单测 | PASS | 新增 `guestRecommendationsNeverServeSeenRowsAgain`（第二页只剩已看过的行时返回空）、`playerSeasonsGroupTitlesThatUseQiAsTheSeasonUnit`；改写 `guestRecommendationsDeduplicateSameFamilyAcrossTypes`；`:core:test`、`:app:testDebugUnitTest` 通过 |
| 发布门禁 | 见下节 | v1.1.31 完整干净门禁 |

限制：搜索结果里同时存在“悍妇边关第二季/第三季/第四季”（“季”版本，另一组 series_id）和“第一期/第二期”（“期”版本）；官方相关作品接口只把第一期关联给第二期，侧栏只能展示接口返回的关联。两个版本是否会合并取决于服务端。

## 2026-12-02 v1.1.31 发布门禁与 S621 冒烟

本轮发布范围：对冲路由空体后立即发下一条（`HedgedCall`）、下一条流预取不等当前出画、推荐页只推横屏 AI 剧、推荐不重复（含未登录路径）、系列剧“期/篇/卷”季单位。版本 `1.1.31 / 10131`。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 干净完整门禁 | PASS | `clean :core:test :app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease :app:bundleRelease --no-build-cache` → BUILD SUCCESSFUL；core 286 项 0 失败 12 跳过；app 32 项 0 失败 |
| 签名 | PASS | 证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与已发布版本一致（`apksigner verify --print-certs`） |
| 产物 | PASS | `app-release.apk` 3,006,813 B，SHA-256 `045E894DF7033AD6AFDB6497E8372344C29E3DE47009003F2D6B7AA0A26B7ECA`；`app-release.aab` 4,437,377 B，SHA-256 `86A45DBAA7F83F2BDFEA0F71F0C197312A2C88C71F71E008B1E5CF8AC565D087` |
| S621 覆盖安装 | PASS | `adb -s 192.168.1.47:5555 install -r` Success；`firstInstallTime 2026-11-22` 不变，应用数据保留 |
| 推荐页（实机） | PASS | 进入推荐页即出画；按 ↓ 两次均换新片（横屏 16:9 AI 动画风：《活人禁地》等），未出现重复或已看过的剧 |
| 侧栏“选季”（实机） | PASS | 见下一节《悍妇边关第二期》专项复测；首轮 NOT_RUN 是因为搜索输入有误（多打了一个字母） |
| 切换速度（实机） | 未量化 | 设备 `loadavg≈60`，`logd` 丢日志，拿不到 `Playback first frame elapsedMs` |

设备输入全部为 ADB 注入按键，非物理遥控器。

限制与遗留：

- 首批 2 条、冷解析 2 s、身份风控重复 GET 的遗留问题同上一节。

## 2026-12-02 《悍妇边关第二期》侧栏“选季”实机复测（v1.1.31，S621）

用户要求对 v1.1.31 发布时未实机验证的“期”字季单位修复补做实机检测。设备上已装 v1.1.31（`versionName=1.1.31`），`loadavg≈49`。

**进入路径**：搜索页输入拼音首字母 `hfbg`（搜索建议接口支持首字母）→ 结果列出 悍妇边关第四季 / 第三季 / 第二期 / 第一期 → 选中“悍妇边关第二期”（全 314 集，与用户照片一致）→ 播放第 1 集 → MENU 打开侧栏。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 第二期侧栏显示系列剧 | PASS | 显示“系列剧 · 共 2 季 · 左右切换”，两个按钮：“第1季 · 全320集”、“第2季 · 本剧”。修复前此区块不渲染（用户照片里只有选集/播放设置两行） |
| 从第二期切到第一期 | PASS | 侧栏焦点 ↑×3 到季行，← 选第1季，OK。侧栏标题变为《悍妇边关第一期》，简介换为第一季文案，网格滚到该季历史进度第 36 集 |
| 第一期侧栏显示系列剧 | PASS | 显示“系列剧 · 共 4 季”：第1季·本剧、第2季·全314集、第3季·全222集、第4季·全…。第一期侧栏关联更全（官方相关接口把“季”系列都挂在第一期下） |
| JVM 联网探针 | PASS | `searchEnhanced("悍妇边关")` 返回 23 行，前 5 行即第一/二/三/四期 + 第二期；`relatedSeries(7712778612130188350)` 返回 4 条（第一/二/三/四季） |

说明：侧栏打开时焦点默认落在**当前播放集**（`firstFocus` 取当前集），到季行需要 ↑ 经过网格上一行和页码行，共 3 次；这是原有设计（打开即定位到续播集），不是本次改动引入。

遗留：第二期侧栏只显示 2 季（第一期 + 本剧），第一期侧栏显示 4 季——差异来自官方相关接口对不同 series_id 的关联范围，客户端不做推断补全。

## 2026-12-03 切集预取预热 2MB（首帧加速）

用户要求“优化视频加载速度，切集无感无缝”。只读审计后的根因：`openStream()` 预取只缓存 MP4 header + 256KB，`RemoteVideo.warm()` 虽存在但 MainActivity 从未调用；解码器起播时每 256KB 就是一次 CDN Range 往返（`VideoDataSource` 块大小），预取命中的切集首帧 200–400ms 主要是花在这些往返上。未命中的冷切集 2–4s 则是 ladder 解析 + header 探测的固有耗时，不在本轮范围。

**本轮改动（4 文件）：**

- `core/RemoteVideo.kt`：新增 `warmForPlayback(maxBytes=2MB)`，按 ≤1MB 分块把 prefix 扩到 2MB；新增 `warmed` 标志（只有 `warmForPlayback()` 成功才置 true，`warm()` 不动它）。失败保留已缓存部分，`warmed` 保持 false，流仍可播。
- `app/MainActivity.kt`：`prefetchAhead()` 与 `prefetchRecommendationFeedStream()` 在 `openStream()` 后调用 `warmForPlayback()`（`runCatching` 包裹，预热失败不算预取失败）；`playEpisode()` 把 `playWhenReady` 挪到 `prepare()` 之前，省掉一次主线程往返；首帧日志新增 `warmed=` 字段。
- `app/PlaybackSources.kt`：`OpenedStream.warmed` 透传给日志。
- `core/FasterBrowsingTest.kt`：新增 2 项单测（Range 分块序列、缓存命中不再发请求、越过 2MB 才发新 Range；`warm()` 不置 `warmed`）。

**无缝切换的既有机制（本轮未改，已审计确认正确）：**`reuse` 路径保留旧 decoder 最后一帧直到新 source `prepare()` 后才 `close()` 旧流；`PlayerView.setKeepContentOnPlayerReset(true)`；`setEnableDecoderFallback(true)`；`DefaultLoadControl` 起播门槛 1s。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| core 单测（排除 13 个联网探针） | PASS | 51 个测试类 BUILD SUCCESSFUL；`FasterBrowsingTest` 9 项 0 失败 |
| app 单测 + lintVitalRelease + assembleRelease | PASS | BUILD SUCCESSFUL（42s），签名证书与已发布版一致 |
| S621 覆盖安装 | PASS | `install -r` Success，versionName 1.1.31，应用数据保留 |
| S621 切集首帧耗时 | **NOT_RUN（上游阻塞）** | 详情接口返回“分集数据异常”，任何剧都进不了播放，见下节 |
| 推荐流 ↓ 切片首帧耗时 | **NOT_RUN（上游阻塞）** | 同上 |

设备输入为 ADB 注入按键，非物理遥控器。

### 上游阻塞记录（2026-12-03 20:20–20:45）

- S621 上《大乾燧商录》《母凭子贵后被皇家宠上天3》进入详情均显示“暂时无法加载 · 分集数据异常”。
- 本机 JVM 用全新身份对 `ContentRepository.detail()` 探针：`7673855639302442008`、`7712778612130188350` 均 `IOException: 分集数据异常`，与设备一致。
- 路径：`appDetail()`（App API `/novel/player/multi_video_detail/preload/v1`）先失败，回退到网站 `/detail` 页，网站的 `vid_list` 只含 `v1_` token（非数字）→ 抛“分集数据异常”。这是两个上游数据源同时异常，与本次预取改动无关（本轮未触碰 `detail`/`appDetail`）。
- 全量 `:core:test` 中 `Ep46DiagTest`（联网探针，注释明确"Run manually"）因此失败；它在 `main` 上同样会失败。本轮门禁按 51 个非探针测试类通过记录，探针失败归为上游。
- 间隔 2 分钟、5 分钟、7 分钟三次重试均失败；实机切集首帧耗时数据待上游恢复后补测。

**待办**：上游恢复后在 S621 补测（1）正常播放器 ↓ 切集首帧 `warmed=true elapsedMs`；（2）推荐流 ↓ 切片首帧；（3）对比 `main` 的 v1.1.31 同场景数据。

### 上游根因确认（2026-12-03 20:46–21:00）

- 复刻 `appDetail` 请求探针：签名、身份、Cookie 都被服务端接受，**HTTP 200 但 body 长度为 0**。
- 用 `PlaybackDeviceSession.playbackRotate()` 换全新匿名身份后重发，**仍是 200 空体** → 不是按设备身份的屏蔽（`stream` 路径 11-01 那种换身份即恢复的情况在这里不成立），是 `multi_video_detail/preload/v1` 端点本身当前对所有身份返回空体。曾试过在 `detail()` 里加 rotate 重试，验证无效后已回滚，未入本次提交。
- 网站回退 `/detail?series_id=` 当前返回 `_ROUTER_DATA`，`seriesDetail.vid_list` 只有 5 个 `v1_*` token（非数字），`episode_cnt=63`，与 11-27 注释描述一致——网站自 11-27 起不再是可用详情源。
- 结论：**两个详情源同时不可用是上游状态，客户端无法修复**。11-27～12-02 期间 App API 正常，今天开始空体。

## 2026-12-03 v1.1.32 发布门禁

发布内容：切集预取预热 2MB（`RemoteVideo.warmForPlayback`）、`playWhenReady` 前置、首帧日志 `warmed=` 字段。版本 `1.1.32 / 10132`。

| 场景 | 结果 | 证据摘要 |
| --- | --- | --- |
| 干净完整门禁 | PASS | `clean :app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease :app:bundleRelease --no-build-cache` → BUILD SUCCESSFUL；app 32 项 0 失败。`:core:test --no-build-cache`（排除 13 个联网探针）→ BUILD SUCCESSFUL，275 项 0 失败 9 跳过 |
| 签名 | PASS | 证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与 v1.1.31 一致 |
| S621 覆盖安装 | PASS | v1.1.31 → v1.1.32，`install -r` Success，`firstInstallTime 2026-11-22 15:03:54` 不变 |
| S621 启动与首页 | PASS | 冷启动进首页，“接着看”5 张封面与历史进度正常（截图 `artifacts/hg4.png`） |
| S621 切集首帧耗时 | **NOT_RUN（上游阻塞）** | 详情接口空体，任何剧进不了播放（《掌中缰》同样“分集数据异常”），见上节 |

产物：`app-release.apk` 3,007,038 B，SHA-256 `D115F09B77E7CEBA61EA8D13124431F46EF5B68CFA79ECEB275D2D1E7396E19F`；`app-release.aab` 4,438,266 B，SHA-256 `2B28EC10D6D19477DB0EA444E16C43BDEAD59936FBE8AC3EEDA17F127DAA1581`。

## 2026-12-03 详情接口容灾：磁盘缓存 + 自动重试 + 空体换身份（v1.1.33）

用户反馈“视频又无法加载了，彻底解决，以后不要再出现，自动在后台重试”。

### 根因（本轮逐通道探针，JVM 全新身份）

| 通道 | 端点 | 今日结果 |
| --- | --- | --- |
| `mobile-v5` | `POST multi_video_model/preload/v1`（v5 Medusa 签名） | **200 空体** |
| `multi-video-model` | `GET video_tab/multi_video_model/v1/` | **OK，298ms 返回 1080P** |
| `app-api` | `POST video_model/v1`（无签名） | **200 空体** |
| `web-fallback` / `public-mp4` | 网站 | HTTP 400 / 404 |
| `detail` | `POST multi_video_detail/preload/v1`（v5 签名） | **200 空体**，换新身份后仍空体 |

结论：**服务端今天对 v5 签名 POST 通道全部返回空体，对 `video_tab` GET 正常**。不是设备身份屏蔽（`playbackRotate` 换新身份无效），是协议/风控层变化，客户端无法在不重新逆向协议的前提下“修复”请求。网站详情回退自 11-27 起只剩 `v1_` token，不可用。

### 根治方案（用户无感）

1. **详情磁盘缓存**（`core/DetailSnapshot.kt` + `Library.cachedDetail/cacheDetail`）：每次成功加载详情即持久化，无 TTL。再进同一部剧时**直接用缓存进详情页**，后台静默刷新；上游挂了也能看、能续播、能切集（切集走 `video_tab` GET，今天正常）。
2. **自动后台重试**（`MainActivity.loadDetailWithRetry`）：缓存未命中时不再显示死面板，改为“接口暂时没有响应 · N 秒后自动重试（第 n 次）· 立即重试”，退避 5s×5 → 15s×10 → 30s 持续，用户离开页面即取消。成功自动进入详情/续播。
3. **空体换身份一次**（`ContentRepository.detail`）：`appDetail` 空体时 `playbackRotate` 后重试一次，再回退网站。对 11-01 那类按身份屏蔽有效；今天这种全局空体无害失败。

### 实机验证（S621，Debug 包 + `run-as` 写缓存，上游仍挂）

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| 缓存未命中 → 自动重试 | PASS | 进《初见玫瑰》10 秒内已自动重试到第 5 次，界面显示“接口暂时没有响应 · 5 秒后自动重试（第 5 次）· 立即重试”（`artifacts/hg9.png`） |
| 缓存命中 → 直接进详情 | PASS | `run-as` 写入 `native-detail-cache-v1.xml` 后冷启动按 OK，**直接进详情页**“全 3 集 / 选集 1-3 / 开始观看”，相关剧集正常加载（`artifacts/hg10.png`）；测试缓存已清除 |
| 上游恢复后 | 待验证 | 缓存命中 + 后台刷新 + 自动重试成功的路径需上游恢复后补测 |

设备输入为 ADB 注入按键，非物理遥控器。

### v1.1.33 发布门禁

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 单测（排除 13 联网探针） | PASS | 52 类 279 项 0 失败 9 跳过；新增 `detailRotatesIdentityOnceWhenAppApiAnswersEmptyBody`、`DetailSnapshotTest` 3 项 |
| app 单测 + lintVitalRelease + assembleRelease + bundleRelease | PASS | `clean ... --no-build-cache` BUILD SUCCESSFUL，app 32 项 0 失败 |
| 签名 | PASS | `403bddbe…a3f13a5`，与已发布版一致 |
| 产物 | PASS | `app-release.apk` 3,009,236 B SHA-256 `6F671398…969F11E`；`app-release.aab` 4,445,035 B SHA-256 `2AD9D0B0…02F7C4C` |
| S621 覆盖安装 | PASS | v1.1.32 → v1.1.33，`firstInstallTime 2026-11-22 15:03:54` 不变 |
| S621 Release 自动重试 | PASS | 《我是修仙界大救星》进剧 12 秒内自动重试至第 3 次（`artifacts/hg11.png`），上游仍挂 |

**限制**：详情缓存首次需要一次成功加载才能建立——今天全新安装或从未打开过的剧，在上游恢复前仍会停在自动重试页（但会一直重试直到成功）。

## 2026-12-03 完整分集目录 + v1_ 可播兜底（v1.1.34）

用户反馈 v1.1.33 后“还是不行”。复核确认 App 详情 POST 仍是 **HTTP 200 + 0 字节**，而网站 `/detail` 只给 5 个 `v1_` 预览令牌；上一版没有可用的完整分集来源，所以照旧停在“分集数据异常”。

### 根因与修复

| 通道 | 探针结果 | 处理 |
| --- | --- | --- |
| `POST /novel/player/multi_video_detail/preload/v1` | 全身份 200 空体 | 不再作为主路径；详情改为网站优先，App 详情仅兜底 |
| 网站 `/detail?series_id=` | `vid_list` 仅 5 个 `v1_` token | 元数据仍用；分集改取完整目录 |
| `GET /reading/bookapi/directory/all_items/v/` | **OK**，四部样本 78/60/126/71 集，全数字且顺序一致 | 新增 `EpisodeDirectory` + `ContentRepository.directoryEpisodes`，两域名回退 |
| `POST /api/video/protected/fallback-play-info` | 数字 id → HTTP 400；`v1_` → 200 + 完整 MP4 | `WebFallbackStreamSource` 放宽接受 `v1_`，目录失败时仍可播前 5 集 |
| `GET video_tab/multi_video_model/v1/` | OK，1080P/720P/540P/480P/360P（HEVC） | 数字分集继续走现有播放链，S621 实测可解码 |

配套：详情不再调用 `playbackRotate`（打开详情不再注册新播放身份，避免把设备注册抖动带进播放风控）；`DetailSnapshot` 接受 `v1_` 令牌；网站目录不足时 UI 显示“可播放 N 集”和“完整目录正在后台重试”，后台刷新成功后自动替换为全量数字分集。

### 发布门禁

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 非探针全量 | PASS | 44 个测试类 275 项，0 失败 0 错误；新增 `EpisodeDirectoryTest` 5 项，`DetailSnapshotTest` 3 项 |
| app 单测 + lintVitalRelease + assembleRelease + bundleRelease | PASS | `clean ... --no-build-cache` → BUILD SUCCESSFUL；app 32 项 0 失败 |
| 签名 | PASS | 证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5` |
| 产物 | PASS | `app-release.apk` 3,010,037 B SHA-256 `53A0089FFB26193BC5D51EAD02177C0643CF03549BA64619C509A70A4CD26724`；`app-release.aab` 4,448,071 B SHA-256 `0E62EDAAFFAC172D69873EA5695A123F1C784F830061F048B16C289A02BDB497` |

### S621 实机（Release 1.1.34 / 10134，ADB 注入按键）

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| 覆盖安装 | PASS | v1.1.33 → v1.1.34 `install -r` Success，`firstInstallTime 2026-11-22 15:03:54` 不变 |
| 详情加载 | PASS | 《我是修仙界大救星》详情显示“全 60 集”，选集 1–40 正常展开（`artifacts/` 本轮截图） |
| 播放出画 | PASS | 第 27 集进入播放器后正常出画，含字幕与弹幕；1080P HEVC 解码正常 |
| 切集 | PASS | `KEYCODE_MEDIA_NEXT` 后约 1 秒截图已是下一集新画面，无黑屏、无错误面板 |
| JVM 全链路探针 | PASS | `ContentRepository.detail()` 四部剧分别 1256/574/988/853ms，返回 78/60/126/71 个全数字分集；`playbackTiers` 第 1 集 5 档，`v1_` 令牌返回 360P H264 网页兜底 |

**限制**：数字 id 的网页兜底明确返回 HTTP 400，因此完整数字分集仍依赖 `video_tab` GET；若该通道再次被上游关闭，客户端只能保证网站公开的 5 个 `v1_` 令牌可播，并会在后台继续重试完整目录。

## 2026-12-05 内容过滤：竖屏 + 系统题材（v1.1.35）

用户要求过滤掉所有竖屏视频以及题材含「系统」的短剧。设计决策（用户确认）：竖屏仅在数据带方向时过滤、方向未知保留、题材用设置项 + 包含匹配、范围覆盖所有列表入口。

### 实现

| 位置 | 内容 |
| --- | --- |
| `core/ContentFilter.kt` | 新增。`blockedThemes = listOf("系统")`；`blocked()` 仅在 `landscape == false` 时拦竖屏，`matchesBlockedTheme()` 用 `contains` 做包含匹配；`apply()` 统一过滤列表 |
| `core/LibraryBackup.kt` / `LibraryIndex.kt` | `BackupSettings` 增加 `filterPortrait` / `filterThemes`（默认 false），编解码与磁盘解码同步 |
| `app/Library.kt` | 两个设置项读写 + `restore()` 持久化 |
| `app/MainActivity.kt` | `filterItems()` / `filterPage()` / `applyContentFilterChange()`；接入首页三频道聚合、分页、`searchEnhanced`、推荐流首屏与后续页、会话缓存、首页/主题持久快照、`tabState` 恢复、收藏返回快照、`openDetail` 拦截、`fetchRelatedSeries`、`localItems()`；设置页「片单与设备」新增两个开关 |

### 发布门禁

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 单测 + app 单测 | PASS | `:core:test :app:testDebugUnitTest` BUILD SUCCESSFUL，0 失败；新增 `ContentFilterTest` 7 项、`LibraryBackupTest` 备份往返与旧备份默认关闭 |
| lintVitalRelease + assembleRelease + bundleRelease | PASS | BUILD SUCCESSFUL |
| 签名 | PASS | 证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与已发布版一致 |
| 产物 | PASS | `app-release.apk` 3,011,440 B SHA-256 `2DF91BDD8124C7F1FA68D966194E65924D9D7B6D179FFD72C69A039E257A807C`；`app-release.aab` 4,451,563 B SHA-256 `944F86B371FB5D5C3A2471E8B59626F0BD09C9170E872C5F435B8B9BB88A5C19` |
| 版本 | PASS | `versionCode=10135 versionName=1.1.35`（aapt2 dump badging 核对） |

### S621 实机（Release 1.1.35 / 10135，ADB 注入按键，非物理遥控器）

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| 覆盖安装 | PASS | `install -r` Success，`firstInstallTime 2026-11-22 15:03:54` 不变 |
| 启动与首页 | PASS | 首页「接着看」与「短剧」栏正常渲染，历史记录保留 |
| 设置项 | PASS | 「过滤竖屏视频 · 关闭」「过滤系统题材 · 关闭」，版本信息显示 1.1.35 |
| 题材过滤生效 | PASS | 搜索「系统类短剧」：开关关闭 → 10 条结果；开关开启 → 「没有找到相关剧集」。同一份数据 A/B 对比 |
| 竖屏过滤 | **NOT_RUN（无输入）** | 开关可切换，但开启后短剧页列表不变——所有数据源都不带方向字段，按「方向未知保留」全部放行 |
| 播放出画 | PASS | 《沉睡百年，美女徒儿全成了大佬》第 20 集首帧 3222ms，`hvc1/1278x720 supported=true`，字幕与弹幕正常（`Danmaku fetch reached duration window=60s duration=81s`） |

### 已知限制（v1.1.35 时竖屏过滤不可触发；v1.1.36 起改由播放探测判定）

实测所有网站源都不携带方向数据，`Series.landscape` 恒为 `null`：

| 数据源 | `vertical` 出现次数 |
| --- | --- |
| `/category/real-drama`、`/category/ai-drama`、`/category/comic-drama` | 0 |
| `/api/search/result` | 0 |
| `/rank/hot-drama` | 0 |
| `/detail?series_id=`（201KB） | 0 |

- 封面图统一为 640×914 竖版（`tplv-shrink:640:0`），无法用于区分方向。
- 唯一填 `landscape` 的 `card()` / `RecommendationFeed` 只服务「推荐」tab，且两处都已用 `landscape == true` 提前丢弃竖屏行，竖屏行到不了 `ContentFilter`。
- `themeCatalog` 的 feed 分支因 `feedThemeId` 从未被赋值而不可达。
- 逐集探测不现实：每页 24 部需 72 次签名请求（`/detail` + `directory/all_items` + `video_model`），首页三频道 216 次；且 `AppApiStreamSource` 明确拒绝 speculative 请求，批量打会触发风控。

**要让它真正生效需要新增方向数据源**（例如播放/进详情时用 `StreamInfo.width/height` 探测并写回缓存，代价是首次浏览不过滤），属后续独立任务。

**另一处已知漏网**：所有解析器对 `tags` 取 `minOf(tags.length(), 5)`，「系统」排在第 6 位及以后的剧会漏过题材过滤。本轮实测命中项下标均 <5，未触发。

## 2026-12-05 竖屏改由播放探测判定（v1.1.36）

方案 D：列表数据没有方向字段，但播放档位的 MP4 头里有真实编码尺寸。首次播放时用解码器能力检查**已经读到**的 `track.width/height` 判定方向，竖屏立即拦截并写回本地，之后所有列表入口据此隐藏。

### 实现

| 位置 | 内容 |
| --- | --- |
| `core/ContentFilter.kt` | 新增 `isPortrait(width, height)`：`width > 0 && height > width` |
| `app/Library.kt` | 新增 `portrait` 内存集与 `portraitIds()` / `markPortrait()`，随 `native-library-v1` 的 `portraitIds` 键持久化（上限 2000），写盘走 `LatestWriteQueue` 后台线程 |
| `app/MainActivity.kt` | `playEpisode()` 的 `openStream` 完成回调开头拦截：竖屏则 `opened.close()`、`markPortrait`、`detail` 回写 `landscape=false`、`releasePlayer()`、回到详情并提示；`filterItems()` 把已判定竖屏且 `landscape==null` 的行标为 `false`；`showCatalog()` 非 load 路径重新过滤；`prefetchAhead()` 跳过已判定竖屏的剧 |

拦截发生在播放器创建与 surface 切换**之前**，因此不会渲染任何竖屏画面；两个开关都关时 `filterItems()` 首行直接返回，热路径零开销。

### 切集流畅度 A/B（S621，ADB 注入按键，非物理遥控器）

同一部横屏剧《儒道剑仙，苟在镇北王府当赘婿》，仅切换设置项，其余条件不变：

| 场景 | 过滤开启（方案 D） | 过滤关闭（基线） |
| --- | --- | --- |
| 冷启动首集 | 2919ms（第 1 集） | 3768ms（第 3 集） |
| 切集 · 预加载命中 | 328ms / 397ms（第 2/3 集） | 406ms / 302ms（第 4/5 集） |

预加载命中均值 345ms vs 354ms，差异在噪声范围内；冷启动差异来自网络波动，与开关无关。另一部《沉睡百年，美女徒儿全成了大佬》此前测得 309ms（开启）对 240ms（关闭），同样落在正常抖动区间。

判定点在 `openStream` 完成回调内，输入是解码器能力检查已读过的 MP4 头字段：无新增请求、无新增解码、无额外 I/O，只是一次整数比较；`markPortrait` / `cacheDetail` 均提交后台写队列，不在主线程写盘。

### 竖屏拦截实测

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| 拦截 | PASS | 《初见玫瑰》ladder 1065ms → selected 1927ms（1080×1920）→ `Playback blocked portrait` 仅隔 2ms，弹窗正确，无竖屏画面渲染 |
| 持久化 | PASS | `portraitIds` 落盘；重启后该剧已从「短剧」货架消失 |
| 同会话刷新 | PASS | 拦截后返回列表即消失，无需重启 |

### 发布门禁

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 单测 | PASS | `:core:test` BUILD SUCCESSFUL；新增 `codedSizeDecidesPortrait`（1080×1920 拦、1278×720 放行、0 值不拦） |
| lintVitalRelease + assembleRelease + bundleRelease | PASS | BUILD SUCCESSFUL |

**未验证**：物理遥控器按键（全部为 ADB 注入）；《沉睡百年》第 76 集测试期间上游 `mobile-v5` 与 `app-api` 两条通道均返回空响应（`EmptyPlaybackResponseException`），属配额问题，换剧后正常。

## 2026-12-07 播放失败静默后台重启

截图里的“播放失败，可重试或切换清晰度 / 恢复 0/3 / IOError”面板不再出现。通用 `IOError` 未被判定为瞬时故障，导致恢复预算仍是 0/3 就直接弹面板；本次同时修正分类与恢复流程。

### 实现

| 位置 | 内容 |
| --- | --- |
| `app/PlaybackSources.kt` | `isTransientPlaybackFailure` 增加 `IOError`、`读取失败`、`读取中断`、`unexpected end`，Media3 丢弃原始 cause 时仍能进入自动恢复 |
| `app/MainActivity.kt` | 删除播放失败面板、诊断行、`立即重试` / `尝试 720P` / `停止自动重试` 按钮；失败后保留最后一帧或海报并隐藏遮罩，日志保留 `Playback failure (silent restart)` |
| `app/MainActivity.kt` | 3 次快速重试耗尽后进入 15 秒冷却，重置预算再静默重试，形成持续后台恢复；睡眠定时停止、退出播放、切集或退到后台会取消该循环 |

### 验证

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| 回归单测 | PASS | `:app:testDebugUnitTest` 中 `PlaybackSelectionTest` 18 项全通过；新增 `IOException("IOError")`、`读取失败`、`unexpected end of stream` 断言 |
| core 单测 | PASS | `:core:test` 全部 testsuite `failures=0 errors=0` |
| Debug 构建 | PASS | `:app:assembleDebug` BUILD SUCCESSFUL |
| S621 正常播放冒烟 | PASS | Debug 包覆盖安装后从“接着看”继续第 915 集：`Playback selected 1080P` → `first frame ... elapsedMs=7584`，画面正常，无失败面板；日志无 `Playback failure` |
| `IOError` 面板消失实机注入 | NOT_RUN | 无线 ADB 依赖同一网络，断开 Wi-Fi 会同时失去设备控制；该分支由单测覆盖分类与预算，未在 S621 上人为制造 `IOError` |
| 物理遥控器 | NOT_RUN | 冒烟仅用 ADB 注入 `DPAD_CENTER` |

### v1.1.37 发布门禁

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 单测 | PASS | `:core:test` BUILD SUCCESSFUL |
| app 单测 | PASS | `:app:testDebugUnitTest` BUILD SUCCESSFUL；`PlaybackSelectionTest` 18 项全通过 |
| lint / Release | PASS | `:app:lintVitalRelease :app:assembleRelease :app:bundleRelease` BUILD SUCCESSFUL |
| 版本与签名 | PASS | `versionName=1.1.37`、`versionCode=10137`；`apksigner` 证书 `CN=HongGuo DuanJu TV`，SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5` |
| S621 Release 冒烟 | PASS | 覆盖安装后第 124 集 1080P：`Playback selected 1660ms` → `first frame 2804ms`，画面正常，无失败面板 |

产物 SHA-256：`app-release.apk` `CF3B683CC7F960A0E95B8E243845CC57EB24D0A19D36FF65706962F50695C429`；`app-release.aab` `52E5881961398DDEB80F436637F52D37920C5349862010D4ED2A316F73AE0FE1`。

## 2026-12-08 右键长按 2× 倍速

播放页右键由“按下即快进、按住加速快进”改为：轻点快进 10 秒，按住 0.5 秒切 2×，松开恢复默认倍速。

### 实现

| 位置 | 内容 |
| --- | --- |
| `app/MainActivity.kt` | `KEYCODE_DPAD_RIGHT` 改为按下起 500ms 计时、抬起结算：未触发长按则快进 10 秒，触发后把播放速度设为 2× 并提示 |
| `app/MainActivity.kt` | 松开、切集、打开播放条/侧栏、返回详情、退到后台、转屏都会调用 `endRightHold()`，按设置中的默认倍速复位，避免停在 2× |
| `app/build.gradle.kts` | 版本升到 `1.1.38`，`versionCode` 由 versionName 推导为 `10138` |

### 验证

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 单测 | PASS | `:core:test` BUILD SUCCESSFUL |
| app 单测 | PASS | `:app:testDebugUnitTest` BUILD SUCCESSFUL |
| lint / Release | PASS | `:app:lintVitalRelease :app:assembleRelease :app:bundleRelease` BUILD SUCCESSFUL |
| 版本与签名 | PASS | `versionName=1.1.38`、`versionCode=10138`；`apksigner` 证书 `CN=HongGuo DuanJu TV`，SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5` |
| 遥控器长按/松开 | NOT_RUN | 用户要求本轮不测试；仅由按键分发逻辑保证，未在 S621 或物理遥控器上验证 |

产物 SHA-256：`app-release.apk` `E3391AE5B695EF678DF8FDD510BAD22ABA6CDBE0037D0A5D613C573A6938DCC2`；`app-release.aab` `A426F61722CD54FEA191FF172DC2ECE62E1CCD359F20B889E06DC3CB140E3301`。

## 2026-12-08 自动跳过片头片尾

播放设置侧栏新增“片头片尾”分组：全局开关 + 片头/片尾两张时间卡片，点开卡片进入预设与按秒微调的弹层。默认开启，片头 15 秒、片尾 5 秒；设置对所有剧集生效，新剧沿用上次调整。

### 实现

| 位置 | 内容 |
| --- | --- |
| `core/SkipIntroOutro.kt` | `SkipSegments`（0–300 秒、1 秒步进、预设 0/5/10/15/30/45/60/90 秒、正片至少保留 10 秒）、`SkipSettings`（开关 + 片头 + 片尾）与 `EpisodeSkipGuard`（每集片头/片尾各只触发一次；时长未知时等下个 tick 重试） |
| `core/LibraryBackup.kt`、`core/LibraryIndex.kt` | 备份、恢复和本地索引读写 `skipIntro/skipIntroMs/skipOutroMs`，旧备份缺字段时回落默认值 |
| `app/Library.kt` | 全局 `skipIntro` 设置，三个 Preferences key 持久化 |
| `app/PlayerSidebar.kt` | “片头片尾”分组：开关行、`片头 00:15 ›` / `片尾 00:05 ›` 时间卡片、遥控器焦点与反色高亮 |
| `app/SkipTimeDialog.kt` | 时间设置弹层：预设按钮、`−`/`+` 1 秒调整（长按连调）、`使用当前进度`、取消/保存 |
| `app/MainActivity.kt` | 播放页 1 秒 tick 轮询：片头越过目标位置即跳转并提示；进入片尾窗口按自然播完处理（尊重自动连播与定时停止）；手动回拖到片头后本集不再自动跳 |
| `app/build.gradle.kts` | 版本升到 `1.1.39`，`versionCode` 推导为 `10139` |

### 验证

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 单测 | PASS | `SkipIntroOutroTest` 7 项：标签、归一化、只跳一次、手动回看不重跳、时长未知延迟、片尾只触发一次、时长不足不跳；`:core:test` BUILD SUCCESSFUL |
| app 单测 | PASS | `:app:testDebugUnitTest` BUILD SUCCESSFUL |
| lint / Release | PASS | `:app:lintVitalRelease :app:assembleRelease :app:bundleRelease` BUILD SUCCESSFUL |
| 版本与签名 | PASS | `versionName=1.1.39`、`versionCode=10139`；`apksigner` 证书 `CN=HongGuo DuanJu TV`，SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5` |
| S621 侧栏分组 | PASS | Release 覆盖安装后 MENU →“播放设置”，可见“片头片尾 / 自动跳过，时间可调 / 全部剧集”，开关选中“开启”，卡片显示 `片头 00:15`、`片尾 00:05` |
| S621 时间弹层 | PASS | 点“片头”卡片打开“跳过片头”，预设 15 秒高亮；切到 30 秒保存后，侧栏卡片变为 `片头 00:30` |
| S621 片头自动跳过 | PASS | 播放新一集时出现提示“已跳过片头 15 秒” |
| S621 片尾自动跳过 | NOT_RUN | 未单独构造片尾窗口；逻辑由 `EpisodeSkipGuard` 单测覆盖，实际连播中未记录到独立证据 |

设备输入均为 ADB 注入的方向键/OK/MENU，不是物理遥控器。

产物 SHA-256：`app-release.apk` `07E83BFA4B8BAE5455B69568420880A304861F78EBC5E4BA909EA4ECA8CA5438`；`app-release.aab` `2844BDEEE2717B3043962C3CA58093EF061E8430B87CC624455F03BB8667F88D`。

> 后续 `1.1.41` 已改为默认关闭并按剧集保存；本节保留为 `1.1.39` 历史记录。

## 2026-12-08 弹幕后段消失修复

用户反馈“弹幕经常到后面就没有了”。用 JVM 直连探针逐窗口拉取同一集（`视频 7677804745699888153`，180 秒窗口），对比两种排序：

| 排序 | 返回条数 | 唯一文本 | 说明 |
| --- | --- | --- | --- |
| `sort=1`（热评） | 218 | 103（47%） | 前段热评高度重复，每集“仅保留首次文本”的去重把后段重复文本全部吃掉 |
| `sort=0`（按时间） | 200 | 182（91%） | 10 秒分布桶覆盖 0–137 秒，后段仍有稳定新文本 |

修复：弹幕列表请求改用 `sort=0`，让每个时间窗口返回按时间排列的原始评论；保留每集文本去重，用于清掉同一文本的重复刷屏。`DanmakuRepositoryTest` 增加对 `sort=0` 的断言。

### 验证

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 单测 | PASS | `:core:test` BUILD SUCCESSFUL（含 `DanmakuRepositoryTest` 新增断言） |
| 线上探针 | PASS | 同集 `sort=0` 200 条 / 182 唯一文本，10 秒桶 `0=19 … 12=25 13=8`，后段不再被去重清空 |
| S621 实机 | PASS（链路） | Debug 包装机播放第 200 集，日志 `Danmaku append count=1 range=5..5s`、`window=0s items=1 next=55s more=false duration=55s`，拉取/追加/结束均正常、无异常；该集服务端本身仅有 1 条，排序收益由线上探针验证 |

## 2026-12-08 弹幕空页续拉

| 项目 | 值 |
| --- | --- |
| 应用版本 | 1.1.40（versionCode 10140） |
| 设备 | JMGO S621，Android 13，1920×1080 |
| 输入方式 | ADB 注入方向键、OK、MENU 和媒体键；不是物理遥控器 |

`1.1.40` 针对“弹幕经常到后面就没有了”：线上接口会在部分批次返回 `data_list=[]` 且 `has_more=false`，旧逻辑立即结束该集拉取，但游标元数据仍公布后续有弹幕的窗口。

修复内容：空页按 1 秒、2 秒、4 秒退避最多重试 3 次；重试改用 `api5-normal-sinfonlinea/c.fqnovel.com` 并清空游标；窗口计数按 30 秒毫秒桶读取；终止空页仍检查后续已公布的窗口，确认没有可回收窗口才结束。

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| `1.1.39` S621 复现 | 已复现 | 连播第 174–176 集时弹幕任务正常启动，首窗连试后仍返回 0 条及 `has_more=false`，因此提前结束 |
| 线上接口 | 间歇可回收 | 同集请求结果在空页与真实评论之间波动；第 174 集返回空首窗时，独立请求后窗曾拿到 38–48 秒的弹幕，也有所有节点一并返回空页的批次 |
| core 单测 | PASS | 315 项，0 失败、0 错误、12 跳过 |
| app 单测 | PASS | 32 项，0 失败、0 错误 |
| lint / Release | PASS | `:app:lintVitalRelease :app:assembleRelease :app:bundleRelease` BUILD SUCCESSFUL |
| S621 空首窗续拉 | PASS | 第 174 集 `window=0s` 空页重试 3 次后，继续请求 `window=30s`；`21:17:48` 出现 `Danmaku append episode=7709403568196815897 count=2 range=38..48s`，随后才 `Danmaku fetch reached duration window=30s`，不再在 0 秒提前终止 |
| S621 首窗重试回收 | PASS | 第 176 集 `window=0s` 空页重试 3 次后，`21:18:48` 出现 `Danmaku append episode=7709403568209398808 count=6 range=1..29s`；随后 30 秒窗空页重试后结束。该集再次播放时又遇到所有节点空页，证明线上结果具有间歇性 |
| S621 全空批次 | 已知限制 | 第 175 集 0 秒与 30 秒两窗重试后均为 0 条；随后重放第 176 集也全空。服务端全节点空页的集数仍可能没有弹幕 |

设备输入均为 ADB 注入的方向键/OK/MENU/媒体键，不是物理遥控器。

产物 SHA-256：`app-release.apk` `B27E334A64F002F2AA0A7C268EAD3FE57A7FA5745F36CDF32C4513947ACFDB22`；`app-release.aab` `05E26130FBCA4C5887E5A9B1C26A1CE7E3EBAD74AB5FDE5DE78F691EC35298C7`。APK 已确认 `versionName=1.1.40`、`versionCode=10140`，v2 签名证书 `CN=HongGuo DuanJu TV`，SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`。

## 2026-12-08 片头片尾按剧集保存

| 项目 | 值 |
| --- | --- |
| 应用版本 | 1.1.41（versionCode 10141） |
| 设备 | JMGO S621，Android 13，1920×1080 |
| 输入方式 | ADB 注入方向键、OK、MENU 和媒体键；不是物理遥控器 |

`1.1.41` 将片头片尾从全局配置改为按剧集保存：新剧默认关闭，首次打开显示 `本剧 / 关闭 / 片头 00:15 / 片尾 00:05`；每部剧的开关、片头和片尾时长独立持久化。旧的全局设置只保留时间作为新剧起点，不会自动为所有剧开启；本地索引与备份新增 `skipBySeries`，旧备份缺少该字段时仍按默认关闭读取。

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| S621 默认关闭 | PASS | 无双公子谋第五季首次打开侧栏，`本剧` 标记可见，`自动跳过` 选中 `关闭`，时长为 `00:15` / `00:05` |
| S621 单剧自定义 | PASS | 第五季开启并保存自定义片头/片尾值；强制停止并重新启动后仍保持开启和该剧自定义值 |
| S621 剧间隔离 | PASS | 切到无双公子谋第四季，侧栏仍显示 `本剧 / 关闭 / 00:15 / 00:05`，没有继承第五季设置 |
| 索引与备份 | PASS（定向单测） | `SkipIntroOutroTest` 默认关闭断言、`LibraryIndexTest` 按剧集隔离/持久化断言、`LibraryBackupTest` 按剧集备份恢复断言通过 |
| 全量测试 | SKIPPED | 按用户要求直接合并发布，未等待联网探针测试 |
| lint / Release | PASS | `:app:lintVitalRelease :app:assembleRelease :app:bundleRelease` BUILD SUCCESSFUL |

设备输入均为 ADB 注入的方向键/OK/MENU/媒体键，不是物理遥控器。

产物 SHA-256：`app-release.apk` `AC7CF99C570C91C3F496491F9D3D8B25B083CD0765B22A1E47882DC518392931`；`app-release.aab` `CC1EAA76B421EE1F019589C90426D879560281B4B425B7736932291236A1561D`。APK 已确认 `versionName=1.1.41`、`versionCode=10141`，v2 签名证书 `CN=HongGuo DuanJu TV`，SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`。

## 2026-12-11 自动续播下一季

| 项目 | 值 |
| --- | --- |
| 应用版本 | 1.1.42（versionCode 10142） |
| 设备 | JMGO S621，Android 13，1920×1080 |
| 输入方式 | ADB 注入方向键、OK、快进键；不是物理遥控器 |

`1.1.42` 在“自动连播”开启时补齐季间续播：最后一集进入 READY 后后台预取官方相关作品，只有 `RelatedWorks.nextSeason()` 判定为唯一、连续、可播放的同名下一季时才启动；本集自然结束或片尾跳过触发结束后直接切到下一季第 1 集，不额外跳详情页。预取失败、下一季不唯一或待上线时仍停在“本季已结束”，不猜剧。

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 单测 | PASS | `RelatedWorksTest` 10 项通过（唯一连续可播放判定、重复/跳季/待上线拒绝） |
| 全量 core 测试 | 1 项环境失败 | 317 项中仅既有联网探针 `Ep46DiagTest` 失败：`IOException: 内容请求失败（HTTP 444）`，与本次改动无关 |
| 编译 | PASS | `:app:compileDebugKotlin` BUILD SUCCESSFUL |
| lint / Release | PASS | `:app:lintVitalRelease :app:assembleRelease :app:bundleRelease` BUILD SUCCESSFUL |
| 签名与版本 | PASS | `aapt2` 读取 `versionName=1.1.42`、`versionCode=10142`；`apksigner` 证书 SHA-256 `403bddbe...13a5`，与已发布版本一致 |
| S621 覆盖安装 | PASS | `install -r` 返回 Success；`firstInstallTime` 仍为 `2026-11-22 15:03:54`，应用数据与登录态保留 |
| S621 预取下一季 | PASS | 播放《天策大唐》第 81 集（末集）时日志出现 `Next season ready series=7700828865601489944 title=天策大唐第二季` |
| S621 自动切季 | PASS | 第 81 集结束后日志出现 `Next season autoplay series=7700828865601489944 title=天策大唐第二季 episodes=117`，随后 `Playback first frame episode=1 ... elapsedMs=2545`，画面进入第二季第 1 集 |

设备输入均为 ADB 注入的方向键/OK/快进键，不是物理遥控器。本轮未遍历所有剧集的季信息，也未验证无下一季/多候选时的实机停留表现；这些分支由 `RelatedWorksTest` 覆盖。

产物 SHA-256：`app-release.apk` `1A5708DE72782925169CBA9D06C11D0ABF7EF7A65B9A8372771D3E5003EC39F7`；`app-release.aab` `E5D911C2365CFAC0E1834684A53107910AAFA02A4E6AFB517CF4E9D4F48F3653`。

## 2026-12-12 推荐降权、首屏缓存与预加载

| 项目 | 值 |
| --- | --- |
| 应用版本 | 1.1.43（versionCode 10143） |
| 设备 | JMGO S621，Android 13，1920×1080 |
| 输入方式 | ADB 注入方向键、OK 与顶部导航点击；不是物理遥控器 |

`1.1.43` 调整推荐页：本地观看历史只降权、不隐藏，按剧集 id 与季号不敏感标题族把看过的剧排到同批未看内容之后；首屏保存 24 小时元数据快照，冷启动先播缓存并在后台刷新在线批次；播放时并行解析后 2 条推荐详情并依次预热播放流，`DOWN` 切条可直接认领已准备流。

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| 推荐排序单测 | PASS | `RecommendationFeedTest` 覆盖已看降权不删除、跨季标题族降权、无历史保持原序、历史快照、账号页降权、缓存只存元数据、TV 默认首屏一轮即停 |
| app 单测 / 编译 | PASS | `:app:testDebugUnitTest`、`:app:compileDebugKotlin` BUILD SUCCESSFUL |
| 全量 core 测试 | 1 项环境失败 | 323 项中仅既有联网探针 `Ep46DiagTest` 失败：实时接口 `HTTP 444`，与本次改动无关 |
| lint / Release | PASS | `:app:lintVitalRelease :app:assembleRelease` BUILD SUCCESSFUL |
| S621 冷启动缓存 | PASS | 强停后启动并进入推荐页，日志出现 `Recommendation cached start items=...`，随后 `Recommendation start ... fresh=true` 在线刷新落地 |
| S621 首屏耗时 | PASS（改进） | Debug 冷启动首条首帧 7149ms；Release 1.1.43 覆盖安装后 5113ms，在线刷新约 11.8s 落地 |
| S621 连续预加载 | PASS | 日志连续出现 `Prepared recommendation ... episode=1 quality=1080P` |
| S621 预加载命中 | PASS | Debug 连续两次按 `DOWN`：`preloaded=true warmed=true`，首帧 672ms、724ms；Release 1.1.43 按 `DOWN` 首帧 982ms |

设备输入均为 ADB 注入的方向键与导航点击，不是物理遥控器。冷启动首条仍受上游详情与播放接口影响，缓存只保存元数据、不保存播放 URL；弱网、断网与真实遥控器连按未验证。

## 2026-12-15 详情/下一季静默重试与超时上限

| 项目 | 值 |
| --- | --- |
| 应用版本 | 1.1.50（versionCode 10150） |
| 设备 | JMGO S621，Android 13，1920×1080 |
| 输入方式 | ADB 注入方向键、OK、快进键；不是物理遥控器 |

用户反馈两件事：详情页出现“接口暂时没有响应，正在自动重试（第 N 次）”的界面，以及播放时频繁连接超时导致无法自动切到下一季。

### 根因

1. `detail()` / `related()` 没有任何单次超时上限，走共享 client 的 `callTimeout=45s`。`related()` 串行尝试三台主机，最坏 135s 才会换下一台，播放末集时预取下一季会长时间占住查询。
2. 下一季查询用 `runCatching { ... }.getOrNull()`，把“上游失败”和“没有下一季”混为一谈，一次失败就永久放弃，末集结束后停在“本季已结束”。
3. 详情页失败时直接渲染重试面板，每次重试都重建整页。

### 修复内容

- `ContentRepository` / `AppApiTransport`：详情网页、App 详情、相关作品每次尝试上限 10s（`CONTENT_CALL_TIMEOUT_MS`），与目录接口既有上限一致；不改变成功路径，不放宽播放预算。
- `ContentRetry`（core，新增）：1s / 2s / 4s / 8s / 15s 退避，上限 15s。
- 详情页：去掉重试面板和“立即重试”按钮，失败只在后台重试，界面保持“正在获取剧集…”加载态；按返回或离开即取消。
- 下一季：失败与“无下一季”分开处理，失败静默重试直到成功、换剧或离开；只有确定的“无下一季”才结束本季。

### 验证

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 单测 | PASS | `ContentRepositoryTest` 63 项、`ContentRetryTest` 2 项通过；新增用例断言 related 每次尝试 ≤10s、超时换下一台主机、三台全失败不写缓存且不伪装成“请求已取消”、详情网页超时仍回退 App 接口 |
| 全量 core 测试 | 1 项环境失败 | 340 项中仅既有联网探针 `Ep46DiagTest` 失败：`IOException: 内容请求失败（HTTP 444）`，与本次改动无关 |
| app 单测 / 编译 | PASS | `:app:testDebugUnitTest`、`:app:compileDebugKotlin` BUILD SUCCESSFUL |
| lint / Release | PASS | `:app:lintVitalRelease :app:assembleRelease` BUILD SUCCESSFUL |
| S621 覆盖安装 | PASS | `install -r` 返回 Success，签名证书 SHA-256 `403bddbe...13a5` 与已发布版本一致 |
| S621 Release 包冒烟 | PASS | 正式包装机后强停重启：`Home displayed cached=true elapsedMs=611`、`Playback first frame episode=2 ... elapsedMs=3295`，无崩溃、无重试界面 |
| 签名与版本 | PASS | `aapt2` 读取 `versionName=1.1.50`、`versionCode=10150`；`apksigner` 证书 SHA-256 `403bddbe...13a5`，与已发布版本一致 |
| S621 详情页无重试界面 | PASS | 打开《我竟是道祖之狩猎气运之子》详情页与播放页，全程未出现“接口暂时没有响应/立即重试” |
| S621 下一季失败后重试成功 | PASS | 第 126 集（末集）READY 后日志连续出现 `Next season retry in 1000ms/2000ms/4000ms (attempt 1/2/3) ... IOException: 剧集详情暂不可用`，第 4 次成功：`Next season ready series=7666041184548031550 title=我竟是道祖之狩猎气运之子第二季`。旧逻辑在第 1 次失败时即放弃 |
| S621 自动切季 | PASS | 末集结束后 `Next season autoplay series=7666041184548031550 ... episodes=127`，随后 `Playback first frame episode=1 ... elapsedMs=2406`，画面进入第二季第 1 集 |

### 未验证

- 详情页静默重试的**界面**未在实机触发：验证时上游在数秒内恢复，日志与单测覆盖逻辑，但“失败期间界面保持加载态”本身没有实机截图证据。
- 真实遥控器操作仍未验证（沿用历史结论）；本轮设备输入均为 ADB 注入。弱网/断网下两处链路的长期表现未验证。

产物 SHA-256：`app-release.apk` `DED9D5F072F0D831FC656535A19CB910F3989F0B74E3AF7913AC73AA5E2E9E6E`；`app-release.aab` `86B1D20F3E3683CFC18FFB9466B031665CD4319964323C18BF38EE8012D7AF24`。APK 已确认 `versionName=1.1.43`、`versionCode=10143`，v2 签名证书 `CN=HongGuo DuanJu TV`，SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`。S621 覆盖安装返回 Success，`firstInstallTime` 仍为 `2026-11-22 15:03:54`，应用数据与登录态保留。

## 2026-12-16 右键长按 2× 跨集保持并自动连播

| 项目 | 值 |
| --- | --- |
| 应用版本 | 1.1.50（versionCode 10150），Debug 包 |
| 设备 | JMGO S621，Android 13，1920×1080 |
| 输入方式 | ADB `sendevent /dev/input/event9 1 106 1/0`（JMGO Controller Keyboard，KEY_RIGHT）；不是物理遥控器 |

用户反馈：长按右键快进时，本集播完换到下一集也必须自动切过去；只要按键没松，下一集继续 2× 快进。

### 根因

1. `playEpisode()` 第一行调用 `endRightHold()`，任何切集都会取消长按并把倍速恢复成默认倍速。
2. 播放结束时自动连播只看 `library.autoNext` 设置，长按快进到片尾不会触发切集。
3. `rightHoldConsumed` / `rightHoldSpeed` 两个布尔在 `playEpisode` → `releasePlayer` → `onOpened` 的异步链路里会被清掉或重置，长按状态无法跨集。

### 修复内容

- `RightHold`（新增，纯 Kotlin 状态机）：`pressed` / `consumed` / `fastForwarding`，统一表达“按下 / 计时器已触发 / 正在 2×”。轻点仍结算 +10 秒，长按 500ms 进入 2×，松开才恢复。
- `MainActivity.playEpisode()`：不再取消长按，改为保留手势；新一集开流时 `setPlaybackSpeed(rightHold.speed(library.playbackSpeed))`，按键没松就继续 2×。
- `autoNextEnabled()`：自动连播/下一季的判定改为“设置已开 或 长按 2× 生效中”，长按快进到片尾自动进下一集；轻点不改变设置语义。
- 释放与收敛：`ACTION_UP` 在 `dispatchKeyEvent` 顶部统一结算（含播放失败/预览流期间按下的情况），避免 2× 卡住；离开播放器、播放失败、打开面板/侧栏、退到后台、转屏仍然取消长按。

### 验证

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| app 单测 | PASS | `:app:testDebugUnitTest` BUILD SUCCESSFUL，新增 `RightHoldTest` 12 项覆盖轻点结算、长按 2×、计时器过期、按键重复、切集保持、长按自动连播、取消手势 |
| Debug 构建 | PASS | `:app:assembleDebug` BUILD SUCCESSFUL |
| S621 覆盖安装 | PASS | `install -r` 返回 Success |
| S621 长按跨集 | PASS | 按住 KEY_RIGHT 约 75 秒不松：第 5 集播完自动进入第 6 集（`Right hold carried over episode switch: 2.0x` → `Right hold active on episode 6: playback speed 2.0` → `Playback ready episode=6 preloaded=true`），继续自动进入第 7 集，全程 2× |
| S621 松开恢复 | PASS | 松开后 `Right long-press released: playback speed 1.0` |

### 未验证

- 物理遥控器长按未验证；本轮为 ADB 注入持续按键。
- 长按跨季（本季末集 → 下一季第 1 集）未在实机触发；代码路径已覆盖（`startNextSeason` / 下一季重试守卫改用 `autoNextEnabled()`），但没有实机日志证据。
- 长按期间发生播放失败/切清晰度时的收敛只由单测与代码路径保证，未实机触发。

## 2026-12-16 快进悬浮提示改为半透明胶囊

| 项目 | 值 |
| --- | --- |
| 应用版本 | 1.1.50（versionCode 10150），Debug 包 |
| 设备 | JMGO S621，Android 13，1920×1080 |
| 输入方式 | ADB `sendevent /dev/input/event6 1 106 1/0`（MTK Smart TV IR Receiver，KEY_RIGHT）；不是物理遥控器 |

用户反馈：快进下方的悬浮提示样式要美化，背景增加透明度。原实现是系统 `Toast`，底板不透明且样式不可控。

### 修复内容

- 播放页内新增半透明胶囊 `speedHint`（背景 `argb(128,12,12,14)` 约 50% 透明、白色细描边、22dp 圆角、白色加粗 15sp 文字），替换快进/恢复两条系统 `Toast`。
- 位置：水平居中，顶部距屏幕 68% 高度，落在字幕带上方，不遮挡字幕；长按期间常驻（含切集），松开后显示“已恢复 N× 倍速”并在 1.4 秒后淡出。
- 离开播放器、播放失败时立即隐藏，不残留。

### 验证

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| app 单测 / 构建 | PASS | `:app:testDebugUnitTest :app:assembleDebug` BUILD SUCCESSFUL |
| S621 长按提示 | PASS | 按住 KEY_RIGHT 期间截图：底部居中显示“2× 倍速快进 · 松开右键恢复”，背景半透明、画面内容可见，位于字幕上方不遮挡 |
| S621 松开提示 | PASS | 松开后截图显示“已恢复 1× 倍速”，同样为半透明胶囊 |
| 长按跨集期间提示 | PASS | 按住约 25 秒跨到下一集，日志 `Right hold carried over episode switch: 2.0x` → `Right hold active on episode 70: playback speed 2.0`，提示保持显示 |

### 未验证

- 物理遥控器长按未验证；本轮为 ADB 注入持续按键。
- 提示淡出的动画过程未逐帧截图，仅确认了显示与隐藏两个状态。

## 2026-12-16 收藏页取消收藏后留在本页

| 项目 | 值 |
| --- | --- |
| 应用版本 | 1.1.50（versionCode 10150），Debug 包 |
| 设备 | JMGO S621，Android 13，1920×1080 |
| 输入方式 | ADB `input keyevent` 方向键 / OK / MENU；不是物理遥控器 |

用户反馈：收藏界面点"取消收藏"后会跳回主界面，应当留在收藏界面。

### 根因

取消收藏走 `quickActions` → `refreshLibraryCards(removed=true)`，它直接 `body.removeAllViews()` 重建网格。被移除的正是持有焦点的卡片，Android 于是把焦点交给第一个可聚焦的视图——顶部导航的"首页"按钮；而导航按钮的 `setOnFocusChangeListener` 是"聚焦即切换标签页"，于是页面被切到首页。

实机日志（临时插桩，验证后移除）：

```
DBG rebuild start tab=6 focus=7663425362340105241#345
DBG switchTab 6 -> 0 focus=nav:0
DBG rebuild removed tab=0 focus=nav:0#366
```

### 修复内容

- 新增 `rebuildCatalogGridInPlace()`：重建前先把焦点暂存到当前标签自己的导航按钮（同索引，不会触发切换），重建期间用 `rebuildingGrid` 屏蔽导航的聚焦切换，重建后把焦点交还给相邻卡片。
- `refreshLibraryCards` 的两处原地重建（移除卡片 / 云同步落地）都改用该方法。

### 验证

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| app 单测 / 构建 | PASS | `:app:testDebugUnitTest :app:assembleDebug` BUILD SUCCESSFUL |
| 修复前复现 | PASS | 收藏页对第一张卡片按 MENU → 取消收藏：界面跳回首页（导航"首页"高亮） |
| 修复后 | PASS | 同一操作后仍停在收藏页，被取消的卡片已移除，焦点落在相邻卡片上；连续两次操作结果一致 |

### 未验证

- 物理遥控器操作未验证；本轮为 ADB 注入按键。
- 取消收藏后列表为空（收藏夹清空）时的焦点落点未验证：此时没有卡片可聚焦，焦点会留在当前标签的导航按钮上。
- "删除观看记录""移出稍后看"等同样会移除卡片的路径共用该重建方法，逻辑上一并修复，但未逐项实机验证。

## 2026-12-16 发布 v1.1.51

| 项目 | 值 |
| --- | --- |
| 应用版本 | 1.1.51（versionCode 10151） |
| 设备 | JMGO S621，Android 13，1920×1080 |
| 输入方式 | ADB `input keyevent` 方向键 / OK / MENU、`sendevent /dev/input/event6`（KEY_RIGHT）；不是物理遥控器 |

本次发布包含三项：右键长按 2× 跨集保持并自动连播、快进提示改为半透明胶囊、收藏页取消收藏后留在本页。

### 发布门禁

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| core 单测 | 1 项环境失败 | 340 项中仅既有联网探针 `Ep46DiagTest` 失败：`IOException: 内容请求失败（HTTP 444）`；`core/` 自 v1.1.50 起无改动，v1.1.50 发布记录中同一项失败 |
| app 单测 | PASS | `:app:testDebugUnitTest` BUILD SUCCESSFUL（`RightHoldTest` 12 项） |
| 静态检查 | PASS | `:app:lintVitalRelease` BUILD SUCCESSFUL |
| Release 构建 | PASS | `:app:assembleRelease`、`:app:bundleRelease` BUILD SUCCESSFUL |
| 版本与签名 | PASS | `aapt2` 读取 `versionName=1.1.51`、`versionCode=10151`；`apksigner` 证书 `CN=HongGuo DuanJu TV`，SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与 v1.1.50 一致 |
| S621 覆盖安装 | PASS | `install -r` 返回 Success，`firstInstallTime` 仍为 `2026-11-22 15:03:54`，应用数据与登录态保留 |
| S621 正式包启动 / 播放 | PASS | 强停重启后 `Home displayed cached=true elapsedMs=608`，第 76 集 `Playback first frame ... elapsedMs=3585`，无崩溃 |
| S621 长按跨集 | PASS | 按住 KEY_RIGHT 约 23 秒：第 77 集播完自动进入第 78 集（`Right hold carried over episode switch: 2.0x` → `Right hold active on episode 78: playback speed 2.0`），松开后 `Right long-press released: playback speed 1.0` |
| S621 快进提示 | PASS | 按住期间截图：底部居中半透明胶囊「2× 倍速快进 · 松开右键恢复」，位于字幕上方 |
| S621 取消收藏留在本页 | PASS | 收藏页 MENU → 取消收藏后仍停在收藏页，焦点落在相邻卡片 |

### 未验证

- 物理遥控器操作未验证；本轮设备输入均为 ADB 注入。
- 长按跨季（本季末集 → 下一季第 1 集）未在实机触发。
- 收藏夹清空时的焦点落点未验证。

## 2026-12-16 快进提示改为顶部居中纯文字（v1.1.53）

| 项目 | 值 |
| --- | --- |
| 基线 | v1.1.52（versionCode 10152，tag `v1.1.52` / `748f32d`） |
| 发布版本 | v1.1.53（versionCode 10153） |
| 设备 | JMGO S621，Android 13，1920×1080，density 320 |
| 输入方式 | ADB 注入 `/dev/input/event6`（KEY_RIGHT 106）；未使用物理遥控器 |

样式迭代：

- v1.1.51 的半透明胶囊位于画面 68% 高度，用户认为太显眼。
- v1.1.52 改为底部居中的纯文字「▶▶ 2× 快进」，无底色无描边，白色 96% 加柔和阴影。
- S621 实测底部提示会压住偏低字幕（ep780 字幕白字约 y≈957–1025，提示文字约 y≈997–1027），
  因此按用户要求移到顶部居中。

最终样式保持 15sp 常规字重、无底色无描边、顶部 16dp 边距；松开右键后顶部显示
「已恢复 N× 倍速」，1.4 秒后淡出；底部 HUD 显示时不再强制清除提示。

### 验证

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| app 单测 / lint / Release 构建 | PASS | `:app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease :app:bundleRelease` BUILD SUCCESSFUL；`aapt2` 读取 `versionCode=10153`、`versionName=1.1.53` |
| core 单测 | 既有失败（非本次改动） | `:core:test` 341 项中仅 `Ep46DiagTest.probe` 因外部内容接口返回 HTTP 444 失败，另 12 项跳过；`core/` 相对 v1.1.52 无改动 |
| Release 签名 | PASS | `apksigner` 验证 v2 签名通过，证书 `CN=HongGuo DuanJu TV`，SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与 v1.1.51/52 一致 |
| S621 覆盖安装 | PASS | `adb install -r` 成功；`dumpsys package` 显示 `versionCode=10153`、`versionName=1.1.53` |
| S621 按住右键提示位置 | PASS | 18:07:59.942 日志 `Right long-press: playback speed 2x`；按住期间截图显示顶部居中纯文字「▶▶ 2× 快进」，无底色，底部字幕完整可见；提示保持在顶部并跨集继续（18:08:08.894 `Right hold carried over episode switch: 2.0x`，18:08:08.917 `Right hold active on episode 784`） |
| S621 松开右键恢复 | PASS | 18:08:14.039 日志 `Right long-press released: playback speed 1.0`；松开后截图顶部居中显示「已恢复 1× 倍速」，随后淡出 |

### 未验证 / 风险

- 物理遥控器操作未验证。
- 顶部提示与顶部第一行弹幕处于同一水平带；本轮播放的剧集弹幕为空，未实测两者叠加观感，但不遮挡底部字幕。

## 2026-12-16 连播预加载恢复（v1.1.54，10154）

- 基于 v1.1.53。优先准备下一集、上一集和后续两集。下一集轻量请求失败时，在缓冲充足时提前尝试一次正常取源。主片源可用时推迟可选网页请求。
- 运行 `:app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease :app:bundleRelease :core:test --continue`。app 52 项通过，lint 和两种签名产物构建通过。core 328 项通过、12 项跳过、1 项失败，整体命令返回 1。既有 Ep46DiagTest 在搜索时收到 HTTP 444。TvRhythmProbeTest 第 46 至 48 集均获得 1080P。
- APK v2 证书 SHA-256 与 v1.1.53 一致，AAB 通过 jarsigner 验签。
- S621 用 ADB 覆盖安装、注入按键，冷启动 775 ms。历史恢复第 837 集，首帧 2420 ms。暂停后发生一次 720P HEVC 硬解码错误，自动重启播放后续播出帧，日志确认解除失败记录。
- 19:26:35.148 第 838 集预加载失败，19:26:37.889 开始提前恢复，19:26:41.854 已准备好 1080P。随后 839、840 集也已就绪。保留第 837 集暂停状态，未测实际切入第 838 集的首帧耗时、长时间连播和物理遥控器。

## 2026-12-16 详情页缺失时加载分集目录（v1.1.55，10155）

- 基于 v1.1.54。详情页未提供剧集信息时，使用已有剧集卡片和独立分集目录，保留顺序，拒绝重复或无效的分集 ID。测试版实测目标剧返回 939 集，首集可读取视频。
- 运行 `:app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease :app:bundleRelease :core:test --continue`。客户端 52 项通过，lint、APK 和 AAB 构建通过。核心 330 项通过、12 项跳过、1 项失败，整体命令返回 1。与 v1.1.54 相同，Ep46DiagTest.probe 在搜索阶段收到 HTTP 444。
- APK v2 和 AAB 验签通过，证书与 v1.1.54 一致。jarsigner 提示自签名和无时间戳。
- S621 通过 ADB 注入暂停键，保留数据覆盖安装正式版，冷启动 815 ms。实测《帝归渔・惊澜第二季》从第 10 集 43.8 秒续播，首帧 3208 ms，第 11 集复用预加载，首帧 482 ms。正式包续播已有缓存，未清数据测试。未单独验收物理遥控器。

## 2026-12-17 下一集预解码与在途请求交接（v1.1.56，10156）

- 基于 v1.1.55。下一集预取命中时，除复用已预热片源外，还在缓冲充足且剩余网络带宽允许时，用独立 TextureView/ExoPlayer 预解码下一集首帧并暂停等待；切集直接接管该播放器，旧画面保持到新播放器上屏。
- 切集若命中仍在进行的下一集预取，直接接管请求结果；失败或取消时只回退一次正常打开。快速连切、返回后台或播放失败会通过请求序号/播放代次丢弃迟到结果，避免重复交接。
- 预解码播放器错误时自动关闭该优化并回退原路径；主片源进入缓冲时释放预解码播放器；热切时同步新视频帧率并保留右键长按倍速。

### 验证

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| app 单测 / lint / Release 构建 | PASS | `:app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease :app:bundleRelease` BUILD SUCCESSFUL；54 项客户端单测全部通过 |
| core 单测 | 1 项既有环境失败 | 343 项中仅联网探针 `Ep46DiagTest` 因外部内容接口返回 HTTP 444 失败，12 项跳过；`core/` 相对 v1.1.55 无改动 |
| 版本与签名 | PASS | `aapt2` 读取 `versionName=1.1.56`、`versionCode=10156`；APK v2 签名通过，证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与历史版本一致；AAB 已签名 |
| S621 覆盖安装 | PASS | `adb install -r` 返回 Success，`firstInstallTime` 仍为 `2026-11-22 15:03:54`，应用数据与登录态保留 |
| S621 冷启动 | PASS | 最终产物 `am start -W` TotalTime 532 ms；日志 `Home displayed cached=true elapsedMs=607` |
| S621 预解码就绪 | PASS | 最终产物第 422 集首帧 3898 ms；`Standby first frame episode=423` 后继续准备 424、425 |
| S621 手动下一集 | PASS | 最终产物 ADB 注入 `KEYCODE_MEDIA_NEXT`：422→423 `44 ms`（下一帧同步 `50 ms`），423→424 `52 ms`（`59 ms`）；均为 1080P、预解码命中 |
| S621 自动连播 / 快速回退 | PASS（同实现预发布构建） | 412→413 自动连播 `83 ms`（`89 ms`）；连续注入下一集时 419→420 在下一集尚未预解码，回退预加载片源首帧 `275 ms`，无卡死或重复交接 |
| S621 稳定性 | PASS | 全程无 `FATAL EXCEPTION`、无 ANR，`topResumedActivity` 保持为红果短剧 |

预发布迭代期间设备上还出现非本轮脚本注入的物理遥控器输入：417→418、421→422 等切集同样命中预解码（54–93 ms），右键长按 2× 自动跨集到 422 为 62 ms；期间出现一次 HEVC 解码失败，由既有静默恢复在约 1 秒内重启，无崩溃。最终产物只调整了预解码冷却时机，并重新验证了两次连续热切。

### 未验证 / 风险

- “0 等待”是体感效果，实际预解码交接仍需 44–93 ms（约 3–6 帧）完成换屏；若用户在下一集预解码完成前再次连点切集，会回退到预加载片源路径，本轮实测约 275–412 ms。
- 后台/取消交接回退已由代码审查与客户端单测覆盖，但本轮未单独在 S621 上构造“等待交接时 Home 后返回”的受控场景。
- 预解码需要同时占用两个硬件解码器；设备若在预解码阶段报错会永久回退本 Activity 的原播放路径。低端设备、弱网长时间连播和跨季预解码未验证。
- AAB 的 `jarsigner` 验签提示自签名、无时间戳及部分 Bundle 元数据条目差异；发布下载以已通过 v2 验签的 APK 为主。

产物：`app-release.apk` `7F9E84BA418D8E6E251CB8B4B45808C0A85C952480CF334A1ABB88E57F05DC8D`（3,027,815 字节）；`app-release.aab` `98B77329F54057B879DEE6B6B3681ECCCB7C58EA0D3DBB8E77AE3114B7314D95`（4,492,440 字节）。

## 2026-12-17 推荐双向缓存与连续换片（Debug，未发布）

Android TV API 30 x86 模拟器使用 ADB 注入按键，索引从 0 开始。客户端 56 项单测和 core 的 38 项相关测试通过。普通播放与推荐预览分别按当前模式最多保留 20 条待播视频，推荐窗口双向合计 20 条。解析模型缓存最多 20 条，单次接口仍最多附带 2 集。

| 场景 | 结果 |
| --- | --- |
| 缓存填充 | 首轮模拟器日志记录 `Prepared recommendation index=21 cached=20`。远端条目限速填充，未同时创建 20 个播放器。 |
| 快速往返 | 修正中间视频未出首帧即被淘汰后，连按 ↓↓↓↑↓，索引依次为 1、2、3、2、3，全部命中，最终首帧 189 ms。 |
| 跨页 | 从索引 3 连按 72 次 ↓、2 次 ↑，第 2 页加载后定位到 73，片名为《林玉娘传：携公婆出族致富》。从首批按键到冷加载出画约 5 秒。 |
| 双向命中 | 73 → 72 → 73，播放器报告首帧分别为 138 ms 和 183 ms，界面片名一致。 |
| 模式切换 | OK 后在正常播放中切至第 2 集，返回推荐后快速 ↑↓ 撤销未完成的切换，仍显示原剧。 |

模拟器使用 SurfaceView。S621 的 TextureView 预解码交接、物理遥控器和弱网下的连续换片仍需实机验证。

## 2026-12-17 v1.1.57（10157）播放优先与后台退避

本版包含推荐双向窗口和连续换片。优先读取批量解析结果，短时优先使用近期成功的播放通道。播放开始前不扩展推荐详情窗口，远端条目预热 512 KiB，相邻条目仍预热 2 MiB。起播缓冲阈值从 1 秒降至 0.5 秒，再缓冲仍为 4 秒。

| 检查 | 结果 |
| --- | --- |
| 构建与单测 | 客户端 57 项通过。最终代码的播放调度、移动片源、批量片源定向测试 21 项通过。lintVitalRelease、assembleRelease、bundleRelease 通过。 |
| 完整 core 测试 | 共 348 项，335 通过、12 跳过、1 失败。Ep46DiagTest.probe 在第 22 行搜索时收到 HTTP 444，尚未进入解析。搜索实现和该探针与 v1.1.56 一致，该版本也记录同一失败。TvRhythmProbeTest 第 46–48 集均返回 1080P。 |
| 安装验签 | APK v2 验签通过。AAB 通过 jarsigner 验签，有既有自签名、无时间戳和 Bundle 元数据读取差异警告。两份证书与 v1.1.56 相同。S621 使用 ADB 覆盖安装，已安装 APK 的 SHA-256 与本地一致。 |
| S621 续播 | ADB 注入暂停及确认键，冷启动 850 ms，缓存首页 774 ms。原剧第 1 集从 103540 ms 恢复，未命中缓存，解析 1520 ms、选流累计 1773 ms，首帧累计 4185 ms。与旧版不同剧集，不能直接推算整体提速比例。 |
| 自动连播 | 第 1 → 2 集预解码交接 77 ms，下一帧同步 81 ms。第 2 → 3 集交接 61 ms，下一帧同步 67 ms。 |
| 后台失败 | 22:57:46 和 22:57:55 远端第 10、11 集预取失败，暂停 60 秒。22:58:32 正常连续播放，22:58:59 再次预取失败后暂停 120 秒。观察期间无应用崩溃。 |

推荐快速换片的验证来自前一节模拟器测试。本轮未打断连续播放复测推荐页，未覆盖物理遥控器、所有片源及长时间弱网播放。

- APK SHA-256 `BE7CA04A70FEECCB7822E02ABB93A353078EE64C658143995D0E546DDD59DA08`
- AAB SHA-256 `AB301101CCDE17ABC7D3F7D0D710649E6F6BFE956CF31F246E203F9462306405`

## 2026-12-19 首页与历史观看记录 5 秒刷新（v1.1.59，10159）

- 首页“接着看”、历史页和“接着看”合集在前台显示时每 5 秒检查一次云端观看记录；其他页面保持原 90 秒同步间隔。
- 只有本机观看记录（剧集、分集、进度、完成状态、观看时间、整剧已看状态）实际变化时才重建首页卡片或历史网格；云端无变化时保留焦点与滚动位置，不重复加载封面。
- 本轮只处理观看记录刷新，没有修改推荐页的过滤、预加载或自动跳过逻辑。

| 检查 | 结果 |
| --- | --- |
| 客户端测试 / lint / Release APK | PASS：`:app:testDebugUnitTest :app:lintVitalRelease :app:assembleRelease` |
| Release AAB | PASS：`:app:bundleRelease` |
| 版本与签名 | PASS：`versionName=1.1.59`、`versionCode=10159`；APK v2 签名证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与历史版本一致；AAB 已签名 |
| Android API 30 模拟器 | PASS：保留数据覆盖安装成功，冷启动 `528 ms`；首页正常显示，历史页可切换；首次验证发现冷启动时本机库尚未加载导致崩溃，已加加载保护并复测无 `FATAL EXCEPTION` |
| 完整 core 测试 | 既有环境失败：348 项中 335 通过、12 跳过、1 失败；`Ep46DiagTest.probe` 在联网搜索阶段收到 HTTP 444，与 v1.1.57 记录的既有失败一致 |

### 未验证 / 风险

- S621 正由另一对话用于 v1.1.58 验证，本轮未覆盖安装到 S621，也未用真实登录账号观测 5 秒云端同步间隔；Android 模拟器未登录红果账号，只验证了启动、首页和历史页切换及无回归。
- 物理遥控器未验证；模拟器输入均为 ADB 注入。
- 5 秒一次的同步需要登录红果账号且网络可用；未登录时只读取本机记录。

- APK SHA-256 `91E5792755EEF0C7B2A03BA9E235BA42912EABABA7410370B40B7397B077B17A`
- AAB SHA-256 `FD5DC51C7E925393F921F2FFD767BC93FACED703F4793BA4048E6008A3100512`

## 2026-12-19 系列剧改名分季归组与冷启动同步保护（v1.1.60，10160）

### 修复内容

- 根因是“相关作品”里的真实系列季使用 `tag_info.text = 第N季`，同 IP 衍生剧使用 `tag_info.text = 同IP`；旧客户端只按标题去掉季号后的词干比较，导致《化身黄毛，冰川校花赖上我第四季》只显示第 4、5 季，改名的第 1–3 季被过滤。
- `RelatedWorks` 解析并保留官方明确季标签。当前剧始终保留；官方明确季标签的条目可跨标题归入当前系列；没有官方季标签的条目仍按标题词干兜底。`同IP` 衍生剧不会仅因 `season_index > 0` 被归入当前系列。同季重复项优先可播放、官方季标签、明确标题季号。
- `RelatedWorks.nextSeason()` 支持按官方明确季标签跨标题查找下一季，排除 `同IP`、待上线、非连续季和重复候选。
- `ContentRepository.seriesSeasons()` 在官方接口返回多个有效季时直接采用，不再要求季号必须连续为 `1..N`。
- `AccountController.refresh()` / `historySignature()` 增加本机库加载保护，避免已保存登录态在冷启动、本机库尚未加载完成时自动同步访问 `Library` 而崩溃。

### 验证

| 检查 | 结果 |
| --- | --- |
| 相关 core 单测 | PASS：`RelatedWorksTest` 17 项、`ContentRepositoryTest` 65 项全部通过 |
| 客户端单测 | PASS：`:app:testDebugUnitTest` 57 项全部通过 |
| lint / Release APK / AAB | PASS：`:app:lintVitalRelease :app:assembleRelease :app:bundleRelease` |
| 版本与签名 | PASS：`versionName=1.1.60`、`versionCode=10160`；APK v2 签名通过，证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与历史版本一致 |
| 完整 core 测试（此前运行） | 既有环境失败：350 项中 1 项失败、12 跳过；`Ep46DiagTest.probe` 联网探针失败，与 v1.1.57/v1.1.59 记录一致，非本次改动回归 |
| 实时接口验证 | PASS：第 4 季返回 5 季，第 1–3 季改名剧集分别归入第 1、2、3 季，第 5 季待上线；`同IP` 的《逆转黄毛》《晨晚之间》未混入。另验证《持械入宋》13 季、《伪人降临！我是全场唯一预言家》8 季正常 |
| S621 覆盖安装 | PASS：`adb install -r` 返回 Success，安装后为 `versionCode=10160`、`versionName=1.1.60`，`firstInstallTime` 保持 `2026-11-22 15:03:54` |
| S621 冷启动 | PASS：修复启动保护后 `am start -W` 为 `Status: ok / LaunchState: COLD / TotalTime 568 ms`，`topResumedActivity` 为红果短剧；`Home displayed cached=true elapsedMs=667`，自动同步成功，无 `FATAL EXCEPTION` |
| S621 目标剧系列列表 | PASS：搜索并打开《化身黄毛，冰川校花赖上我第四季》，详情页显示“已上线 4 季 · 1 季待上线”，列出第 1 季（全 260 集）、第 2 季（全 243 集）、第 3 季（全 227 集）、第 4 季（本剧，全 224 集）、第 5 季（待上线） |
| S621 第 1–3 季跳转 | PASS：依次进入第 1 季《穿成反派黄毛，冰川校花赖上我》（全 260 集）、第 2 季《穿成反派黄毛，冰川校花赖上我第二季》（全 243 集）、第 3 季《穿成反派黄毛，冰川校花赖上我第三季》（全 227 集），对应标签均显示“本剧” |

### 未验证 / 风险

- S621 的输入均为 ADB 注入按键与点击，未使用物理遥控器。
- S621 在完成 v1.1.60 验证后被并行任务覆盖安装了其他版本，因此未在同一份 v1.1.60 包上长时间复测；上述系列季与冷启动结果均为覆盖安装后至覆盖前的实机证据。
- 完整 core 测试的联网探针 `Ep46DiagTest.probe` 仍为既有环境失败，未作为本次回归门禁通过。

产物：

- APK：`app-release.apk`，3,031,196 字节，SHA-256 `57681BC03DF5679A0D41E6160B6DF17F31573592E3235DF31E8D73F3263B557B`
- AAB：`app-release.aab`，4,501,949 字节，SHA-256 `484D5A59A27EA899CBB426BDE5C199DCAD8015146ED817B17D95DCF41ADF8A0A`

## 2026-12-19 合并系列分季与推荐页即时换片（v1.1.62，10162）

### 合并范围

- 合并 `codex/series-group-release`（`67c4a5d`，系列剧改名分季归组与冷启动同步保护）与 `codex/instant-episode-switch`（`97e7afc`，推荐页即时换片、复用进行中分集请求、预解码下一帧、推荐窗口与播放通道刷新）。
- `97e7afc` 是另一对话最终保留的稳定基线；该对话未提交的播放器复用/快速队列实验补丁已回退，未进入本次合并或发布包。
- 统一默认版本为 `1.1.62`（versionCode `10162`），高于已发布的 `1.1.60`。
- 仅 `app/build.gradle.kts` 版本号发生合并冲突；`ContentRepository.kt` 自动合并后同时保留系列归组与播放通道修改，`AccountController.kt` 保留更完整的本机库加载保护。

### 验证

| 检查 | 结果 |
| --- | --- |
| 相关 core 单测 | PASS：`RelatedWorksTest` 17 项、`ContentRepositoryTest` 65 项、`RecommendationFeedTest`、`MobilePlaybackStreamSourceTest`、`StreamSchedulerLadderTest` 全部通过 |
| 客户端单测 | PASS：`:app:testDebugUnitTest` 62 项全部通过 |
| 完整 core 测试 | 既有环境失败：358 项中 1 项 `Ep46DiagTest.probe` 失败、12 项跳过，与 v1.1.57/v1.1.59 记录一致 |
| lint / Release APK / AAB | PASS：`:app:lintVitalRelease :app:assembleRelease :app:bundleRelease` |
| 版本与签名 | PASS：`versionName=1.1.62`、`versionCode=10162`；APK v2 签名通过，证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与历史版本一致 |
| S621 覆盖安装 | PASS：`adb install -r` 返回 Success；设备安装包 SHA-256 `4a5fde6097420153cfda952a658b5b983d93ae98aebf845105d4d863b4f25653` 与本地 APK 一致，`firstInstallTime` 保持 `2026-11-22 15:03:54` |
| S621 冷启动 | PASS：`Status: ok / LaunchState: COLD / TotalTime 607 ms`，首页正常，自动同步成功，无 `FATAL EXCEPTION` |
| S621 目标剧系列列表 | PASS：详情页显示“已上线 4 季 · 1 季待上线”，列出第 1 季（全 260 集）、第 2 季（全 243 集）、第 3 季（全 227 集）、第 4 季（本剧，全 224 集）、第 5 季（待上线） |
| S621 第 1 季 | PASS：进入第 1 季《穿成反派黄毛，冰川校花赖上我》并起播第 1 集，日志为 `series=7701272618401270809`、1080P |
| S621 第 1 季连播 | PASS：第 1 季连续自动连播第 15→18 集均命中预加载/预热/复用，首帧 `166–207 ms` |
| S621 第 2 季 | PASS：进入第 2 季《穿成反派黄毛，冰川校花赖上我第二季》，显示“第2季 · 本剧 · 全243集” |
| S621 第 3 季 | PASS：进入第 3 季《穿成反派黄毛，冰川校花赖上我第三季》，显示“第3季 · 本剧 · 全227集” |
| 推荐页即时换片 | PASS（另一对话提交的 `97e7afc` 基线及定向测试）：推荐窗口、进行中请求复用、预解码与播放通道刷新由 `RecommendationWindowTest`、`RecommendationFeedTest`、`MobilePlaybackStreamSourceTest`、`StreamSchedulerLadderTest` 覆盖；本轮合并版 Release 未重复做推荐页长时实机矩阵 |

### 未验证 / 风险

- S621 的输入均为 ADB 注入按键与点击，未使用物理遥控器。
- 推荐页快速换片的长时实机矩阵来自另一对话的 Debug 验证；本轮合并版 Release 实机重点复测了冷启动、目标剧第 1–3 季与第 1 季连续连播。
- 完整 core 测试的既有联网探针 `Ep46DiagTest.probe` 仍为环境失败，未作为本次回归门禁通过。

产物：

- APK：`app-release.apk`，3,045,160 字节，SHA-256 `4A5FDE6097420153CFDA952A658B5B983D93AE98AEBF845105D4D863B4F25653`
- AAB：`app-release.aab`，4,534,496 字节，SHA-256 `48792CC6063E946040D68CE7FDFE61E34B760B7AF1ED8E9F41CFD5DC3B1CF073`

## 2026-12-19 推荐页即时换片、缓存与刷新验收（v1.1.62，10162）

- 稳定基线：`97e7afc` 合入主线后由并行发布任务生成 v1.1.62；本任务未覆盖已有 tag/Release，S621 上安装的正式包已核对为 v1.1.62，SHA-256 与 GitHub Release 资产一致。
- 实测输入：ADB `input keyevent` 注入，不是物理遥控器；S621 上保留数据覆盖安装正式包。

| 检查 | 结果 |
| --- | --- |
| 正常节奏向下切换 | PASS：连续 6 次，间隔 2.5 秒；全部 `cached=true`、`hot=true`，首帧 230/496/227/346/635/425 ms（另一轮 221/470/416/302/358/240 ms） |
| 450ms 快速连按 | PASS：6 次按键均产生独立 `Preview frame`，目标索引连续且无重复；存在设备高负载下个别首帧延迟到 0.6–1.2 秒，未丢按键 |
| 向上回切 | PASS：首次向上回切 1731 ms，随后回切 176 ms；目标命中缓存、无重复视频 |
| 去重 | PASS：推荐页分页日志 `fresh/novel` 正常，预览序列无重复 series/video；`VIDEO_CACHE_LIMIT=20` 保持 |
| 顶部菜单再按刷新 | PASS（先前 Debug 构建）：`Channel refreshed tab=10 screen=player feed=true`，推荐流重新进入且不破坏去重状态 |
| 发布门禁 | 客户端单测、`lintVitalRelease`、`assembleRelease`、`bundleRelease` 通过；`core:test` 355 项中仅既有 `Ep46DiagTest.probe` 因外部内容接口 HTTP 444 失败，12 项跳过 |
| 正式包校验 | PASS：`versionName=1.1.62`、`versionCode=10162`；APK v2 证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`；设备 APK SHA-256 与 Release 资产 `4a5fde6097420153cfda952a658b5b983d93ae98aebf845105d4d863b4f25653` 一致 |
| S621 覆盖安装 | PASS：`install -r` 保留数据与登录态；安装后冷启动、推荐页进入、上下切换、快速连按均无 `FATAL` / `UninitializedPropertyAccessException` / `AcquireVdec` / 播放降级回退 |

### 未验证 / 风险

- 450ms 快速连按受硬件解码首帧与系统负载影响，个别行不是 200–400ms；按键不丢失、目标不重复，但“0 等待”只能按实测延迟描述。
- 首次进入推荐页仍需先解析首条视频；瞬间切换仅针对已解析缓存命中后的后续行。
- 物理遥控器未验证；以上按键均为 ADB 注入。
- 已有 v1.1.62 Release 由并行任务创建，本记录仅补充本任务在正式包上的验收，不修改该 Release 资产。

- 正式包 APK SHA-256 `4A5FDE6097420153CFDA952A658B5B983D93AE98AEBF845105D4D863B4F25653`（3,045,160 字节）
- 正式包 AAB SHA-256 `48792CC6063E946040D68CE7FDFE61E34B760B7AF1ED8E9F41CFD5DC3B1CF073`（4,534,496 字节）

## 2026-12-19 推荐页连按稳定性优化（v1.1.63，10163）

- 输入方式：S621 上使用 ADB `input keyevent` 注入，未使用物理遥控器。
- 修改边界：推荐页后台解析通道顺序、首播 READY 前的预热抑制、热切换信息面板延后、复用播放器作为 standby、按 key 的前台/后台解析槽。
- 保留边界：`VIDEO_CACHE_LIMIT=20`、推荐持久化与会话内去重、首页/历史 5 秒刷新、顶部菜单再按刷新、后台禁止 360P 降级、speculative 跳过 `mobile-v5`。

| 检查 | 结果 |
| --- | --- |
| 450ms 快速连按 | PASS：6 次按键均产生独立 `Preview frame`，目标索引连续且无重复，全程 `cached=true`、`hot=true`；首帧 221/380/613/355/613/777 ms |
| 缓存与去重 | PASS：翻页日志 `fresh/novel` 正常，预览 series/video 序列唯一，缓存上限保持 20 条 |
| 后台通道 | PASS：后台 speculative 改为按优先级逐档探测，避免多条 MP4 header 请求互相拖到超时 |
| 已知边界 | 极短时间连续翻到第 8 条后，设备带宽与解码器准备窗口可能使个别行 `cached=false` 并回退到 0.7–2.2 秒首帧；未吞键、未重复、未出现播放降级回退 |
| 客户端单测 / lint / Release 构建 | PASS：`:app:testDebugUnitTest` 62 项、`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` 全部成功 |
| core 单测 | PASS（除既有外部依赖）：`:core:test` 355 项中 354 项通过、12 项跳过；唯一失败为既有 `Ep46DiagTest.probe` 外部内容接口 HTTP 444 |
| 正式包校验 | PASS：`versionName=1.1.63`、`versionCode=10163`；APK v2 签名证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与历史版本一致；APK SHA-256 `CB39D69F49C1678165ADA0349E46C51B619E0EE5F0C6DC920387E7BEA2DCEC6B`（3,045,783 字节）；AAB SHA-256 `8725A9FC2DF1FC40CC05A8D33D3C8212ECFA9D9EC3D963DE399C7C3C099BBF65`（4,535,870 字节） |
| S621 覆盖安装 | PASS：`install -r` 成功，`versionCode=10163`、`versionName=1.1.63`，`firstInstallTime=2026-11-22 15:03:54`，应用数据与登录态保留 |
| 正式包切换复测 | PASS：6 次向下切换全部 `cached=true`、`hot=true`，首帧 450/515/594/618/500/527 ms；2 次向上回切均命中缓存并成功显示首帧；无重复 series/video、无吞键、无 `FATAL` / `UninitializedPropertyAccessException` |
| 投影仪 | 用户明确要求不关机；发布后保持设备开机 |

## 2026-12-19 历史多端同步与推荐页排除历史（v1.1.64，10164）

### 合并范围

- v1.1.63 从 `codex/instant-episode-switch` 发布后从未合入 main，且与 main 自 v1.1.51 分叉；直接 `git merge` 会在 `MainActivity.kt` 报 20 处冲突。
- 两侧其实都源自 `97e7afc` 且改动文件互不相交（main 侧：系列分季；v1.1.63 侧：推荐页换片），因此用 `--merge-base=97e7afc` 做三方合并：代码全部自动合并，只有本文件需要同时保留两侧记录。
- 合并后同时具备四组功能：main 的官方季标签分季归组、v1.1.63 的推荐页换片与 standby 复用、本分支的推荐页历史排除兜底与云端历史删除。

### 功能与验证

| 检查 | 结果 |
| --- | --- |
| 推荐页排除历史 | PASS（实机）：`Recommendation page=1..5` 每页 `raw=72` 且 `watchedDropped=26-32`、`fresh=0`，连续翻页 `dryPages` 递增；第 6 页出现未看剧后 `fresh=5`、`dryPages=0` |
| 「除非没视频了」兜底 | PASS（单测）：`historyGateReleasesWatchedRowsOnlyAfterTheCatalogRanDry`、`historyGateNeverReleasesTheSameDramaTwiceInOneVisit` 等 4 项覆盖扣押、仅在目录耗尽时回填、每剧每次访问最多回填一次 |
| 历史删除同步云端 | PASS（实机）：删除《穿书炮灰遇上黏人末世大佬》后本机立即消失，跨多个 5 秒同步周期与一次冷启动重启后均未复活，说明云端历史行已删除且回读不再返回 |
| 分季归组未回退 | PASS（实机）：《公路求生榜一第四季》详情页显示「已上线 4 季 · 1 季待上线」，第 1–5 季齐全 |
| 推荐页换片未回退 | PASS（实机）：连续向下换片正常出画，日志 `Cached prepared stream`、`Warmed recommendation` 生效 |
| 冷启动与云同步 | PASS（实机）：`Status: ok / TotalTime: 931 ms`，`auto sync history=499 favorites=23` |
| 客户端单测 / lint / Release | PASS：`:app:testDebugUnitTest` 62 项、`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` |
| core 单测 | 365 项中 1 项失败、12 项跳过；唯一失败为既有 `Ep46DiagTest.probe` 外部内容接口 HTTP 444，与本次改动无关 |
| 签名 | PASS：APK v2 证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与历史版本一致 |
| S621 覆盖安装 | PASS：`install -r` 成功，`versionCode=10164`、`versionName=1.1.64`，`firstInstallTime=2026-11-22 15:03:54`，应用数据与登录态保留 |

### 未验证 / 风险

- S621 输入全部为 ADB 注入，未使用物理遥控器。
- 手机端红果 App 的历史页面未人工核对；已确认云端历史行删除且 TV 重启后回读不再返回该剧。
- 云端「播放进度」侧无删除接口，已删除的剧可能仍有进度残留；本机墓碑会拦截，仅当云端出现比删除更新的记录时才放行同步。

产物：

- APK：`app-release.apk`，3,048,120 字节，SHA-256 `6920C663D69E7ACF4497286BD9F2A3E1747E774F8A2C16525B393EAB966D2088`
- AAB：`app-release.aab`，4,543,129 字节，SHA-256 `0D256204564EDEFFFF631B36C2C7102A945CB323FCB48F5ACF658502D9DA714E`

## 2026-12-20 官方系列 ID（series_group_id）分季判定（v1.1.65，10165）

### 逆向结论

| 通道 | 结果 |
| --- | --- |
| App 详情 `POST /novel/player/multi_video_detail/preload/v1`（v5 签名，两个 host） | 4 部剧全部 HTTP 200 + 0 字节；`is_multi_season` / `season_index` / `related_album_id` / `video_detail_list` 实测拿不到 |
| 相关作品 cell（`show_type=547` / `cell_name=相关作品`） | 正常；含 `series_id`、`season_index`、`tag_info.text`（`第N季` / `同IP`）、`content_type`、`episode_cnt`；整包无任何 group 字段 |
| 网站 `/detail?series_id=` 的 `_ROUTER_DATA` | `loaderData.detail_page.seriesDetail.season_info.series_group_id` —— 唯一可用的官方系列级 ID |

`series_group_id` 特性：gzip 后约 64 KB/页，CDN 忽略 Range；待上线季（`content_type=1007`）该页 404，拿不到 group。

### 判定规则

- 两边都有 group → 以 group 为唯一权威（覆盖标题词干与官方季标签）。
- 任一边缺 group（待上线 404、超时、未探测）→ 完全沿用原有标签/标题规则，不因缺 group 多显示或少显示。
- 只对「标签与标题判定不一致」的行探测（改名季、`同IP` 但词干相同），最多 4 页/次、并发、8 秒总预算、进程内缓存；无歧义剧零额外请求。

### 验证

| 检查 | 结果 |
| --- | --- |
| 改名季同 group 纳入 | PASS（实机）：《化身黄毛，冰川校花赖上我第四季》详情页「已上线 4 季 · 1 季待上线」，日志第 1–4 季 group 均为 `7704165302354856985` |
| 待上线季无 group 不被误删 | PASS（实机）：第 5 季 group 为空（网站 404），仍由官方 `第5季` 标签纳入 |
| 同 IP 异 group 排除 | PASS（单测）：词干相同但 group 不同的 `同IP` 行被剔除 |
| 无歧义剧零额外请求 | PASS（单测 + 实机）：《这个穿越有点不正经第一季》6 季全部 group 为 `-`，未发任何 `/detail` 探测 |
| 探测失败回退 | PASS（单测）：`/detail` 超时/无 group 时结果与改动前完全一致，单次预算 < 20 秒 |
| 自动连播口径一致 | PASS（单测）：`nextSeason` 与选季列表共用同一 group 权威 |
| 真实接口探针 | PASS：`SeriesGroupLiveProbeTest` 4 部剧，改名季 5 季、持械入宋 13 季均正确，耗时 1.0–5.0 秒 |
| core 单测 | 374 项中 1 项失败、14 项跳过；唯一失败为既有 `Ep46DiagTest.probe` 外部内容接口 HTTP 444，与本次改动无关 |
| 客户端单测 / lint / Release | PASS：`:app:testDebugUnitTest`、`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` |
| 签名 | PASS：APK v2 证书 SHA-256 `403bddbe570501bb7b1081df340d92f4750f8cda69231c563b1d1bd07a3f13a5`，与历史版本一致 |
| S621 覆盖安装 | PASS：`install -r` 成功，`versionCode=10165`、`versionName=1.1.65`，`firstInstallTime=2026-11-22 15:03:54`，应用数据与登录态保留；冷启动 753 ms，历史进度续播正常 |

### 未验证 / 风险

- S621 输入全部为 ADB 注入，未使用物理遥控器。
- 搜索页在 ADB 注入下联想项点击/确认不响应（收起软键盘后点击有效），疑为既有交互问题，与本次改动无关，未进一步排查。
- `series_group_id` 与官方 App 的 `related_album_id` 是否等价无法确认（App 详情空体）。
- 样本仅 3 个系列 + 约 12 部同 IP 剧，未做大规模统计。
- 待上线季无 group，其归组仍完全依赖官方 `第N季` 标签。

产物：

- APK：`app-release.apk`，3,049,686 字节，SHA-256 `BE87EB83AE9451998CEEE20E1DFFC07693EDED36BFAB6BD5E01BB90DB884CCFD`
- AAB：`app-release.aab`，4,547,134 字节，SHA-256 `A54920C2DA1292BA80CB9EB27963A28CF3EED27338C113C15F919630D8BB832D`

---

## 系列剧页（2026-12-21）

新增独立标签页「系列剧」（`TAB_AI_SERIES=11`）：只推荐横屏的 AI 短剧中的系列剧。

形态与「推荐」页一致：沉浸式视频流，直接播放，↑/↓换片、←/→切顶部频道，不是卡片列表。feed 播放状态机（队列、预取、播放、按键）是两个频道共用的单例，由 `feedTab` 记录当前服务哪个频道。

### 数据源判定（实测，非推断）

| 判定 | 依据 | 实测 |
| --- | --- | --- |
| AI 短剧 | 官方推荐流 `ai_usage_type == 1` | 该字段只出现在推荐流；网站 AI 分类页 800 行无此字段 |
| 横屏 | 官方推荐流 `vertical == false` | 网站 AI 分类页封面全为 640×914 竖版，封面比例不能当方向依据 |
| 系列剧 | 官方「相关作品」单元存在 `officialSeason` 且 `id != 当前剧` 的兄弟季 | 推荐流行 32 条横屏 AI 剧中 25 条命中（约 78%） |

排除的备选源：App `ai_series` landpage 通道虽有 `vertical` 字段且分页稳定（30 轮 539 行、116 条横屏、每轮约 0.5 秒），但抽查 48 条横屏行的「相关作品」单元**系列剧命中 0**，不能作为备用源。

### 验证

| 检查 | 结果 |
| --- | --- |
| core 单测（新增 `AiSeriesCatalogTest`） | PASS：14 项全绿，含“探测全失败不报空目录”“探测全答否才是诚实空目录”“超时不算已回答”“单个探测失败不影响已答行” |
| `:core:test` 全量 | 390 项中 1 项失败、14 项跳过；唯一失败为既有 `Ep46DiagTest.probe` 外部内容接口 HTTP 444，本分支未触碰该文件 |
| `:app:compileDebugKotlin` | PASS |
| `:app:lintVitalRelease` | PASS |
| `:app:assembleDebug` / `:app:assembleRelease` | PASS（R8 + 签名；签名材料经环境变量传入，未复制进 worktree） |
| 真实接口探针（一次性，已删除） | 归因探针 3 轮分别 12 / 11 / 14 条；轮次探针 4 轮 13 / 9 / 9 / 10 条 |

### S621 实机验证（Debug 包，ADB 注入按键）

首轮以卡片列表形态实测通过后，按用户要求改为直接播放形态并重测。

| 场景 | 结果 | 证据 |
| --- | --- | --- |
| 进入「系列剧」直接播放 | PASS | 点击导航项后进入 feed，无卡片网格；全屏横屏画面 + 底部片名/简介，顶部频道栏高亮「系列剧」 |
| 首批候选取数 | PASS | 日志 `tab/v1` → 2 轮 `cell/change` 续刷 → 16 次并行 `plan/v:version/` 季数探测；第 1 页 13 条 |
| 系列剧判定正确 | PASS | 徽标「共 12 季」与详情页「已上线 11 季 · 1 季待上线」合计 12 季一致；另一部「共 3 季」对应「已上线 2 季 · 1 季待上线」 |
| ↓ 换片 | PASS | `Recommendation requested index=1 cached=true`，`Adopt skipped index=0 hot=true`，热切换无卡顿 |
| 分页追加 | PASS | 第 2 页追加 8 部新剧，14 张卡片无重复 |
| ← 切到「推荐」再 → 回「系列剧」 | PASS | 源不串：推荐页 `raw=72`，回到系列剧 `raw=13`（AI 系列源） |
| 返回键 | PASS | 卡片上按返回焦点停在导航栏且页面数据保留，再按一次回首页 |
| 横屏 | PASS | 播放画面为 1920×1080 横屏 |

### 形态改造（卡片列表 → 直接播放）

- 引入 `feedTab`：feed 会话进入时从 `tab` 取值，加载态/错误态频道栏与取数点都跟随它。
- 系列剧频道使用独立的 `RecommendationQueue`，不读写推荐页的 `shownRecommendations` 持久化窗口（否则会把系列剧的剧写进推荐页的排除表，反之亦然）。
- 退出 feed 时重置 `feedTab`，`onResume` / `onConfigurationChanged` 的 `screen=="feed"` 分支重新从 `tab` 取值，不会把源切成另一个频道。
- 用户可见文案统一走 `feedLabel()`（「推荐」/「系列剧」）。
- 移除改造后失效的卡片模式分支（`showCatalog` 取数、`loadMore`、`catalogGrid`、`quickActions` 等）。

### 顶部标签栏（2026-12-21 追加）

- **位置跳动已修复**：feed / 播放器浮层标签栏原先硬编码 `dp(24)` 左右边距、`dp(16)` 顶边距，而目录页用屏宽 3.5% / 屏高 2.2%，所以从目录页进入「推荐」或「系列剧」时整条标签栏会左移约 19px、下移约 9px、左右各拉宽约 19px。现由 `navInsetHorizontal()` / `navInsetTop()` / `overlayChannelNavLayout()` 统一供两处使用。
- **去掉 logo 与「红果短剧」文字**，标签顺序改为 首页 → 系列剧 → 推荐 → 短剧 → 漫剧 → AI剧 → 搜索 → 榜单 → 收藏 → 历史 → 预约 → 设置；`switchPreviewChannel()` 的 ←/→ 顺序同步。
- S621 目录页（首页 / 短剧）、「系列剧」feed、「推荐」feed 三处标签栏坐标逐项完全一致：`首页 [81,33][224,97]` … `设置 [1699,33][1843,97]`。修复前对照：目录页 `首页 [305,33][429,97]`，feed `首页 [286,42][413,106]`。
- feed 内 ←/→ 切频道 PASS：`系列剧 raw=10/11`（AI 系列源）→ `推荐 raw=72`（推荐源），不串源。
- feed 内触摸点标签：加载完成后 PASS；加载中（黑屏加载壳）点击无响应，为既有行为，本次未改。
- logo 与「红果短剧」文字在标签栏内已不再出现（uiautomator 与截图均确认）。

### 已知问题与修复

- 早期探针出现连续 6 轮 0 产出。归因探针证明**不是数据源或 `PlaybackDeviceSession.shared` 的问题**，而是季数探测被限流时全部失败，被“探测失败即丢弃”规则吃光整页，最后抛出语义错误的 `NoNewRecommendationsException`（声称目录已空）。现已区分“未证实”与“已证伪”：探测全部失败时抛 `AiSeriesProbeUnavailableException`，界面显示可重试的失败态。
- 修正 `themeSlug` 跨标签泄漏：离开短剧/漫剧/AI 剧标签时清空，避免「AI系列」页把 AI 剧主题快照当成自己的占位内容。

### 未验证 / 风险

- S621 输入全部为 **ADB 注入**，未使用物理遥控器；长按、右键快进等手势未在 feed 形态下复测。
- feed 形态下「不在推荐中显示」无入口（该菜单挂在卡片长按上，feed 无卡片）；`library.hidden()` 过滤仍在取数时生效。
- 单页取数耗时 10–12 秒（推荐流首轮恒为 3 行且 `vertical=null`，必须靠续刷收集候选），首屏偏慢；探针约 2–3 秒/页（4 路并行）。
- 推荐流受上游风控影响，命中率会波动；已用诚实的失败态兜底，但未做长时间稳定性观测。
- 每页产出约 4–13 条，feed 会自动续页；未做长时间连播观测。

## 2026-12-21 目录标题空白、集数季数与稍后观看（v1.1.67，10167）

### 「查看全部」标题与卡片之间的大片空白

- **根因**：`catalogGrid()` 的合集标题用 `lp(0,-2)` 加进一个横向 `row()`。横向 `LinearLayout` 的高度是 `WRAP_CONTENT`，而宽度为 0 且没有 weight 的子视图会被压成零宽，每个字各自折行，标题行因此长到约 245px 却完全不可见。
- **修复**：标题宽度改为 `WRAP_CONTENT`，保持单行。
- **S621 证据（修复前）**：空的 `LinearLayout [67,123][1853,368]`（高 245），uiautomator 中查不到标题文字，卡片从 y=374 开始。
- **S621 证据（修复后）**：标题「接着看」`[67,123][220,198]`（高 75），卡片从 y=212 开始。

### 是否还有其他界面同样中招

- **静态排查**：全应用再无第二处「横向 `row()` + `lp(0,…)` 且无 weight」的写法，其余标题均用 `WRAP_CONTENT` 或 weight。
- **实机排查**：12 个标签页、详情页与搜索结果逐个量取标签栏到首张卡片的间距，均为 32–50px 的正常值，未发现第二个空白容器。
- **排查中的假阳性**：收藏与预约页一度量出 359px 间距，实为只量到文字节点（海报在文字上方）造成的测量误差，截图确认卡片紧贴标签栏，**不需要修改**。
- `showCollection()` 原先只有「接着看」一个调用点，本轮新增的首页「稍后观看」板块是第二个入口。

### 系列剧 / 推荐信息面板的集数与季数

- 标题与计数**同一行**：标题占剩余宽度并截断，计数靠右固定。S621 实测标题 `[80,907][1564,977]` 与计数 `[1596,920][1840,964]` 处于同一 y 带。
- **系列剧**：`Series.seasons` 由 `AiSeriesCatalog` 用官方「相关作品」单元 proven 后随行携带，并穿过详情请求（详情会重建 `Series`，否则季数会丢）。缓存快照必须与行的季数一致才可用，避免旧快照回一个 0。
- **推荐**：推荐载荷没有任何季数字段，因此只对**当前这一行**发一次 `related(id)` 探测，口径与系列剧一致（官方标注的第 N 季兄弟数 + 1）。结果按剧 id 缓存并随窗口裁剪；**不写** `Detail` 与 `Series.seasons`，否则会让已缓存详情全部失效、每次切行重新拉详情。
- 探测失败即「未证实」，面板只显示集数，不显示猜测的季数。
- S621 实测：系列剧「神算：开局拒绝女帝！」`共 212 集 · 共 5 季`；推荐「爱上老婆轻而易举」`共 111 集 · 共 2 季`，日志 `Recommendation seasons proven id=7715318460896529432 seasons=2`。

### 首页第二行「稍后观看」

- 板块固定渲染在「接着看」之后。队列为空时保留标题与提示文案，不会整块消失。
- S621 实测：板块标题 `[93,708][1849,760]`；从播放器侧栏加入的《朝夕至爱》回到首页后出现在该板块首位。

### 播放器侧栏的「收藏」「加入稍后观看」

- 两个**图标**按钮与剧名同一行、靠右，不带文字：标题行只有一行且属于剧名，状态改由图标的描边/实心与焦点描边表达，文字状态写在 `contentDescription` 里。
- 剧名占剩余宽度并截断，图标保持 34dp 方形不挤压。S621 实测图标 `收藏 [1716,45][1784,113]`、`稍后观看 [1796,45][1864,113]`，与标题 `[1056,44][1558,114]` 同一行。
- 焦点顺序与视觉一致：图标 → 页签 → 内容。S621 实测焦点链 第 77 集 → … → 第 62 集 → 61-120 → 第2季 → 选集 → 收藏图标，再按 UP 停在图标行不外跳。
- 点击后原地切换图标（描边 ↔ 实心）并保持焦点，不重绘面板。S621 实测 desc 由「已收藏，按下取消收藏」变为「收藏这部剧」、「已加入稍后观看，按下移出」变为「加入稍后观看」。
- 收藏仍走云端同步（`pushFavorite`）与更新监控；稍后观看只写本机队列。
- 同步把既有菜单文案从「稍后看」统一为「稍后观看」，并给系列剧页补上「不在推荐中显示」入口。

### 验证

| 检查 | 结果 |
| --- | --- |
| `:core:test` 定向（AiSeriesCatalogTest / LibraryIndexTest / LibraryBackupTest） | PASS |
| `:core:test` 全量 | 390 项中 1 项失败、14 项跳过；唯一失败为既有 `Ep46DiagTest.probe` 外部内容接口 HTTP 444，本分支未触碰该文件 |
| `:app:compileDebugKotlin` / `:app:assembleDebug` | PASS（签名材料经环境变量传入，未复制进 worktree） |
| `:app:lintVitalRelease` / `:app:assembleRelease` / `:app:bundleRelease` | PASS（R8 + 签名；versionName 1.1.67 / versionCode 10167；签名 SHA-256 `403bddbe…3f13a5` 与既往一致） |
| S621 实机（Debug） | PASS：空白修复、全界面排查、两个频道的集数季数、首页板块、侧栏图标与焦点链、图标到首页闭环 |
| S621 实机（Release 1.1.67） | PASS：首页「接着看 / 稍后观看」板块、系列剧 `共 179 集 · 共 2 季`、推荐 `共 112 集 · 共 5 季`、侧栏图标就位且状态切换正确 |

### 未验证 / 风险

- S621 输入全部为 **ADB 注入**，未使用物理遥控器。
- 推荐页季数探测每行一次签名请求（`related`），只针对当前行；上游风控或限流时该行不显示季数，面板退化为只显示集数，未做长时间观测。
- `relatedCache` 容量为 8，feed 来回翻行会淘汰旧条目，可能造成少量重复请求。
- 首页「稍后观看」板块最多显示 8 部，超出部分通过「查看全部」进入；未在超过 8 部的队列上实测该入口。

## 2026-12-24 播放取源修复（1.1.67 本地验证包，未发布）

S621 续播《父兄血染北关，我掌八十万雄兵第一季》第 20 集时，主通道返回 HTTP 200 空正文，网页备用源返回 403，公开 MP4 返回 404。旧版反复从 40 秒重试。按 fyworld/hongguoTV 提交 `9a54bbbe` 更新播放请求版本，保留详情请求的原配置。

| 检查 | 结果 |
| --- | --- |
| 在线取源 | 修复前第 19–21 集全部失败。修复后两轮均返回 1080P。第 20 集返回 HTTP 206，读取 131072 字节，第二轮新增的 MP4 文件头断言通过 |
| S621 覆盖安装 | 原包和本地验证包签名一致，安装后 APK 的 SHA-256 与构建产物一致，原安装时间和应用 UID 未变 |
| S621 续播 | ADB 注入确认键打开「接着看」，原视频 ID `7709385123254242366` 从 40000 ms 开始缓冲，3941 ms 出首帧，解码尺寸 1920×1080。另观察到第 24、25、29、31、32、35 集首帧。未做长时间连续播放验证 |
| 回归 | `:app:testDebugUnitTest` 62 项通过，`:app:lintVitalRelease` 和 `:app:assembleRelease` 通过。`:core:test` 376 项通过，14 项跳过，1 项失败。既有 `Ep46DiagTest.probe` 在搜索阶段返回 HTTP 444，未进入播放。独立的 `TvRhythmProbeTest` 记录第 46–48 集均取到 1080P |

## 2026-12-24 v1.1.68（10168）发布验收

本版包含上述播放修复。网页搜索返回 HTTP 444 时，客户端使用应用搜索接口，按关键词和内容类型保留翻页游标，独立展开同一结果内的各季。正常网页请求仍走原接口。

| 检查 | 结果 |
| --- | --- |
| 真实搜索和播放 | `Ep46DiagTest` 重新运行通过，搜索返回 8 条结果，目录 63 集，第 46 集取到 1080P。连播测试第 46–48 集均为 1080P |
| 定向联网验证 | 「总裁」第一页 6 条，第二页 18 条均为新增。增强搜索「满院亲戚全是上古大妖」返回 15 条。原故障剧第 19–21 集可取 1080P，第 20 集通过 MP4 文件头校验 |
| 完整回归 | `:core:test` 380 项通过、15 项跳过、0 项失败，`:app:testDebugUnitTest` 62 项通过。上述定向联网测试另行启用 |
| 构建与签名 | `:app:lintVitalRelease :app:assembleRelease :app:bundleRelease` 通过。APK v1、v2 分别验签通过，AAB 322 个非 META-INF 文件逐项核验通过，证书与旧版一致 |
| S621 正式包 | 同签名覆盖安装，设备 APK 哈希与构建产物一致。ADB 注入确认键，从第 21 集 2446 ms 续播，4662 ms 出首帧，1920×1080，第 22 集预加载成功。ADB 暂停后媒体会话位置 3280 ms。未用物理遥控器，未做长时间播放测试 |

- APK SHA-256 `bfdfd5c424450e6af904c9c2e5a26d8cbb27b8ee0a1f006de0b384d1e783e46e`
- AAB SHA-256 `59202fec787ae451079ec3e336985150550d1ee2c7fde405f8908e4e9c68cad0`

## 2026-12-25 上下集切换无黑屏、无加载界面（Debug 实机，未发布）

快速连按上下集时，接管（adopt）尚未出帧的预解码播放器会立刻隐藏旧视图，而新视图在旧视图
下层且还没渲染，于是露出黑屏；未预取时还会额外显示播放器加载圈。

修复内容：

- 接管预解码播放器时，把旧视图留在最上层，直到新帧提交（`showFirstFrame()`）才隐藏，并带
  4 秒安全超时；超时在每次切换时重启，避免上一次按键的超时提前清掉新切换保持的画面。
- 只有最新一次切换的回调才能释放保持帧，旧回调不得清掉新切换正在保持的画面。
- 切集（复用播放器）不再显示加载圈；推荐流翻页与加载下一页不再显示加载圈。

| 检查 | 结果 |
| --- | --- |
| 基线（`main` + 仅按键来源日志，Debug） | 4 次 ADB 注入下键、350 ms 间隔，命中 3 次 `adopted standby`。录屏（`-fps_mode passthrough` 精确时间轴）检出 3 段整屏纯黑：0.352 s / 0.421 s / 0.408 s，合计约 1.18 s |
| 修复版同条件 | 命中 3 次 `adopted standby`，`Handoff frame held` 保持 551 / 463 / 511 ms 后释放。录屏检出 0 段黑屏、0 帧加载圈 |
| 修复版密集连按 | 6 次下键、250 ms 间隔：0 段黑屏、0 帧加载圈 |
| 加载圈检测器标定 | 对确实拍到加载圈的旧录屏标出 258 帧，对上述修复版录屏标出 0 帧 |
| 回归 | `:app:testDebugUnitTest` 62 项通过；`:app:lintVitalRelease` 通过；`:app:assembleDebug` 通过 |
| S621 覆盖安装 | 同签名 `install -r`，设备 APK 哈希与构建产物一致，`firstInstallTime` 未变（数据保留） |

### 未验证 / 风险

- S621 输入全部为 **ADB 注入**（`deviceId=-1`），未使用物理遥控器。测试期间设备曾收到实体
  遥控器按键（`deviceId=5`），受污染的录制已丢弃，上述结论只来自按键来源可归属的录制。
- 加载圈这一半**不是**由本轮干净 A/B 证明的：基线与修复版在两次干净录制里加载圈都是 0 帧
  （切换走的是热交接 / 接管路径，本就不显示）。加载圈存在的证据来自那条混有实体遥控器按键的
  旧录制（播放器重建路径），因此「切集不再显示加载圈」目前只有代码改动与该旧录制为证。
- 未覆盖推荐流（沉浸式推荐页）上下翻与冷启动首集；冷启动首集仍会显示加载圈（复用播放器
  的切换不再显示）。
- 未做长时间连续播放与自动连播回归。
- 未发布。提交仅在任务分支 `codex/smooth-episode-frame`，`main` 未改动。

## 2026-12-25 v1.1.69（10169）发布验收

本版把上下集切换的接管交接改为「旧画面保持到新帧提交」，消除快速连按时的黑屏，并去掉切集与推荐流翻页的加载圈。

| 检查 | 结果 |
| --- | --- |
| 完整门禁 | `:core:test` 395 项通过、15 项跳过、0 项失败，`:app:testDebugUnitTest` 62 项通过，`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` 均通过 |
| 签名 | APK 的 v1（按 `--min-sdk-version 23` 判定）与 v2 均验签通过，证书 SHA-256 `403bddbe…07a3f13a5` 与旧版一致。AAB `jarsigner -verify` 退出码 0，322 个非 META-INF 条目全部在签名清单内 |
| S621 正式包 | 同签名 `install -r` 覆盖安装，`versionName=1.1.69`、`versionCode=10169`，设备 APK SHA-256 与发布产物一致，`firstInstallTime` 未变，观看数据保留 |
| 正式包切换录屏 | 4 次 ADB 注入下键、350 ms 间隔，第 80 集切到第 84 集，4 次均出首帧。录屏检出 0 段黑屏、0 帧加载圈 |
| 正式包密集连按 | 6 次 ADB 注入下键、250 ms 间隔，第 84 集切到第 90 集，命中 2 次接管预解码播放器，保持帧分别保持 275 ms 与 304 ms 后释放。录屏检出 0 段黑屏、0 帧加载圈 |
| 加载圈检测器标定 | 对确实拍到加载圈的旧录屏标出 258 帧，对两段正式包录屏标出 0 帧 |

- APK SHA-256 `b7cd4bc4c5fd7d29662348236b5c4a2233507aaad2410c9b6e8a212c5c6a48ed`
- AAB SHA-256 `93c1c0696df6ae44df6033d9dc52e6817657fde47af00edd0662729bba30826b`

### 未验证 / 风险

- S621 输入全部为 ADB 注入（`deviceId=-1`），未使用物理遥控器，也未做长时间连续播放与自动连播回归。
- 「切集不再显示加载圈」只有代码改动为证。干净 A/B 与本次正式包录屏走的都是热交接与接管路径，本就不显示加载圈。加载圈存在的证据来自更早那条混有实体遥控器按键的录制，对应播放器重建路径。
- 未在设备上覆盖推荐流（沉浸式推荐页）上下翻与冷启动首集，冷启动首集仍会显示加载圈。
- 另有两轮录屏作废。当时正好停在最后一集（第 96 集），下键被「已经是最后一集」拦下，没有发生切换，因此不计入结论。
- `:core:test` 在一次叠加 `--rerun-tasks` 的重跑里出现 1 项失败，即纯本地 mock 用例 `ContentRepositoryTest.seriesSeasonsResolvesGroupsOnlyForAmbiguousRowsAndCachesThem`，本分支未改 `core/`。该类单独重跑 70 项全过，随后按 Quick Card 原样重跑完整门禁为 395 项 0 失败。

## 2026-12-28 v1.1.72（10172）普通剧集切集不再闪现封面

### 根因

- 普通剧集切集、静默恢复或降级重试时，旧复用条件把 `recovering` / `playError` 判为不可复用，导致播放页重建 `PlayerView` 并插入全屏封面 `playbackPoster`。
- 首帧到达后，旧逻辑用 180 ms 淡出封面，且未解绑该 `ImageView` 的 `ArtworkLoader` 绑定；异步图片晚到可在淡出期间重新贴回封面。

### 修复

- 普通播放器只要仍在播放页且现有 `ExoPlayer` / `PlayerView` 存在，即使处于恢复或报错状态也复用当前播放器；推荐流继续沿用原有严格复用规则。
- 切集前先清理封面；只有无法复用、需要重建播放器时才创建封面和加载提示。普通剧集切集直接沿用最后一帧。
- 首帧到达后等待硬件帧提交再立即移除封面，并增加动画帧兜底；移除前取消动画、解绑单张封面的 `ArtworkLoader` 绑定、清空 drawable 并移除视图，避免异步图片晚到。
- 报错状态下的旧流不再写入 `previousStream` 缓存。新增 2 项 JVM 单测覆盖普通播放器恢复/报错态复用与推荐流严格复用规则。

### 验证

| 检查 | 结果 |
| --- | --- |
| 完整门禁 | PASS：`:core:test` 402 项通过、15 项跳过、0 失败/0 错误；`:app:testDebugUnitTest` 64 项通过、0 失败/0 错误；`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` 均通过 |
| 签名 | PASS：APK v1（按 `--min-sdk-version 23`）与 v2 均验签通过，证书 SHA-256 `403bddbe…07a3f13a5` 与旧版一致；AAB `jarsigner -verify` 退出码 0，322 个非 `META-INF` 条目全部在签名清单内 |
| 隔离模拟器 A/B | PASS：Android 15、1920×1080。基线 `1.1.71` 在报错态切集录屏中复现「上一帧 → 全屏封面」；`1.1.72` 正常切集和静默恢复均由上一帧直接进入新集，无封面/黑屏帧。首次进入与后台重建播放器仍显示封面，并在首帧后消失 |
| S621 正式包安装 | PASS：同签名 `install -r` 覆盖安装成功，`versionName=1.1.72`、`versionCode=10172`，`userId=10062` 与 `firstInstallTime=2026-11-22 15:03:54` 未变；设备 APK SHA-256 与发布产物一致 |
| S621 首次进入 | PASS：从首页「接着看」进入，按预期先显示封面，日志 `reused=false`、6039 ms 出首帧；逐帧确认封面直接切到视频，无黑屏 |
| S621 正常切集 | PASS：ADB 注入 `KEYCODE_MEDIA_NEXT`，日志 `Playback first frame episode=2 ... reused=true elapsedMs=785`；逐帧确认上一集直接切到下一集，无封面或黑屏 |
| S621 快速连续切集 | PASS：220 ms 间隔注入两次 `KEYCODE_MEDIA_NEXT`，第 1 集切到第 3 集；日志 `Playback first frame episode=3 ... reused=true elapsedMs=1372`，逐帧无封面或黑屏 |

- APK SHA-256 `1794b9589bfd103d5c04ee964a72c4b75dab347410d2b8adf8bf0d0050896bfe`
- AAB SHA-256 `adbeafb61cc135c0b0c0eb3c527673eb91979f5786006437cae5ad51c4a8de96`

### 未验证 / 风险

- S621 输入全部为 **ADB 注入**（含点击「接着看」和媒体键），未使用物理遥控器。
- 为避免断开无线 ADB，未在 S621 上主动断网复现恢复路径；该路径由隔离模拟器 A/B 覆盖。
- S621 按 HOME 后进程被系统回收，后台返回重建只在隔离模拟器验证；未在 S621 实机覆盖。
- 未在 S621 上覆盖推荐流上下翻；推荐流规则仅由 JVM 单测覆盖。
- 未做长时间连续播放、自动连播与更多 Android TV 型号/芯片组合回归。

## 2026-12-29 v1.1.73（10173）系列剧加载失败修复

### 根因

- 系列剧页首批候选同时发出 12 路 `related()` 探测，在 S621 上相互挤占签名接口，全部超时后抛出 `NoNewRecommendationsException`，界面显示「暂时没有新的推荐，请稍后再试」。
- 首批没有已证实系列剧时，续批逻辑会把 `sourcePage` 回退并与当前页号混用，导致重试时重复请求同一批候选。

### 修复

- `AiSeriesCatalog` 改为两组有界并发探测，共用 4 个 worker 和 10 秒总预算。先读官网 `series_group_id`，同一批共享官方剧组 ID 的候选直接判定为系列剧；其余候选再读 `related()`，以官方 `第N季` 兄弟集判定。
- 探测超时或失败时抛 `AiSeriesProbeUnavailableException`，提示重试，不再误报「没有新的推荐」；首批无已证实系列剧时明确请求下一批并推进 `sourcePage`。
- `MainActivity` 装配 `repository.seriesGroup(id)`；新增共享剧组、唯一剧组回退、失败不误报、续批翻页与总预算超时单测。

### 验证

| 检查 | 结果 |
| --- | --- |
| 完整门禁 | PASS：`:core:test` 与 `:app:testDebugUnitTest` 0 失败/0 错误；`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` 均通过 |
| 签名 | PASS：APK v1（按 `--min-sdk-version 23`）与 v2 验签通过，证书 SHA-256 `403bddbe…07a3f13a5` 与旧版一致；AAB `jarsigner -verify` 确认签名有效，仅因自签名证书链缺少 CA 而报 PKIX 警告 |
| S621 正式包安装 | PASS：同签名 `install -r` 覆盖安装，`versionName=1.1.73`、`versionCode=10173`，`userId=10062` 与 `firstInstallTime=2026-11-22 15:03:54` 未变；设备 APK SHA-256 与发布产物一致 |
| S621 系列剧入口 | PASS：连续三次进入「系列剧」均加载出剧集（page=1 raw=12、11、9），UI 显示「共 412 集 · 共 2 季」「共 381 集 · 共 4 季」「共 124 集 · 共 3 季」，无加载失败或重试面板 |

- APK SHA-256 `c0402b003a2b3f90822977bfddad6f5e529707310bd70431dd25346722b0b983`
- AAB SHA-256 `ae6efe0c83943e4cad0630c294346d92e88cee4376a4ceefb0bf2c726f3ecd31`

### 未验证 / 风险

- S621 输入全部为 ADB 注入（`input tap` / `keyevent`），未使用物理遥控器。
- 未做长时间连续播放、自动连播与更多 Android TV 型号回归。

## 2026-12-29 v1.1.74（10174）系列剧菜单打开加速与即开即播

### 根因

- 打开「系列剧」前无任何后台预热，每次进入都从 0 开始清空会话、同步攒满 12 条候选并等待全部 `series_group_id` + `related()` 探测完成，再串行拉取首部剧详情与播放流，起播等待明显偏长。

### 修复

- `RecommendationFeed.page` 新增按页指定 `target` / `roundsLimit` 重载；`RecommendationAiSeriesSource` 对首批及立即兜底批次（`page <= 2`）使用 `FIRST_PAGE_CANDIDATES = 2`、`FIRST_PAGE_MAX_ROUNDS = 2`，首轮拿到 2–4 条候选即刻单波并发探测；后续后台翻页维持满批 12 条。
- `MainActivity` 在首页启动后（延迟 300 ms）、后台静默预取及返回首页时静默预热系列剧第 1 页、首部可播剧详情与 1080P 播放流，解析完成即挂载并异步预读 2 MB；进入「系列剧」时直接消费预热结果或无缝衔接在途第 1 页请求，手动刷新清空预热重拉，进普通播放 / `onStop` / 低内存 / `onDestroy` 统一释放预热流。
- 新增 `RecommendationFeedTest.firstPageCanUseSmallerTargetAndRoundsLimitWhileLaterPagesStayFull` 单测。

### 验证

| 检查 | 结果 |
| --- | --- |
| 完整门禁 | PASS：`:core:test`、`:app:testDebugUnitTest`、`:app:lintVitalRelease`、`:app:assembleRelease`、`:app:bundleRelease` 均通过，0 失败/0 错误 |
| 签名 | PASS：APK v1（按 `--min-sdk-version 23`）与 v2 验签通过，证书 SHA-256 `403bddbe…07a3f13a5` 与旧版一致；AAB `jarsigner -verify` 确认签名有效，仅因自签名证书链缺少 CA 而报 PKIX 警告 |
| S621 正式包安装 | PASS：同签名 `install -r` 覆盖安装，`versionName=1.1.74`、`versionCode=10174`，`userId=10062` 与 `firstInstallTime=2026-11-22 15:03:54` 未变；设备 APK SHA-256 与发布产物一致 |
| S621 系列剧预热命中 | PASS：首页启动后 8 s 完成后台预热（`AiSeries warm ready ... quality=1080P items=2`）；点击「系列剧」命中预热（`AiSeries warm hit items=2 detail=true stream=true`），740 ms 出 1080P 首帧（`Playback first frame episode=1 preloaded=true warmed=true reused=false elapsedMs=740`），后台自动续拉第 2 页（`raw=4 fresh=4`） |

- APK SHA-256 `b2c17c7ca7f847df3f5880cccfbc21d3d942ec719961f7b8e7c41c93107b8050`
- AAB SHA-256 `779117781f03a616c78185d18f4d23eda06eb17defce5a9d2c176e1c396c521f`

### 未验证 / 风险

- S621 输入全部为 ADB 注入（`input tap` / `keyevent`），未使用物理遥控器。
- 未做长时间连续播放、断网恢复与更多 Android TV 型号回归。

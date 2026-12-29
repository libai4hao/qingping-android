# 工程交付状态

## 0.1.0 评审复核后的改动（2026-12-26）

- 修复 `MainActivity.horizontalPadding` 在 `Activity.attach()` 之前访问 `resources` 导致的启动 NPE。
- 跳过控件点击限制：最多向上 2 层祖先（含自身 3 层）、要求可用/可见/可点击、拒绝面积超过窗口 25% 的祖先容器。
- 广告点击归因改为只扫被点节点子树（≤30 节点），跳过/关闭类按钮显式排除。
- 扫描与点击前校验 `root.packageName`、候选节点 `windowId`。
- 文案匹配抽到 `SkipRules.kt`（纯 Kotlin），`text`/`contentDescription` 分别整串匹配，覆盖 `跳过5 / 跳过5s / 5s跳过 / 5秒跳过 / 5 | 跳过 / 跳过 > / skip in 5s` 等，修正 `跳过 登录`、`skip skip` 误/漏匹配；新增 JVM 单元测试 `SkipRulesTest`。
- 无障碍服务重构为状态机（IDLE / SPLASH / PASSIVE / WATCH_REDIRECT）：SPLASH 约 12 秒、按文本查找优先 + 650ms 节流全树回退 + 尾部补扫；PASSIVE 忽略内容变化，仅低频文本兜底；WATCH_REDIRECT 采用 200ms 前台窗口轮询执行返回，浏览器/商店不进静态包过滤列表。
- 桌面（HOME）包名加入包过滤与 `<queries>`，只处理其窗口切换事件，用于重置开屏会话；每次进入应用最多成功处理一次跳过（限定 SPLASH 会话；PASSIVE 低频兜底按 2 秒间隔 + 3 秒冷却可对后续插屏再次触发，0.1.7 修正口径）。
- 选中集合与摇一摇配置缓存到服务字段，收到更新广播时刷新，不再每个事件读 SharedPreferences。
- 新增按应用 opt-in 的“摇一摇自动返回”（默认关闭）。
- 界面：`ListView + BaseAdapter`，应用列表与统计在后台线程加载并缓存；去掉 `onCreate`/`onResume` 双渲染；处理 Android 15 edge-to-edge WindowInsets；启用弹窗与 README 补充 Android 13+ 侧载“允许受限设置”说明。应用列表带图标、按中文拼音排序（`Collator(Locale.CHINA)`，拉丁标签在后），新增搜索框（应用名/包名即时过滤，带 ✕ 清空）与「全部应用 / 已勾选」两个 Tab（切换 Tab 清空搜索词，含空态提示），过滤/匹配逻辑有单测 `AppFilterTest`。
- 数据库：`QingPingDb.get()` 单例；`record` 改为同事务 `INSERT OR IGNORE` + `UPDATE ... total = total + 1`（兼容 minSdk 23 的 SQLite 3.8）；游标 `use`；写入走后台单线程；应用列表与统计的 DB/包查询已移出主线程（仍有少量主线程 PackageManager 调用：首页版本号读取、服务读取配置时查询桌面/跳转目标）。
- release 启用 `minifyEnabled` + `shrinkResources`；JUnit 作为 `testImplementation` 依赖；已生成 Gradle Wrapper 8.9（`gradle-wrapper.properties` 中 `networkTimeout` 调到 60s）。
- 本机（Android SDK 35 + JDK 17）已验证：`SkipRulesTest` 5 个用例全部通过；`:app:assembleDebug` 编译成功；`:app:assembleRelease`（R8 + 资源压缩）编译成功。编译使用本机 Gradle 8.14.5 直接执行（Gradle 8.9 发行包下载超时，未用 Wrapper 实跑）；Debug 构建仅有 `AccessibilityNodeInfo.recycle()` 在 API 33+ 已废弃的告警，为兼容 minSdk 23 保留。
- **尚未完成真机验证**（本机未连接 Android 设备）。

## 建议首轮真机验收

1. 冷启动清屏不再崩溃；Android 15 设备上标题不被状态栏遮挡。
2. 冷启动目标应用，有可访问“跳过”控件时只触发一次，计数 +1（倒计时期间不重复点击/计数）。
3. 无跳过控件、正常主页、系统权限弹窗、登录页时不得乱点。
4. 带“广告”标签的信息流页面点正常控件，不应被判定为广告点击；点“跳过广告”本身不应触发跳转返回。
5. 点击明确广告 CTA 并打开浏览器/应用商店时，2.5 秒内只返回一次，计数 +1；点击广告 CTA 但跳到未监控的其他应用时不应乱返回。
6. 正常业务点击打开浏览器时，不应被误判；若发生，收紧该 App 规则并缩短/禁用跳转恢复。
7. 回桌面再进入目标应用，右上角位置规则仍生效；勾选 0 个应用时刷浏览器不触发服务处理。
8. 开启“摇一摇自动返回”的应用：开屏期无点击被拉起其他第三方应用时返回原应用并计数；未开启时不动作；点击过任意控件后不动作。
9. 重启设备后检查无障碍服务是否恢复；强行停止应用后不应尝试绕过系统停止状态。
10. 连续运行 30 分钟，检查 CPU、耗电、事件扫描频率及数据库计数一致性。
## 0.1.1 变更（2026-12-27：评审问题处理）

- 应用列表：图标 + 中文拼音排序（`Collator(Locale.CHINA)`）；搜索框（应用名/包名即时过滤，带 ✕ 清空按钮）；「全部应用（N）/ 已勾选（N）」Tab 切换（选中蓝色指示条，切换时清空搜索词）与分 Tab 空态提示；过滤逻辑抽为纯函数 `filterApps` 并补单测；旋转/重建后保留搜索词与当前 Tab。
- 性能：仅首次/手动刷新时重扫应用列表并加载图标，从其他界面返回不再重复扫包；勾选状态变化时不再触发多余广播；列表滚动位置随 Activity 重建自动恢复。
- 健壮性：旋转/字体缩放/分屏后恢复搜索词与筛选开关；系统浮层与输入法窗口不计入应用切换（WSC 忽略、WATCH_REDIRECT 与摇一摇轮询继续观察，不再中断开屏会话）。
- 隐私：服务与界面调试日志仅在 debuggable 构建输出，release 不打印界面文字。
- 版本：`versionCode 2` / `versionName 0.1.1`；`QingPingDb.onUpgrade` 补 TODO 迁移提示。（历史条目：TODO 注释已在后续版本移除，当前 `onUpgrade` 为正式的 v1→v2→v3 增量迁移。）

## 0.1.2 变更（2026-12-27：拦截日志页）

- 数据库升级到 `DB_VERSION = 2`：新增 `intercept_log(id INTEGER PK AUTOINCREMENT, package_name, app_label, kind, created_at)` 表与 `created_at` 索引；`onUpgrade(oldVersion < 2)` 只建新表，保留原有 `app_stats` 计数。
- `QingPingDb.record()` 保持原计数更新语义（`splash` → `splash_skipped + 1`；`redirect`/`shake` → `redirect_recovered + 1`），同一事务内追加一条日志并裁剪为最近 500 条（`MAX_LOG_ROWS`）；新增 `recentLogs(limit)`（按时间倒序）、`clearLogs()` 与 `InterceptLogEntry` 数据类。
- 新增拦截类型 `KIND_SHAKE = "shake"`：摇一摇自动返回单独记录为「摇一摇返回」，统计口径不变（仍计入 `redirect_recovered`）。
- 新增 `LogActivity`（`exported=false`，独立页面，edge-to-edge insets 处理）：标题、说明、刷新/清空日志按钮、ListView 列表（每条：类型着色标签 + 应用名，第二行时间 `yyyy-MM-dd HH:mm:ss` + 包名）、空态提示、清空二次确认；日志在 `ioExecutor` 后台查询；类型中文映射为纯函数 `interceptKindLabel` 并加单测 `LogKindTest`。
- `MainActivity` 在「拦截统计」区新增「查看拦截日志」入口按钮；版本升至 `versionCode 3` / `0.1.2`。
- 单测 `AppFilterTest` 9 + `LogKindTest` 2 + `SkipRulesTest` 5 = 16/16 通过；debug/release 构建成功（见构建产物日志）。
- 真机验证状态见下方「0.1.2 真机验证」小节（以实际执行结果回填）。

## 0.1.3 变更（2026-12-27：项目设计与页面优化 P0–P3）

按《2026-12-27-清屏-项目设计与页面优化方案.md》执行 P0 视觉基础 + P1 首页重构/统计页 + P2 日志页增强 + P3 拼音搜索（P4 服务拆分/git+CI 暂未做）。

- **公共 UI 层**：新增 `QingPingUi.kt`（色板 `QingPingColors`、`qpDp`、`Context.roundedBg`、`circleBg`、`applySystemBarInsets`、`qpText/qpPrimaryButton/qpOutlineButton/qpTextButton`、`interceptKindLabel/kindColor/kindSoftBg`）；`styles.xml` 的 `colorAccent` 与 `windowBackground` 统一为主色 / 浅灰底；首页、统计页、日志页共用，去掉重复的色板/按钮/insets 代码。
- **首页重构（MainActivity）**：固定头部（标题 + 右上「统计」「日志」入口、状态卡、圆角搜索条、全部/已勾选 Tab、空态/提示）+ 唯一可滚动列表 + 底部「刷新应用列表」与版本号；页脚统计区移除（迁至统计页）。状态卡显示服务圆点/监控数/最近一次拦截（来自 `GuardRuntime` 内存快照：状态机当前状态 + 最近动作时间/应用/类型，不落盘）/未启用两步引导。应用行改为整行点击勾选（右侧 CheckBox 仅作状态显示），名称与包名分层显示，摇一摇收进行尾「⋯」弹窗（未勾选时提示先勾选；已勾选且开启时行内显示「摇一摇」标签）。
- **统计页（StatsActivity，新，exported=false）**：总览卡（累计、开屏跳过/跳转返回/摇一摇返回、最近 24 小时日志条数）+ 按应用统计列表（图标、分项计数、最近时间）+「清空统计」确认（只清 `app_stats`，不动日志）。Manifest 注册 `StatsActivity`。
- **数据库 v3（QingPingStore.kt）**：`DB_VERSION = 3`，`app_stats` 新增 `shake_returned` 列；`onUpgrade(oldVersion < 3)` 执行 `ALTER TABLE ... ADD COLUMN ... DEFAULT 0`；`record()` 按 `splash / redirect / shake` 分别计入三列（`shake` 不再并入 `redirect_recovered`）；`AppStat` 增 `shakeReturned`，`allStats()` 读取新列；新增 `summary()`/`StatsSummary`（聚合 + 最近 24h 日志数）。历史数据不回溯拆分。
- **服务运行态（GuardRuntime.kt + AdGuardAccessibilityService）**：新增同进程只读快照对象，状态迁移处（SPLASH/IDLE/PASSIVE/WATCH_REDIRECT）与 `recordAsync` 成功后更新；不引入广播，首页 `onResume` 刷新。
- **日志页（LogActivity 重写 + LogFilters.kt）**：类型筛选 chip（全部/开屏跳过/跳转返回/摇一摇返回）、按日期分组（今天/昨天/yyyy-MM-dd，纯函数 `logDayLabel`）、每行带应用图标（后台查询时按包名缓存 `Drawable`）、空态区分「无任何记录 / 当前类型无记录」、筛选状态随重建保存；纯函数 `filterLogs`；返回/清空入口移到标题行。
- **拼音搜索（Pinyin.kt + MainActivity）**：`normalizePinyin` 纯函数把带声调拼音规整为全拼+首字母；`devicePinyinKeys` 在 API 29+ 用 `android.icu.text.Transliterator("Han-Latin")`，低版本返回空串退化为名称/包名匹配；`LaunchableApp` 增加 `pinyinFull/pinyinInitials`，`appMatchesQuery` 支持拼音全拼/首字母（仅字母数字查询）。
- **版本**：`versionCode 4` / `versionName 0.1.3`。
- **单测**：`AppFilterTest` 9 + `LogFiltersTest` 2 + `LogKindTest` 2 + `PinyinTest` 3 + `SkipRulesTest` 5 = 21/21 通过；debug 894,072 B、release 58,869 B 构建成功（2026-12-27 02:45）。
- **真机验证（2026-12-27 02:47–02:52，Android 17 / ColorOS 真机，设备由 0.1.1 覆盖安装到 0.1.3）**：全部通过，无崩溃（`AndroidRuntime:E` 无记录）。
  - 安装后启动：`loadApps: 119 apps with icons in 2552ms`；首页首屏布局正常（标题/统计/日志、状态卡、圆角搜索条、全部应用（119）/已勾选（1）、行高约 180px、行尾「⋯」、底部「刷新应用列表 / 清屏 v0.1.3」）。重装瞬间状态卡曾短暂显示「服务未启用」（系统尚未重新绑定无障碍服务），回桌面重进后恢复「服务已启用 · 监控 1 个应用」。
  - 搜索：`zh` 命中多个拼音含 zh 的应用（如 设置 shezhi、时钟 shizhong），`zhihu` 只命中知乎；✕ 清空后恢复全量列表。
  - 已勾选 Tab：仅显示知乎一行；行尾「⋯」弹窗（标题「知乎 · 摇一摇返回」+ 说明 + CheckBox + 取消/保存），勾选保存后 prefs `shake_packages` 含知乎且行内出现「摇一摇」标签，再取消保存后 prefs 清空、标签消失。
  - 整行点击：点阿里云盘整行 → prefs 变为 `{com.alicloud.databox, com.zhihu.android}`、状态卡「监控 2 个应用」、已勾选（2）、行 desc 变「已勾选，点击取消」；再点一次恢复仅知乎。
  - 数据库升级：设备原为 0.1.1（DB v1，app_stats 知乎 7 / 浏览器 1）→ 打开统计页触发 `onUpgrade`：`user_version=3`、`app_stats` 原有两行数据保留且 `shake_returned=0`、`intercept_log` 已建表；统计页显示「累计拦截 8 次 / 开屏跳过 7 · 跳转返回 1 · 摇一摇返回 0 / 最近 24 小时：0 次」与两行应用统计。
  - 日志页空态：标题行「‹ 返回 / 清空」、四个筛选 chip、「暂无拦截记录…」。
  - 拦截闭环：冷启动知乎 → 服务点击「跳过5」→ DB `app_stats` 知乎 total/splash 8，`intercept_log` 新增 `(1, com.zhihu.android, 知乎, splash, …)`；首页状态卡显示「最近：02:49 知乎 · 开屏跳过 · 当前空闲」；日志页显示「今天」分组 + 开屏跳过标签 + 知乎 + `02:49:09    com.zhihu.android`。
  - 日志筛选：跳转返回/摇一摇返回 → 「「xx」下暂无记录。」；开屏跳过/全部 → 显示该行。
  - 清空日志：确认后日志页回到空态，DB `intercept_log` 清空，`app_stats`（知乎 8 / 浏览器 1）不变。
  - 旋转：首页横屏状态保持（全部应用 119 / 已勾选 1 / 状态卡含最近动作），无崩溃；测试后已还原 `accelerometer_rotation=1 / user_rotation=0`。
  - 收尾状态：全部应用 Tab、空搜索、`target_packages={com.zhihu.android}`、`shake_packages` 空、无障碍启用；设备安装 0.1.3（versionCode 4）。
  - 已知小观察：首次加载应用列表耗时升至约 2.5s（119 个应用逐个取图标 + 拼音转写，仅首次/手动刷新时发生），暂不优化。

## 0.1.4 变更（2026-12-27：0.1.3 修改 review 与处理）

- 代码 review 发现并修复：
  1. `LogActivity` 的 `iconCache` 原在后台线程写入、UI 线程读取同一个 `HashMap` → 改为后台查局部 map、UI 线程 `putAll` 合并，消除跨线程读写竞争。
  2. `GuardRuntime.state` 在服务重连/销毁后可能残留旧状态（进程存活时重新启用服务会显示旧状态）→ `onServiceConnected` 与 `onDestroy` 重置为 `IDLE`。
  3. `StatsActivity` 缺少页面内返回入口（只能系统返回，与日志页不一致）→ 标题行左侧加「‹ 返回」。
  4. 日志页文案「最多保留 500 条」但查询默认上限 300 → `DEFAULT_LOG_QUERY_LIMIT` 改为 500 对齐。
  5. 首次加载 2.5s：`devicePinyinKeys` 每个应用都 `Transliterator.getInstance("Han-Latin")` → 改为进程内缓存共享实例；真机复测 119 应用首次加载 2552ms → 1993ms。
  6. 无障碍朗读：应用行已用 `contentDescription` 播报「应用名 + 勾选状态」，行内名称/包名子 TextView 未屏蔽会重复朗读 → 设为 `IMPORTANT_FOR_ACCESSIBILITY_NO`。
- 未处理（记录备查）：统计页/日志页入口按钮触控高度偏小（约 30–44dp，未到 48dp）仅影响手感；安装覆盖后首页首次刷新可能瞬时显示「服务未启用」（系统重新绑定无障碍服务时序，回桌面重进即恢复）；`AccessibilityNodeInfo.recycle` 在 API 33+ 已废弃（为 minSdk 23 保留）；30 分钟长时运行/耗电对比、原生信息流「广告」条目误判与 CTA→浏览器 2.5s 返回链路真机仍待补测；P4（服务拆分/git+CI）未做。
- 版本：`versionCode 5` / `versionName 0.1.4`；单测 21/21；debug 894,524 B、release-unsigned 59,077 B（02:53）。
- 真机（Android 17 / ColorOS）：安装 0.1.4 成功；首页 119 应用、首次加载 1993ms；统计页显示「‹ 返回 / 拦截统计 / 日志」，点「清空统计」弹确认框、取消后数据不变（累计 9 次）；点「‹ 返回」回首页；日志页正常打开无崩溃；`AndroidRuntime:E` 无记录；prefs 维持 `{com.zhihu.android}`、摇一摇空、无障碍启用。

## 0.1.5 变更（2026-12-27：0.1.4 代码评审问题处理）

对应《2026-12-27-QingPing-Android-0.1.4-代码评审报告.md》的 P1×4 / P2×4 / P3 各项；未改动的遗留项：P4（服务拆分与状态机抽纯函数）继续顺延（已在 0.1.6 完成）。

- **P1-1 多候选跳过**：新增纯函数 `SkipCandidatePolicy`（`rank`/`accepted`：显式广告特征 3 > 右上角位置 2 > 全树扫描时屏幕有广告标记 1 > 不接受 0）；`handleSplashEvent` 的文本查找与全树扫描都改为收集最多 `MAX_SKIP_CANDIDATES=8` 个**可见**候选（`findSkipCandidatesByText` 去重、`scanWindow` 返回候选列表），排序后逐个尝试，第一个被拒不再挡住后面的真正跳过按钮；`matchedSkipLabel` 补 `isEditable` 排除，与 `scanWindow` 对齐；`passiveLookupIfDue` 同样使用多候选（仍只认显式广告特征文案）。节点回收：未入选节点当场 recycle，入选节点由调用方 `recycleCandidates` 统一回收。
- **P1-2 点击归因扩圈**：`isSuspectedAdClick` 沿被点节点向上 ≤2 层祖先先检查跳过/关闭文案（任一命中即排除，祖先节点提前登记到 `ancestors` 保证提前 return 也回收），再在被点节点自身子树 + 面积 ≤半屏（`MAX_ATTRIBUTION_ANCESTOR_AREA_RATIO=0.5`）的祖先的限面子树（每棵 ≤30 节点、深度 ≤6）里找广告标记；超过半屏的滚动/整页容器不参与，避免回到整屏判定。
- **P1-3 跳转目标补全**：`queryRedirectTargets` 增加 `market://details?id=…` + BROWSABLE 查询（`<queries>` 新增 market intent），硬编码清单补齐华为/荣耀/小米/vivo/OPPO/应用宝/豌豆荚/三星商店及华为/vivo/OPPO/QQ 浏览器等；保留 `com.miui.packageinstaller`（安装确认页，广告触发安装流程时也返回）并注释说明。
- **P1-4 节流与摇一摇心跳**：SPLASH 的文本查找新增 200ms 节流（`TEXT_LOOKUP_THROTTLE_MS`），与全树扫描 650ms 节流分别计时，`scheduleTrailingScan` 按两项中较早到期者补扫，`trailingScanRunnable` 不再篡改 `lastScanAt`；`shakeRunnable` 在 `WATCH_REDIRECT` 期间只保持 200ms 心跳不做判定，Watch 结束回到 SPLASH 后继续生效。
- **P2-1 桌面确认健壮性**：`homeConfirmRunnable` 取不到活动窗口时重试 150ms×2 次（`HOME_CONFIRM_RETRY_MS` / `MAX_HOME_CONFIRM_RETRIES`），仍取不到则 `foregroundPackage=null` + `enterIdle()` 保守按已离开处理；取到后按 home / 仍停在原目标应用（保持现状）/ 其他已勾选应用（进入 SPLASH）/ 其他应用（IDLE）四分支处理；`enterSplash` / `enterIdle` 统一 `cancelHomeConfirm()` 清理 pending 标志与重试计数。
- **P2-2 服务生命周期**：`onServiceConnected` 先 `removeCallbacksAndMessages(null)` + `enterIdle()` + `foregroundPackage=null` 再加载配置，避免同实例重连残留旧状态/定时器；`onInterrupt` 改为 `enterIdle()` + 清 `foregroundPackage`。
- **P2-3 统计口径文案**：统计页「最近 24 小时：N 次」改为「最近 24 小时日志：N 条」，统计页/日志页清空确认文案说明该数字取自日志表（清空统计不影响、清空日志归零）。
- **P2-4 API<33 广播校验**：Manifest 声明 `com.qingping.guard.permission.INTERNAL`（protectionLevel=signature），API<33 注册 `targetUpdateReceiver` 时带该发送方权限；API 33+ 维持 `RECEIVER_NOT_EXPORTED`。
- **P3**：
  1. `MainActivity.updateFilterHint` 增加 `loading` 判定：恢复搜索词/已勾选 Tab 且列表尚在加载时先显示「正在读取应用列表…」，不再闪现「没有匹配/没有已勾选」空态。
  2. `QingPingUi.applySystemBarInsets` 底部取 `max(systemBars.bottom, ime.bottom)`（API 30+）；MainActivity Manifest 加 `windowSoftInputMode="adjustResize"`。
  3. `GuardRuntime` 改为单个 `@Volatile var lastAction: LastAction?` 不可变快照（data class），首页状态卡同步读取。
  4. 触控高度：`qpTextButton` `minHeight=48dp`，日志筛选 chip `minHeight=48dp`，首页 Tab 上下 padding 提到 14dp；Tab 容器改为 `isClickable/isFocusable/isSelected` + `contentDescription`（子 TextView 设为 IMPORTANT_FOR_ACCESSIBILITY_NO）以播报选中态；删除无调用的 `qpPrimaryButton`。
  5. 单测新增 `SkipCandidatePolicyTest`（3 个用例）与 `LogFiltersTest.dayLabelAcrossDstStillTodayYesterday`（美东夏令时 23h/25h 日）。
  6. 文档同步：README 版本/统计文案/SPLASH·PASSIVE·WATCH 描述/点击归因/日志页入口与能力/`<queries>` 表；`docs/ANDROID_PERMISSION_AND_LIMITS.md` 状态机与轮询说明；`Pinyin.kt` 过时注释（不再引用不存在的 `AndroidPinyin.kt`，说明 `Any?` 规避 API<29 类校验的原因）。
- **版本**：`versionCode 6` / `versionName 0.1.5`。
- **验证（2026-12-27，本机离线用缓存 Gradle 8.14.5 执行）**：`:app:testDebugUnitTest` 25/25 通过（AppFilter 9、LogFilters 3、LogKind 2、Pinyin 3、SkipCandidatePolicy 3、SkipRules 5）；`:app:assembleDebug` 成功（900,499 B）、`:app:assembleRelease`（R8 + 资源压缩）成功（61,333 B）。编译告警仅剩 `AccessibilityNodeInfo.recycle()` 在 API 33+ 的废弃提示（为兼容 minSdk 23 保留）。
- **尚未完成真机验证**（本机未连接 Android 设备）：重点回归——多候选跳过（含首个候选不可见/不可点场景）、信息流广告 CTA 点击→2.5s 返回、国内商店跳转返回、SPLASH 期间耗电/事件频率、桌面确认（回桌面再进同一应用仍进 SPLASH）、API<33 设备配置广播正常生效、软键盘弹出时列表底部不被遮挡、TalkBack 播报 Tab 选中态。

## 0.1.6 变更（2026-12-27：P4 服务拆分——纯函数状态机 GuardEngine）

对应《2026-12-27-QingPing-Android-0.1.4-代码评审报告.md》遗留的 P4（服务拆分 / 状态机抽纯函数）；仅结构重构，不改变既定行为与时序常量。

- **新增 `GuardEngine.kt`（纯 Kotlin，不依赖 Android API）**：持有全部会话状态（`state/resumeState/foregroundPackage/targetPackage/splashSince/splashHandled/clicksInSplash/shakeRecovered/lastLookupAt/lastScanAt/lastPassiveLookupAt/lastPassiveActionAt/watchOrigin/watchStartedAt/pendingHomeConfirm/homeConfirmRetries`）与配置（`Config`：selfPackage/selectedPackages/shakePackages/homePackages/redirectTargets/ignoredPackages）；时间由调用方以 elapsedRealtime 毫秒传入，对外只返回决策：
  - `onWindowStateChanged` → `Ignore / StartHomeConfirm / EnterIdle / EnterSplash`；`onHomeConfirm` → `Retry / EnterIdle / Keep / EnterSplash`；`onReenterSplash`（IDLE 兜底重进）；`onSplashTimeout`；
  - `splashCheckDue / markLookupAt / markScanAt / trailingDelayMs / markSplashHandled`（200ms 文本查找与 650ms 全树扫描分别节流及尾部补扫延迟）；
  - `planPassiveLookup / markPassiveAction`（2s 间隔 + 3s 动作冷却，冷却期内消耗间隔计时）；
  - `planClick / startWatchIfSuspected / onWatchPoll` → `Stop / Continue / PostStateChanged / PressBack / EnterIdle / EnterSplash`（含 2.5s 超时、回到 SPLASH/PASSIVE 的 12s 边界判定、忽略系统浮层、跳转目标/桌面/已勾选/其他应用分支）；
  - `onShakePoll` → `Stop / Continue / WaitWatch / PressBack / EnterIdle / EnterSplash`（opt-in、会话 0 点击、未处理、未恢复、12s 窗口；WATCH 期间只保持心跳；top 延迟读取）；
  - `onConfigUpdated`（取消勾选当前目标时回 IDLE 并清 foreground）、`reset`；
  - 状态机时序常量迁至 `GuardEngine.companion`：`SPLASH_WINDOW_MS / SHAKE_WINDOW_MS / TEXT_LOOKUP_THROTTLE_MS / SCAN_THROTTLE_MS / WATCH_REDIRECT_MS / PASSIVE_LOOKUP_INTERVAL_MS / PASSIVE_ACTION_COOLDOWN_MS / HOME_CONFIRM_DELAY_MS / HOME_CONFIRM_RETRY_MS / MAX_HOME_CONFIRM_RETRIES`；WATCH / 摇一摇的 200ms 轮询间隔常量（`WATCH_POLL_MS` / `SHAKE_POLL_MS`）和扫描上限仍留在 `AdGuardAccessibilityService.companion`（0.1.7 澄清）。
- **`AdGuardAccessibilityService.kt` 收敛为 Android 胶水层（1021 → 861 行）**：移除服务内状态字段与迁移分支；`readConfig()` 生成 `GuardEngine.Config`；`syncRuntime()` 将引擎状态映射到 `GuardRuntime.state`；`beginSplashSession()` / `beginIdle()` 统一清理/重排 Handler 定时器（桌面确认、尾部补扫、Watch、摇一摇、SPLASH 超时）；`watchRunnable` / `shakeRunnable` / `homeConfirmRunnable` / `splashTimeoutRunnable` 只执行引擎返回的决策（performGlobalAction、recordAsync、投递下一拍）；节点查找、点击、归因（`handleSplashEvent` / `scanWindow` / `isSuspectedAdClick` 等）逻辑保持不变；保留 WATCH / 摇一摇 / 桌面确认对 `activeWindowPackage()` 的延迟读取时机（`onWatchPoll` / `onShakePoll` 通过 `topProvider` lambda，守卫不满足时不读 `rootInActiveWindow`）。
- **新增 `GuardEngineTest.kt`（20 个 JVM 单测，无 Robolectric）**：覆盖窗口事件（忽略系统浮层/同包名、桌面延迟确认与瞬态桌面取消、桌面确认重试 2 次后保守 IDLE、确认停在目标/桌面/其他已勾选/其他应用四分支）、配置变更取消勾选、SPLASH 超时、文本查找/全树扫描独立节流与尾部延迟、进入新 SPLASH 重置节流与会话计数、PASSIVE 间隔与动作冷却、点击计数与 WATCH 期间不再归因、WATCH 超时回到 SPLASH/PASSIVE 的 12s 边界、WATCH 的 top 分类（忽略/原应用/自身/null/跳转目标/桌面/其他已勾选/其他）、摇一摇 opt-in 守卫（未开启/非 SPLASH/已点击/已处理/超 12s 不读 top）、摇一摇 top 分类与只返回一次、WATCH 期间仅心跳、IDLE 兜底重进与 PASSIVE 不重进、reset 清理全部状态。
- **文档同步**：README（版本 0.1.6、状态机位于 `GuardEngine`、测试与常量位置说明）；`docs/ANDROID_PERMISSION_AND_LIMITS.md` 补充 `GuardEngine` 职责边界；`PROJECT_STATUS.md` 本节。
- **版本**：`versionCode 7` / `versionName 0.1.6`。
- **验证（2026-12-27，本机离线用缓存 Gradle 8.14.5）**：`:app:testDebugUnitTest` 45/45 通过（AppFilter 9、GuardEngine 20、LogFilters 3、LogKind 2、Pinyin 3、SkipCandidatePolicy 3、SkipRules 5）；`:app:assembleDebug` 成功（908,957 B）、`:app:assembleRelease`（R8 + 资源压缩）成功（63,149 B）。编译告警仅剩既有 `AccessibilityNodeInfo.recycle()` API 33+ 废弃提示；行为与 0.1.5 等价；该次提交时未做真机验证，后续已补 0.1.6 真机验收（见下节）。

## 0.1.6 真机验收（2026-12-27，设备 `3d3426d2`）

方案：《2026-12-27-清屏-0.1.6-真机验收方案.md》；取证目录：`D:\Project\doc\vibe-coding-review\QingPing\evidence-0.1.6`（截图 + logcat 摘录）。设备：一加 PKG110，Android 17 / ColorOS `PKG110_17.0.0.105(CN01)`；从已安装的 0.1.4 覆盖安装 debug APK（0.1.6 / versionCode 7，`feb06cb` 构建），未卸载、未清数据。

### 结果汇总

| 项 | 结果 | 证据 / 说明 |
|---|---|---|
| A1 覆盖安装 | 通过 | `adb install -r` 返回 `Success`；`dumpsys package` 显示 `versionName=0.1.6`、`versionCode=7` |
| A2 升级后配置与无障碍 | 通过 | prefs 保持 `target_packages={com.zhihu.android}`、`shake_packages` 空；无障碍开关保持 1 且服务已绑定；服务进程 28414 存活 |
| A3 启动首页 | 通过 | 首页正常加载 119 个应用，状态卡「服务已启用 · 监控 1 个应用」；截图 `A3-home.png` |
| A4 版本号 | 通过 | 首页底部显示「清屏 v0.1.6」 |
| B1 冷启动进入 SPLASH 与跳过 | 通过 | 冷启动知乎：`re-enter SPLASH for com.zhihu.android after transient home event` → `splash: textLookup=[]`（约 200ms 间隔）→ `textLookup=[跳过3]` → `candidate=跳过3 ... accepted=true` → `clicked 跳过3`（15:08:02，进入约 0.34s）；另一次冷启动 `跳过5`（15:05:46）同样只点击一次；期间日志出现 `confirm home: top=com.zhihu.android, keep state=SPLASH`（瞬态桌面确认保持 SPLASH）。截图 `B1-splash-*.png`、日志 `B1-logcat.txt` / `B1b-launch.txt` |
| B2 同应用内窗口切换不重置 | 通过 | 12s 超时转 PASSIVE 后，点知乎底部「看山」再回「首页」：日志仅 1 条 `click pkg=com.zhihu.android state=PASSIVE suspected=false`，无新的 SPLASH/扫描日志（`B2-B4-passive.txt`、`B2-kanshan-clean.png`） |
| B3 回桌面确认与重新进入 | 通过 | 两次按 Home 均出现 `confirm home: top=com.android.launcher -> IDLE`（`B3-home.txt` 15:07:57、`B3b-home.txt` 15:08:34）；热启动重进知乎出现 `re-enter SPLASH` 与新一轮 200ms 文本查找（`B3c-reopen.txt`） |
| B4 12s 超时转 PASSIVE | 通过 | 15:08:02 进入 SPLASH 后，15:08:14 超时；之后上滑信息流无任何 `splash: textLookup` 日志（`B2-B4-passive.txt`、`B4-passive-feed.png`）；切到清屏首页状态卡显示「当前待命中」（`C-home-passive-stats.png`） |
| B5 点击归因→WATCH→返回 | 条件未触发（未验证） | 信息流点击自然广告位（中国移动横幅）被知乎应用内 `ShortContainerHostActivity` 打开，未产生 `TYPE_VIEW_CLICKED` 归因日志，未进入 WATCH；本轮未遇到能触发浏览器/应用商店跳转的疑似广告点击，未人为注入点击。该路径由 `GuardEngineTest`（WATCH 分支/超时/12s 边界）与 0.1.5 旧版本历史记录（浏览器跳转返回 1 次）覆盖，但 0.1.6 真机未新增实证 |
| B6 摇一摇返回 | 通过 | 首页「⋯」开启知乎摇一摇（prefs 确认 `shake_packages={com.zhihu.android}`）→ 进入知乎开屏 12s 内无点击（`textLookup=[]` 无 clicked）→ `am start` 切到系统设置 → 15:11:33.974 日志 `shake: top != com.zhihu.android during SPLASH, press BACK`，`topResumedActivity` 回到知乎；统计页变为「累计拦截 13 次 · 摇一摇返回 1」「最近 24 小时日志：4 条」，知乎行「摇一摇 1」（`B6-stats-after-shake.png`）；随后在「⋯」关闭摇一摇，prefs 恢复 `shake_packages` 空 |
| B7 配置广播与包过滤 | 通过 | 首页取消勾选知乎：prefs `target_packages` 变空、首页显示「监控 0 个应用」、已勾选(0) 空态（`B7-unchecked.png`）；此时启动知乎无任何 `QingPing` 日志（服务不再处理）；重新勾选后 prefs 恢复 `com.zhihu.android`，启动知乎重新出现 `re-enter SPLASH` 与文本查找（`B7-after-recheck.txt`）。附注：取消勾选瞬间首页状态卡仍显示上一帧「当前待命中」，重新回到首页后为「空闲」——状态卡只在 onResume / 本地勾选等操作时读取 `GuardRuntime` 快照，服务异步处理广播回 IDLE 后不会主动推送首页刷新；属 UI 刷新时机行为，非状态机错误（运行态已回 IDLE，随后重新勾选进入知乎走 IDLE→SPLASH 兜底路径可证） |
| B8 升级后重连防御 | 通过 | 覆盖安装后系统未解绑服务，首次进入知乎从 IDLE 正常进入 SPLASH，无旧状态/定时器残留日志 |
| C1 统计/日志文案与清空确认 | 通过 | 统计页显示「最近 24 小时日志：3 条」，与日志页 3 条记录（15:08:02 / 15:05:46 / 03:07:37）一致；「清空统计」弹窗文案含「页面上的『最近24小时日志』取自日志表，不随统计清空变化」，「清空」弹窗文案含「统计页的『最近24小时日志』取自日志表，会随之归零」；两次均点「取消」，数据保持 12 次/3 条不变（`C1-stats.png`、`C1-clear-stats-dialog.png`、`C1-stats-after-cancel.png`、`C1-logs.png`、`C1-clear-logs-dialog.png`） |
| C2 首页搜索/Tab/键盘 | 通过 | 搜索输入 `zhihu` 仅显示知乎（勾选态）；清空后切「已勾选(1)」仅显示知乎；输入法候选条弹出时底部「刷新应用列表」「清屏 v0.1.6」仍可见（当前 ColorOS 输入法为候选条形态，未出现整块键盘遮挡；`C2-search-keyboard.png`、`C2-checked-tab.png`） |
| C3 日志筛选 chip | 通过 | 点击「跳转返回」chip 显示「『跳转返回』下暂无记录。」空态，切回「全部」恢复 3 条；chip 触控正常（`C3-log-filter-redirect-empty.png`） |
| C4 统计/日志入口与返回 | 通过 | 首页「统计」「日志」可进入并在两页间通过「返回」正常回首页；无崩溃 |
| C5 多候选/归因扩圈/market 跳转 | 条件未触发（未验证） | 本轮自然场景未出现多候选/信息流疑似广告 CTA 跳转；未人为构造，由相关 JVM 单测覆盖 |
| D1 稳定性 | 通过 | 全程 `AndroidRuntime:E` 无记录，无 FATAL EXCEPTION / ANR；清屏进程 28414 存活且 `AdGuardAccessibilityService` ConnectionRecord 正常 |
| D2 无障碍与恢复 | 通过 | 结束时无障碍开关=1、服务仍绑定；prefs 恢复为 `target_packages={com.zhihu.android}`、`shake_packages` 空；手机已回桌面（launcher 前台）；删除 `/data/local/tmp/ui.xml` 临时文件 |
| D3 最终状态截图 | 通过 | `D-final-home.png`：服务已启用 · 监控 1 个应用 · 最近 15:11 知乎 · 摇一摇返回 · 当前空闲 · 清屏 v0.1.6 |

### 未验证 / 观察项

1. **B5 广告点击归因→WATCH→返回** 与 **C5 多候选跳过/归因扩圈/market 跳转** 本轮真机未自然触发，仅由 JVM 单测覆盖；建议后续遇到知乎开屏/信息流明确带「广告」标记的 CTA 时补记一次真机日志。
2. 测试过程中 `uiautomator dump` 会以 `com.android.shell` 窗口短暂切前台，被服务按「切到其他未监控应用」处理并回 IDLE，随后回到知乎会触发一次 `re-enter SPLASH`；这是测试工具干扰而非应用缺陷，后续真机自动验收避免依赖 uiautomator 采集界面文字。
3. 取消勾选当前监控应用时，首页状态卡文案在离开/重进首页前可能短暂停留在上一帧（例如「当前待命中」），运行态实际已回 IDLE；原因是状态卡只在 onResume / 本地操作时读取快照，服务异步处理广播后不会主动刷新首页；可作为后续小优化（服务回 IDLE 后主动通知首页刷新状态卡）。

## 0.1.7 变更（2026-12-27：代码与文档一致性检验问题处理）

对应 0.1.6 代码与文档一致性检验发现的 5 项实质不一致与若干口径精度项；无新功能。

- **代码**：
  1. `GuardEngine.planClick` 仅在 `SPLASH` / `PASSIVE` 返回 `evaluateAttribution = true`，`startWatchIfSuspected` 增加状态守卫（仅 `SPLASH` / `PASSIVE` 可进入 `WATCH_REDIRECT`）；修复 `IDLE` 下点击已勾选应用会误进 WATCH、超时后落入 `targetPackage = null` 的 PASSIVE 的边界。`GuardEngineTest` 新增 `idleClickIsNotAttributedAndNeverStartsWatch`（IDLE 点击不归因/不进入 WATCH；PASSIVE 仍可进入 WATCH 并回到 PASSIVE）。
  2. `AdGuardAccessibilityService.scanWindow` 对 `isEditable` 节点不再参与跳过标签（`text` / `contentDescription`）匹配，与 `matchedSkipLabel` 及文档“排除密码框/可编辑节点”对齐。
  3. `MainActivity` 启用无障碍服务弹窗文案“跳过/关闭”改为“跳过”，与实现一致（仅点击 `SkipRules.isSkipLabel`；关闭/close/× 等 `isCloseLabel` 只用于点击归因排除）。
- **文档**：
  - `README.md`：版本号 0.1.7；补充 IDLE 兜底重进 SPLASH；修正“每次进入最多成功点击一次”为 SPLASH 会话内一次 + PASSIVE 兜底受 2 秒间隔 / 3 秒冷却限制可对后续插屏再次触发；修正写入线程表述；明确拦截日志（SQLite）不保存页面文字、debug 构建 logcat 调试日志可能输出控件文案而 release 不输出；修正常量位置（`WATCH_POLL_MS` / `SHAKE_POLL_MS` 与扫描上限仍在 `AdGuardAccessibilityService.companion`）；补充“未启用时两步引导”的适用条件。
  - `docs/ANDROID_PERMISSION_AND_LIMITS.md`：`ACTION_CLICK` 只点击“跳过”控件（关闭类仅用于归因排除）；`TYPE_VIEW_CLICKED` 仅 SPLASH / PASSIVE 归因；补充 IDLE 兜底重进与 `TYPE_WINDOW_STATE_CHANGED` 也可触发 SPLASH 检查；跳转目标补安装器包名说明。
  - `PROJECT_STATUS.md`：修正 0.1.0 / 0.1.6 历史口径与 B7 状态卡刷新描述；补充 0.1.6 变更节与验收节的时序说明。
- **版本**：`versionCode 8` / `versionName 0.1.7`。
- **验证（2026-12-27，本机离线用缓存 Gradle 8.14.5）**：`:app:testDebugUnitTest` 46/46 通过（AppFilter 9、GuardEngine 21、LogFilters 3、LogKind 2、Pinyin 3、SkipCandidatePolicy 3、SkipRules 5）；`:app:assembleDebug` 成功（908,979 B）、`:app:assembleRelease`（R8 + 资源压缩 + lintVitalRelease）成功（63,177 B）。
- **尚未完成真机验证**（本轮未连接/操作真机设备）；0.1.7 仅调整状态守卫、扫描可编辑节点过滤与界面文案。

## 0.1.8 变更（2026-12-29：外部静态 review 复核与处理）

对应外部 review（静态审查，未编译/未跑单测/未上真机）的 P0/P1/P2 与架构建议；逐条核对代码后处理如下。

- **P0 收紧跳过文案，修复视频/播客“带数字跳过文案”误点（已确认并修复）**：
  - 复核说明：字面“快进15秒”本身不满足 `isSkipLabel` 整串匹配；真正会被误点的是 `跳过15秒 / 跳过 15 秒 / Skip 10s / skip in 5s` 等带数字/“秒”的跳过类文案——旧 `isExplicitAdSkip` 把“含数字/秒/skip in N”一律算作强广告特征，`PASSIVE` 会直接点击。
  - `SkipRules`：`EXPLICIT_AD_SKIP_REGEX` 收窄为 `跳过(?:开屏)?广告|skip\s*ads?`；`isExplicitAdSkip` 不再把数字/“秒”/`skip in N` 视为强广告特征；新增 `isPassiveSafe`（= `isExplicitAdSkip`，仅供 `PASSIVE` 使用）。`SPLASH` 阶段无广告字样的倒计时/普通跳过文案需满足右上角位置或全树扫描时屏幕有广告标记（`SkipCandidatePolicy` 规则不变，语义随 `isExplicitAdSkip` 收紧）。
  - `AdGuardAccessibilityService.passiveLookup` 改用 `isPassiveSafe`，日志字段由 `explicit` 改为 `safe`。
  - `SkipRulesTest`：调整强广告特征断言并新增 `passiveSafeOnlyAcceptsAdWordedSkipLabels`（`跳过15秒 / 跳过 15 秒 / Skip 10s / skip in 5s / 跳过5` 等反例均拒绝；`跳过广告 / 跳过开屏广告 / Skip Ad(s)` 通过；`快进15秒` 既不是跳过文案也不允许 PASSIVE 点击）。

- **P1-1 尾部补扫自我续排（已确认并修复）**：
  - 复核确认：`handleSplashEvent` 末尾在 `!due.lookupDue || !due.scanDue` 时继续 `scheduleTrailingScan`，文本查找 200ms 与全树扫描 650ms 节流相位错开后会交替续排，直到 12s 超时。
  - 删除 `GuardEngine.trailingDelayMs` 与服务 `trailingScanRunnable / scheduleTrailingScan / cancelTrailingScan`；改为 `GuardEngine.SPLASH_TICKS_MS = [150, 350, 600, 1000, 1500, 2200, 3000, 4000, 5500]` 固定稀疏时点表 + `nextSplashTickDelay(index, now)`。服务在 `beginSplashSession` 启动单链时点（`nextSplashTickIndex`），每个时点只调用一次 `handleSplashEvent`（仍受 200ms/650ms 节流约束）并排下一个固定时点，不因“某项未到期”续排；5.5s 后不再有补扫，只靠内容/窗口事件触发；`SPLASH` 超时/跳走/确认成功时取消。
  - `GuardEngineTest`：删除尾部补扫断言，新增 `splashFallbackTicksAreFixedSparseAndBounded`。

- **P1-2 `notificationTimeout="120"`（已按建议改为 0）**：
  - `accessibility_service_config.xml` 改为 `android:notificationTimeout="0"`，节流全部在应用内做（20ms/200ms/650ms 等常量与 `splashCheckDue`）。说明：AOSP 各版本/国产 ROM 对内容事件与窗口切换事件的通知节流/合并实现可能不同，本轮无法在真机对比，已列入真机对比待办。

- **P1-3 `performAction` 返回 true ≠ 跳过成功（已实现点击后复查与一次重试）**：
  - 服务新增 `PendingSkipClick` 与 `scheduleSkipClickVerify / verifyPendingSkipClick / confirmSkipGone`：点击受理后不立即 `markSplashHandled` / 记统计，约 300ms 后（`CLICK_VERIFY_DELAY_MS`）复查活动窗口：若窗口已不是该应用或活动窗口为空按已消失处理；否则用 `findAccessibilityNodeInfosByText` 复查同类跳过按钮（`SPLASH` 按忽略数字/空白后的同族标签匹配倒计时变化；`PASSIVE` 只认 `isPassiveSafe`）。仍在则最多再点一次（`retriesLeft` 1→0）；消失才记录 `KIND_SPLASH`，`SPLASH` 同时 `markSplashHandled` 并停止补扫；两次后仍存在（或再次点击未被受理）则不记统计，`SPLASH` 结束本会话尝试（`markSplashHandled`），`PASSIVE` 留待 3 秒冷却后的下一次低频查找。等待复查期间 `handleSplashEvent/passiveLookup` 不重复扫描或点击；进入新会话/IDLE/服务销毁时清除挂起复查。

- **P1-4 自己的点击进入归因（已确认并修复）**：
  - `clickSkipTarget` 在 `ACTION_CLICK` 返回 true 时调用 `engine.markSelfClick(elapsedRealtime)`；`GuardEngine` 新增 `lastSelfClickAt / markSelfClick / isSelfClickEcho`（窗口 `SELF_CLICK_IGNORE_MS = 500ms`，含边界，时钟回退不误吞；`reset` 清零）。`onViewClicked` 在 `planClick` 之前检查 `isSelfClickEcho`，命中直接忽略：不进入 WATCH、不增加 `clicksInSplash`、不取消摇一摇。新增 `GuardEngineTest.selfClickEchoIsIgnoredOnlyInsideWindow`。

- **P1-5 桌面包名过期（已修复）**：
  - `MainActivity.onResume` 新增发送 `ACTION_UPDATE_TARGETS` 广播（抽出 `requestServiceConfigRefresh()`，`notifyTargetsChanged` 复用）；服务收到后重读配置、最新默认桌面包、跳转目标与输入法并重设包过滤。首页从设置/其他界面返回时也会刷新配置，用户换默认桌面后回桌面可被识别。

- **架构：`ConfigProvider`（已拆出；副作用列表与 `UiNode` 节点操作抽象暂缓）**：
  - 新增 `ConfigProvider.kt`：集中 `QingPingPrefs` 读取、`queryHomePackages`（默认桌面 + `MATCH_DEFAULT_ONLY` 防 ColorOS FallbackHome 误判）、`queryRedirectTargets`（https/market + 兜底清单）、`enabledInputMethodPackages` 与 `SYSTEM_IGNORE_PACKAGES`；`readConfig()` 返回 `GuardEngine.Config`。
  - 服务改为 `ioExecutor` 后台读取配置后 `mainHandler.post { applyConfig }`，主线程不再做 PackageManager / InputMethodManager 查询；连接瞬间先把包过滤收窄到自身占位，配置到达后 `applyPackageFilter()` 生效；移除服务内旧 `readConfig / queryActivities / queryHomePackages / queryRedirectTargets` 与常量。
  - **暂缓并记录**：(a) `GuardEngine` 改为返回 `Effect` 列表由服务统一执行（当前决策类 + 服务执行结构已有 23 条引擎单测，改动面大且需真机回归，留待独立重构轮）；(b) `SkipFinder / ClickExecutor / AdAttribution` + `UiNode` 抽取（B5/C5 仍缺真机覆盖，先保持可用的 Android 实现，待真机样本补齐后再拆并补 JVM 单测）。不引入协程、DI 或 Compose。

- **P2 首页加载（已实现名称先行 + 图标异步 LruCache）**：
  - `LaunchableApp` 移除 `icon` 字段（测试构造同步更新）；`queryLaunchableApps` 只取标签、拼音键并按拼音排序，不再预取 119 个图标；日志改为 `loadApps: N apps (names only) in Xms`。
  - `MainActivity` 新增 `LruCache<String, Drawable>(128)` 与 `iconLoading` 并发集合；`AppAdapter.getView` 命中缓存直接显示，未命中调用 `requestIcon(pkg)` 在 `ioExecutor` 后台取图标，完成后 UI 线程刷新（已销毁/结束时跳过）。`onDestroy` 仍关闭线程池。真机降幅待实测。

- **版本**：`versionCode 9` / `versionName 0.1.8`。
- **验证（2026-12-29，本机离线用缓存 Gradle 8.14.5）**：`:app:testDebugUnitTest` 49/49 通过（AppFilter 9、GuardEngine 23、LogFilters 3、LogKind 2、Pinyin 3、SkipCandidatePolicy 3、SkipRules 6）；`:app:assembleDebug` 成功（914,500 B）；`:app:assembleRelease`（R8 + 资源压缩 + lintVitalRelease）成功（65,121 B）。编译告警仍仅 `AccessibilityNodeInfo.recycle()` API 33+ 废弃提示。
- **尚未完成真机验证**：本轮未连接/操作真机；需真机确认 `notificationTimeout=0` 前后点击耗时与扫描次数、点击 300ms 复查/重试在真实广告上的表现、自点击回声过滤是否影响正常点击归因、首页图标异步加载的首屏耗时与滚动体验、默认桌面切换后的回桌面识别；B5/C5 仍为历史未触发项。

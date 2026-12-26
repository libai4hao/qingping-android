# 工程交付状态

## 0.1.0 评审复核后的改动（2026-12-26）

- 修复 `MainActivity.horizontalPadding` 在 `Activity.attach()` 之前访问 `resources` 导致的启动 NPE。
- 跳过控件点击限制：最多向上 2 层祖先（含自身 3 层）、要求可用/可见/可点击、拒绝面积超过窗口 25% 的祖先容器。
- 广告点击归因改为只扫被点节点子树（≤30 节点），跳过/关闭类按钮显式排除。
- 扫描与点击前校验 `root.packageName`、候选节点 `windowId`。
- 文案匹配抽到 `SkipRules.kt`（纯 Kotlin），`text`/`contentDescription` 分别整串匹配，覆盖 `跳过5 / 跳过5s / 5s跳过 / 5秒跳过 / 5 | 跳过 / 跳过 > / skip in 5s` 等，修正 `跳过 登录`、`skip skip` 误/漏匹配；新增 JVM 单元测试 `SkipRulesTest`。
- 无障碍服务重构为状态机（IDLE / SPLASH / PASSIVE / WATCH_REDIRECT）：SPLASH 约 12 秒、按文本查找优先 + 650ms 节流全树回退 + 尾部补扫；PASSIVE 忽略内容变化，仅低频文本兜底；WATCH_REDIRECT 采用 200ms 前台窗口轮询执行返回，浏览器/商店不进静态包过滤列表。
- 桌面（HOME）包名加入包过滤与 `<queries>`，只处理其窗口切换事件，用于重置开屏会话；每次进入应用最多成功处理一次跳过。
- 选中集合与摇一摇配置缓存到服务字段，收到更新广播时刷新，不再每个事件读 SharedPreferences。
- 新增按应用 opt-in 的“摇一摇自动返回”（默认关闭）。
- 界面：`ListView + BaseAdapter`，应用列表与统计在后台线程加载并缓存；去掉 `onCreate`/`onResume` 双渲染；处理 Android 15 edge-to-edge WindowInsets；启用弹窗与 README 补充 Android 13+ 侧载“允许受限设置”说明。应用列表带图标、按中文拼音排序（`Collator(Locale.CHINA)`，拉丁标签在后），新增搜索框（应用名/包名即时过滤，带 ✕ 清空）与「全部应用 / 已勾选」两个 Tab（切换 Tab 清空搜索词，含空态提示），过滤/匹配逻辑有单测 `AppFilterTest`。
- 数据库：`QingPingDb.get()` 单例；`record` 改为同事务 `INSERT OR IGNORE` + `UPDATE ... total = total + 1`（兼容 minSdk 23 的 SQLite 3.8）；游标 `use`；写入走后台单线程；主线程不再做 DB/包查询 IO。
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
- 版本：`versionCode 2` / `versionName 0.1.1`；`QingPingDb.onUpgrade` 补 TODO 迁移提示。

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

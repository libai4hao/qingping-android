# Android 广告拦截权限与边界

## 推荐技术路径

第一版采用 AccessibilityService 作为唯一核心能力，以事件驱动为主，并以小状态机组织。状态机（`IDLE / SPLASH / PASSIVE / WATCH_REDIRECT` 的迁移、节流计时、桌面确认重试、跳转/摇一摇轮询判定）实现为纯 Kotlin 类 `GuardEngine`（不依赖 Android API，时间由调用方以 `elapsedRealtime` 传入，JVM 单测 `GuardEngineTest` 覆盖）；`AdGuardAccessibilityService` 只负责读取配置快照与包过滤、无障碍事件入口、节点树扫描/点击/归因，以及按引擎返回的决策调度 Handler 定时器和执行返回/记录等副作用（勾选/摇一摇偏好与桌面、跳转目标、输入法包名查询集中在 `ConfigProvider`，由服务后台线程读取后写入引擎快照；首页 `onResume` 会发配置刷新广播，以覆盖默认桌面切换）：

1. `TYPE_WINDOW_STATE_CHANGED`：识别进入已勾选应用（进入 SPLASH，约 12 秒窗口）与外部跳转；桌面包名也列入包过滤（只处理其窗口切换事件，不读取桌面内容），用于判断离开目标应用并重置会话。桌面事件延迟 300ms 用 `rootInActiveWindow` 确认（覆盖冷启动瞬态桌面事件）；确认时取不到活动窗口会再重试 150ms×2 次，仍取不到则保守按“已离开”处理，避免下一次进入同一应用被当成同包名窗口变化。另有 IDLE 兜底：`onAccessibilityEvent` 在 IDLE 下收到已勾选应用的窗口/内容事件且活动窗口确为该应用时，调用 `GuardEngine.onReenterSplash` 重新进入 SPLASH，覆盖冷启动时桌面事件把会话误置 IDLE 的情况。
2. `TYPE_WINDOW_CONTENT_CHANGED`（以及目标应用自身的 `TYPE_WINDOW_STATE_CHANGED`）：仅在 SPLASH 窗口内检查跳过控件（先按 200ms 节流做 `findAccessibilityNodeInfosByText("跳过"/"skip")`，未命中/被接受条件拒绝时再按 650ms 节流全树遍历，最多 260 节点/深度 18；另有固定稀疏补扫时点表 `SPLASH_TICKS_MS`，每个时点只触发一次节流检查、不自我续排，5.5 秒后只靠事件触发；`notificationTimeout="0"`，节流在应用内做）；两条路径都收集最多 8 个可见候选（排除密码框/可编辑节点），按「强广告特征（文案含“广告/Skip ad(s)”）> 右上角位置启发式 > 全树扫描时屏幕有广告标记」排序后逐个尝试。PASSIVE 阶段忽略内容变化事件，只保留约 2 秒一次的低频文本兜底（只认强广告特征文案，带数字/“秒”的普通跳过文案如“跳过15秒 / Skip 10s”不点击）。
3. `TYPE_VIEW_CLICKED`：在勾选应用中识别疑似广告点击（仅在 SPLASH / PASSIVE 状态做归因，IDLE 与 WATCH_REDIRECT 不归因；按钮跳过动作后 500ms 内忽略自身 `ACTION_CLICK` 触发的点击回声，不做归因、不计入用户点击、不取消摇一摇）。沿被点节点向上最多 2 层祖先检查并显式排除跳过/关闭类按钮；广告标记在被点节点自身子树与面积不超过半屏的祖先的限面子树（每棵 ≤30 节点、深度 ≤6）里查找；不使用“整屏出现广告二字 + 任一可点控件被点”的宽泛判定。
4. `AccessibilityNodeInfo.ACTION_CLICK`：点击可访问的“跳过”控件（`SkipRules.isSkipLabel`，其中 PASSIVE 仅接受 `isPassiveSafe` 的强广告特征文案；关闭/close/× 等 `isCloseLabel` 仅用于点击归因排除，不会作为点击目标）；最多向上 2 层祖先，拒绝面积超过窗口 25% 的祖先容器，点击前校验 `root.packageName`、`windowId` 与 `isVisibleToUser`。返回 true 只表示动作被受理：约 300ms 后复查同类跳过按钮是否消失，消失才 `markSplashHandled` 并记统计；仍在则最多再点一次，仍不消失不记数。
5. `GLOBAL_ACTION_BACK`：判定广告点击后从 SPLASH / PASSIVE 进入 WATCH_REDIRECT（约 2.5 秒），每 200ms 轮询一次前台窗口包名（不改 `packageNames`，避免漏事件）；命中浏览器/应用商店候选包名时执行一次返回，随后回到 PASSIVE 或（仍在开屏窗口内）SPLASH。跳转目标 = 能处理 `https` VIEW 的浏览器 + 能处理 `market://` 的商店（`<queries>` 声明 https 与 market 两个 BROWSABLE intent）+ 常见国内浏览器/商店/安装器包名硬编码兜底。

包过滤只包含「已勾选应用 + HOME 桌面 + 自身包名占位」；浏览器/应用商店候选包名不进入静态过滤列表（浏览器包名通过 https intent、商店包名通过 market:// intent 查询并合并常见包名清单）。一个应用都没勾选时过滤器只含自身包名，而不是空数组（空数组等于监听所有应用）。

为 200ms 轮询说明：只有 `WATCH_REDIRECT`（≤2.5s）与按应用 opt-in 的摇一摇返回（SPLASH 窗口内 ≤12s）会轮询 `rootInActiveWindow`；两者都不改 `serviceInfo.packageNames`，避免动态改过滤器造成事件丢失的时序竞态。

可选能力：按应用开启的“摇一摇自动返回”，仅在 SPLASH 窗口内、本次进入 0 点击且前台切到其他第三方应用时执行一次返回；桌面、systemui、权限控制器、拨号等系统包已排除。WATCH_REDIRECT 期间摇一摇轮询只保持心跳、不做判定，Watch 结束回到 SPLASH 后继续生效。

## 为什么不以其他权限作为主方案

### SYSTEM_ALERT_WINDOW

普通应用悬浮窗适合显示提示，不适合做可靠的全屏透明触摸拦截。Android 12 起对不可信悬浮窗触摸穿透有明确限制。AccessibilityService 的 `TYPE_ACCESSIBILITY_OVERLAY` 属于受信任无障碍窗口，可用于后续窄区域触摸盾，但必须用已识别节点边界，且只屏蔽广告点击热区，不能无差别覆盖全屏。

### PACKAGE_USAGE_STATS

适合获取应用使用事件/统计，不适合识别某个按钮是否为广告，也无法判断一次点击的语义。当前 MVP 不需要它。

### VpnService

适合按域名/IP 拦截一部分广告请求，但不能可靠区分第一方广告与业务 API，无法阻止已经缓存或本地内置的广告，也看不到 HTTPS URL 路径。Android 一个时刻通常只能有一个活动 VPN，可能与代理客户端冲突，因此不作为默认模式。

### Root / Shizuku / ADB

可以在特定设备上拓展自动化能力，但提高安装门槛、权限面和维护成本；普通用户侧载应用的主路径不应依赖它们。

## 自动启动和系统杀进程

启用的无障碍服务由系统管理并绑定。常规清理最近任务与系统强行停止不是一回事：

- 从最近任务划掉通常不等价于用户在应用信息页执行强行停止，但 OEM 可能附加后台策略。
- 强行停止、关闭服务、撤销权限后，应用不能自行绕过用户操作恢复。
- 无障碍服务的系统重绑定不能对所有 OEM 版本和省电策略作永久保证。
- 因此不建议把常驻前台服务、定时闹钟、开机广播循环拉起进程作为主要保活方式。

## 商店合规提示

无障碍 API 不能被伪装成辅助功能工具。若产品核心目的不是帮助残障用户，应如实说明无障碍能力用途，在应用内先做显著披露并取得明确同意；Google Play 上架还需按其当前政策完成无障碍 API 声明和审核。动作应保持为用户选择应用后执行的窄范围、确定性规则，不能演变为通用自主代理。

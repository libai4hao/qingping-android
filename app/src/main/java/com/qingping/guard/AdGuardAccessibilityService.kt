package com.qingping.guard

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import java.util.concurrent.Executors

/**
 * 清屏无障碍服务（Android 胶水层）：
 *
 * 状态机（IDLE / SPLASH / PASSIVE / WATCH_REDIRECT）与全部迁移判定在纯 Kotlin 的 [GuardEngine] 中，
 * 这里只负责：读取配置与包过滤、无障碍事件入口、节点树扫描与点击/归因、按引擎决策调度定时器并执行副作用
 * （Handler 延时、performGlobalAction 返回、SQLite 记录）。
 *
 * 边界：只对用户勾选的应用读取界面节点；包过滤器只包含「已勾选应用 + 桌面 + 自身包名占位」，
 * 浏览器/应用商店不进静态过滤列表；不截图、不联网、不保存页面文字。
 */
class AdGuardAccessibilityService : AccessibilityService() {

    private data class ScanResult(
        val hasAdMarker: Boolean,
        val candidates: List<Pair<AccessibilityNodeInfo, String>>
    )

    private val db by lazy { QingPingDb.get(applicationContext) }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 调试日志仅在 debuggable 构建（debug 包）中输出；release 包内不打印界面文字。 */
    private val debugLogging: Boolean by lazy {
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
    }

    private inline fun logD(msg: () -> String) {
        if (debugLogging) Log.d(TAG, msg())
    }

    // ---- 状态机（纯 Kotlin，可单测）与内部广播 ----
    private val engine = GuardEngine()
    private var trailingScanScheduled = false
    private var appliedFilter: Set<String> = emptySet()
    private var receiverRegistered = false

    private val targetUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val changed = engine.onConfigUpdated(readConfig())
            applyPackageFilter()
            if (changed) beginIdle()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 同一实例被系统重连（未走 onDestroy）时，先清掉上一次连接遗留的定时器与状态机状态
        mainHandler.removeCallbacksAndMessages(null)
        trailingScanScheduled = false
        engine.reset()
        engine.updateConfig(readConfig())
        registerUpdateReceiver()
        applyPackageFilter(force = true)
        syncRuntime()
    }

    private fun registerUpdateReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(ACTION_UPDATE_TARGETS)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(targetUpdateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            // API < 33 没有 NOT_EXPORTED：要求发送方持有本应用的 signature 级权限，拒绝第三方伪造广播
            @Suppress("DEPRECATION")
            registerReceiver(targetUpdateReceiver, filter, INTERNAL_BROADCAST_PERMISSION, null)
        }
        receiverRegistered = true
    }

    private fun readConfig(): GuardEngine.Config {
        val selected = QingPingPrefs.selectedPackages(this)
        val shake = QingPingPrefs.shakePackages(this)
        val home = queryHomePackages()
        val redirect = queryRedirectTargets()
        // 系统浮层 + 输入法：它们的窗口切换不代表用户离开了目标应用，不应中断开屏会话
        val ignored = SYSTEM_IGNORE_PACKAGES + try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.enabledInputMethodList.map { it.packageName }
        } catch (_: Exception) {
            emptyList()
        }
        return GuardEngine.Config(
            selfPackage = packageName,
            selectedPackages = selected,
            shakePackages = shake,
            homePackages = home,
            redirectTargets = redirect,
            ignoredPackages = ignored
        )
    }

    /**
     * 包过滤器只允许「已勾选应用 + 桌面 + 自身包名」。
     * packageNames 为空数组等于监听所有应用，所以一个都没勾选时必须用自身包名占位。
     */
    private fun applyPackageFilter(force: Boolean = false) {
        val selected = engine.selectedPackages
        val watched = if (selected.isEmpty()) {
            setOf(packageName)
        } else {
            selected + engine.homePackages + packageName
        }
        if (!force && watched == appliedFilter) return
        try {
            val info = serviceInfo ?: return
            info.packageNames = watched.toTypedArray()
            setServiceInfo(info)
            appliedFilter = watched
        } catch (_: Exception) {
            // 配置失败时仍由事件入口的 selectedPackages 二次过滤兜底。
        }
    }

    @Suppress("DEPRECATION")
    private fun queryActivities(intent: Intent): List<ResolveInfo> {
        val pm = packageManager
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            pm.queryIntentActivities(intent, 0)
        }
    }

    private fun queryHomePackages(): Set<String> {
        val result = mutableSetOf<String>()
        try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            // 优先取系统当前默认桌面（resolveActivity + MATCH_DEFAULT_ONLY）。
            // 不能把 queryIntentActivities 的结果全算作桌面：ColorOS 的 com.android.settings/.FallbackHome
            // 也声明了 HOME intent，会让“打开系统设置”被误判成“回到桌面”。
            val resolved = if (Build.VERSION.SDK_INT >= 33) {
                packageManager.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                @Suppress("DEPRECATION")
                packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            val resolvedPkg = resolved?.activityInfo?.packageName
            if (resolvedPkg != null) {
                result.add(resolvedPkg)
            } else {
                queryActivities(intent).mapNotNullTo(result) { it.activityInfo?.packageName }
            }
        } catch (_: Exception) { }
        result.remove(packageName)
        return result
    }

    private fun queryRedirectTargets(): Set<String> {
        val packages = REDIRECT_TARGET_PACKAGES.toMutableSet()
        try {
            val https = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/"))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            queryActivities(https).mapNotNullTo(packages) { it.activityInfo?.packageName }
            // 应用商店：动态枚举本机能处理 market:// 的商店，补足硬编码清单对国内厂商商店的遗漏
            val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.example"))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            queryActivities(market).mapNotNullTo(packages) { it.activityInfo?.packageName }
        } catch (_: Exception) { }
        packages.remove(packageName)
        return packages
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        ioExecutor.shutdown()
        engine.reset()
        syncRuntime()
        if (receiverRegistered) {
            try { unregisterReceiver(targetUpdateReceiver) } catch (_: Exception) { }
            receiverRegistered = false
        }
        super.onDestroy()
    }

    // ======================== 事件入口 ========================

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == packageName) return

        val now = SystemClock.elapsedRealtime()
        val type = event.eventType

        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            onWindowStateChanged(pkg, now)
        }

        // 兜底：部分 ROM 在应用冷启动时会补发一次桌面的 WINDOW_STATE_CHANGED（启动窗口阶段），
        // 会把刚进入的 SPLASH 误取消为 IDLE。若随后收到已勾选应用的内容事件、且它确实是当前活动窗口，
        // 重新进入 SPLASH，避免首个开屏广告漏掉。
        if (engine.state == GuardEngine.State.IDLE && engine.isSelected(pkg) && pkg != engine.foregroundPackage &&
            (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)) {
            if (activeWindowPackage() == pkg && engine.onReenterSplash(pkg, now)) {
                logD { "re-enter SPLASH for $pkg after transient home event" }
                beginSplashSession()
            }
        }

        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED && engine.isSelected(pkg)) {
            onViewClicked(pkg, event, now)
        }

        when (engine.state) {
            GuardEngine.State.SPLASH -> {
                if (pkg == engine.targetPackage && (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                        type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)) {
                    handleSplashEvent(pkg, now)
                }
            }
            GuardEngine.State.PASSIVE -> {
                if (pkg == engine.targetPackage && type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                    engine.planPassiveLookup(now)) {
                    passiveLookup(pkg, now)
                }
            }
            else -> Unit
        }
    }

    private fun onWindowStateChanged(pkg: String, now: Long) {
        when (val decision = engine.onWindowStateChanged(pkg, now)) {
            GuardEngine.WindowDecision.Ignore -> Unit
            GuardEngine.WindowDecision.StartHomeConfirm -> {
                mainHandler.removeCallbacks(homeConfirmRunnable)
                mainHandler.postDelayed(homeConfirmRunnable, GuardEngine.HOME_CONFIRM_DELAY_MS)
            }
            GuardEngine.WindowDecision.EnterIdle -> {
                logD { "window=$pkg -> IDLE" }
                beginIdle()
            }
            is GuardEngine.WindowDecision.EnterSplash -> {
                logD { "window=$decision.pkg -> SPLASH" }
                beginSplashSession()
            }
        }
    }

    /** 桌面事件延迟确认：取不到活动窗口时由引擎决定重试；仍取不到则按“已离开”进入 IDLE。 */
    private val homeConfirmRunnable: Runnable = Runnable {
        val top = activeWindowPackage()
        when (val decision = engine.onHomeConfirm(SystemClock.elapsedRealtime(), top)) {
            is GuardEngine.HomeConfirmDecision.Retry -> {
                logD { "confirm home: active window null, retry ${decision.delayMs}ms" }
                mainHandler.postDelayed(homeConfirmRunnable, decision.delayMs)
            }
            GuardEngine.HomeConfirmDecision.EnterIdle -> {
                logD { "confirm home: top=$top -> IDLE" }
                beginIdle()
            }
            GuardEngine.HomeConfirmDecision.Keep -> logD { "confirm home: top=$top, keep state=${engine.state}" }
            is GuardEngine.HomeConfirmDecision.EnterSplash -> {
                logD { "confirm home: top=${decision.pkg} -> SPLASH" }
                beginSplashSession()
            }
        }
    }

    // ======================== 状态同步与定时器（副作用由服务执行） ========================

    private fun syncRuntime() {
        GuardRuntime.state = when (engine.state) {
            GuardEngine.State.IDLE -> GuardRuntime.STATE_IDLE
            GuardEngine.State.SPLASH -> GuardRuntime.STATE_SPLASH
            GuardEngine.State.PASSIVE -> GuardRuntime.STATE_PASSIVE
            GuardEngine.State.WATCH_REDIRECT -> GuardRuntime.STATE_WATCH
        }
    }

    /** 状态机刚进入（或重新进入）SPLASH：重置开屏会话相关定时器并同步运行态。 */
    private fun beginSplashSession() {
        mainHandler.removeCallbacks(homeConfirmRunnable)
        cancelTrailingScan()
        cancelWatchTimer()
        mainHandler.removeCallbacks(shakeRunnable)
        mainHandler.removeCallbacks(splashTimeoutRunnable)
        mainHandler.postDelayed(splashTimeoutRunnable, GuardEngine.SPLASH_WINDOW_MS)
        val pkg = engine.targetPackage
        if (pkg != null && engine.isShakeEnabled(pkg)) mainHandler.postDelayed(shakeRunnable, SHAKE_POLL_MS)
        syncRuntime()
    }

    /** 状态机刚进入 IDLE：停掉全部会话级定时器并同步运行态。 */
    private fun beginIdle() {
        mainHandler.removeCallbacks(homeConfirmRunnable)
        cancelTrailingScan()
        cancelWatchTimer()
        mainHandler.removeCallbacks(shakeRunnable)
        mainHandler.removeCallbacks(splashTimeoutRunnable)
        syncRuntime()
    }

    private val splashTimeoutRunnable = Runnable {
        if (engine.onSplashTimeout()) {
            cancelTrailingScan()
            mainHandler.removeCallbacks(shakeRunnable)
            syncRuntime()
        }
    }

    private fun cancelTrailingScan() {
        mainHandler.removeCallbacks(trailingScanRunnable)
        trailingScanScheduled = false
    }

    private fun cancelWatchTimer() {
        mainHandler.removeCallbacks(watchRunnable)
    }

    // ======================== SPLASH：开屏跳过 ========================

    private fun handleSplashEvent(pkg: String, now: Long) {
        if (engine.state != GuardEngine.State.SPLASH || engine.targetPackage != pkg || engine.splashHandled) return
        val due = engine.splashCheckDue(now)
        if (!due.lookupDue && !due.scanDue) {
            scheduleTrailingScan(now)
            return
        }
        val root = rootInActiveWindow ?: run { logD { "splash: root null" }; return }
        try {
            if (root.packageName?.toString() != pkg) {
                logD { "splash: root pkg=${root.packageName} != $pkg" }
                return
            }
            val screenArea = safeScreenArea(root)

            // 1) 按文本查找（200ms 节流）：命中多个候选时按 SkipCandidatePolicy 从高到低逐个尝试
            if (due.lookupDue) {
                engine.markLookupAt(now)
                val candidates = findSkipCandidatesByText(root, pkg)
                try {
                    logD { "splash: textLookup=${candidates.map { it.second }}" }
                    if (tryClickSkipCandidate(root, pkg, candidates, screenArea, hasAdMarkerOnScreen = null)) return
                } finally {
                    recycleCandidates(candidates)
                }
            }

            // 2) 全树回退扫描（650ms 节流）：同样收集多个候选，避免第一个不合格候选挡住后面的按钮
            if (due.scanDue) {
                engine.markScanAt(now)
                val scan = scanWindow(root)
                try {
                    if (tryClickSkipCandidate(root, pkg, scan.candidates, screenArea, hasAdMarkerOnScreen = scan.hasAdMarker)) return
                } finally {
                    recycleCandidates(scan.candidates)
                }
            }

            // 仍有被节流跳过的检查（例如只做了其中一项）：按到期时间补一次尾部扫描
            if (!due.lookupDue || !due.scanDue) scheduleTrailingScan(now)
        } finally {
            root.recycle()
        }
    }

    private fun recycleCandidates(candidates: List<Pair<AccessibilityNodeInfo, String>>) {
        for ((node, _) in candidates) node.recycle()
    }

    private fun scheduleTrailingScan(now: Long) {
        if (trailingScanScheduled) return
        trailingScanScheduled = true
        mainHandler.postDelayed(trailingScanRunnable, engine.trailingDelayMs(now))
    }

    private val trailingScanRunnable = Runnable {
        trailingScanScheduled = false
        if (engine.state != GuardEngine.State.SPLASH) return@Runnable
        val pkg = engine.targetPackage ?: return@Runnable
        handleSplashEvent(pkg, SystemClock.elapsedRealtime())
    }

    /**
     * 按优先级依次尝试候选：显式广告特征 > 开屏早期右上角小控件 > 全树扫描时屏幕存在广告标记。
     * hasAdMarkerOnScreen 为 null 表示只做了按文本查找、未做全树扫描，此时不凭“屏幕有广告标记”接受。
     */
    private fun tryClickSkipCandidate(
        root: AccessibilityNodeInfo,
        pkg: String,
        candidates: List<Pair<AccessibilityNodeInfo, String>>,
        screenArea: Long,
        hasAdMarkerOnScreen: Boolean?
    ): Boolean {
        if (candidates.isEmpty()) return false
        val ordered = candidates.sortedByDescending { (node, label) ->
            SkipCandidatePolicy.rank(
                explicit = SkipRules.isExplicitAdSkip(label),
                likelyPosition = isLikelySplashSkipPosition(node),
                hasAdMarkerOnScreen = hasAdMarkerOnScreen
            )
        }
        for ((node, label) in ordered) {
            if (tryClickOne(root, pkg, node, label, screenArea, hasAdMarkerOnScreen)) return true
        }
        return false
    }

    private fun tryClickOne(
        root: AccessibilityNodeInfo,
        pkg: String,
        candidate: AccessibilityNodeInfo,
        label: String,
        screenArea: Long,
        hasAdMarkerOnScreen: Boolean?
    ): Boolean {
        val explicit = SkipRules.isExplicitAdSkip(label)
        val likelyPosition = isLikelySplashSkipPosition(candidate)
        val accepted = SkipCandidatePolicy.accepted(explicit, likelyPosition, hasAdMarkerOnScreen)
        logD { "splash: candidate=$label visible=${candidate.isVisibleToUser} explicit=$explicit pos=$likelyPosition accepted=$accepted winOk=${candidate.windowId == root.windowId}" }
        if (!candidate.isVisibleToUser) return false
        if (!accepted) return false
        if (candidate.windowId != root.windowId) return false
        if (!clickSkipTarget(candidate, screenArea)) {
            logD { "splash: clickSkipTarget failed for $label" }
            return false
        }
        logD { "splash: clicked $label" }

        engine.markSplashHandled()
        recordAsync(pkg, QingPingDb.KIND_SPLASH)
        return true
    }

    /**
     * 按文本查找“跳过 / skip”（文档：忽略大小写的包含匹配），返回所有合格的可见候选（上限 MAX_SKIP_CANDIDATES）；
     * 与 scanWindow 一致排除密码框/可编辑节点；未入选的节点当场回收，入选节点由调用方负责回收。
     */
    private fun findSkipCandidatesByText(root: AccessibilityNodeInfo, pkg: String): List<Pair<AccessibilityNodeInfo, String>> {
        val found = ArrayList<Pair<AccessibilityNodeInfo, String>>()
        for (query in SKIP_TEXT_QUERIES) {
            if (found.size >= MAX_SKIP_CANDIDATES) break
            val nodes = try { root.findAccessibilityNodeInfosByText(query) } catch (_: Exception) { null }
            if (nodes == null) continue
            for (node in nodes) {
                var keep = false
                try {
                    if (found.size < MAX_SKIP_CANDIDATES && node.packageName?.toString() == pkg && node.isVisibleToUser &&
                        found.none { it.first == node }) {
                        val label = matchedSkipLabel(node)
                        if (label != null) {
                            found.add(node to label)
                            keep = true
                        }
                    }
                } finally {
                    if (!keep) node.recycle()
                }
            }
        }
        return found
    }

    private fun matchedSkipLabel(node: AccessibilityNodeInfo): String? {
        if (node.isPassword || node.isEditable) return null
        val text = node.text?.toString()
        if (text != null && SkipRules.isSkipLabel(text)) return text.trim()
        val desc = node.contentDescription?.toString()
        if (desc != null && SkipRules.isSkipLabel(desc)) return desc.trim()
        return null
    }

    private fun isLikelySplashSkipPosition(candidate: AccessibilityNodeInfo): Boolean {
        val dm = resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        if (screenW <= 0 || screenH <= 0) return false
        val bounds = Rect()
        candidate.getBoundsInScreen(bounds)
        return bounds.top >= 0 && bounds.top < screenH * 0.30f &&
            bounds.right > screenW * 0.60f &&
            bounds.width() in 1..(screenW * 0.32f).toInt() &&
            bounds.height() in 1..(screenH * 0.16f).toInt()
    }

    /**
     * 点击跳过候选：含自身最多向上 2 层祖先；要求可点击、可用、可见；
     * 拒绝面积超过屏幕 25% 的祖先容器（整屏广告容器），防止“跳过文字不可点 → 点进广告”。
     */
    private fun clickSkipTarget(candidate: AccessibilityNodeInfo, screenArea: Long): Boolean {
        var node: AccessibilityNodeInfo? = candidate
        var owned = false
        var depth = 0
        try {
            while (node != null && depth <= MAX_CLICK_ANCESTOR_DEPTH) {
                val cur = node
                if (cur.isClickable && cur.isEnabled && cur.isVisibleToUser) {
                    val bounds = Rect()
                    cur.getBoundsInScreen(bounds)
                    val area = bounds.width().toLong().coerceAtLeast(0) * bounds.height().toLong().coerceAtLeast(0)
                    val tooLarge = screenArea > 0 && area > (screenArea * MAX_CLICK_TARGET_AREA_RATIO).toLong()
                    if (!tooLarge && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
                }
                if (depth == MAX_CLICK_ANCESTOR_DEPTH) break
                val parent = cur.parent ?: break
                if (owned) cur.recycle()
                node = parent
                owned = true
                depth++
            }
            return false
        } finally {
            if (owned) node?.recycle()
        }
    }

    /** 全树回退扫描（部分 Compose/自绘界面不支持按文本查找）：节点上限 260、深度上限 18、候选上限 MAX_SKIP_CANDIDATES。 */
    @Suppress("DEPRECATION")
    private fun scanWindow(root: AccessibilityNodeInfo): ScanResult {
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(AccessibilityNodeInfo.obtain(root) to 0)
        var visited = 0
        var hasAdMarker = false
        val candidates = ArrayList<Pair<AccessibilityNodeInfo, String>>()

        try {
            while (stack.isNotEmpty() && visited < MAX_SCAN_NODES) {
                val (node, depth) = stack.removeLast()
                visited++
                try {
                    if (!node.isPassword) {
                        val text = if (!node.isEditable) node.text?.toString() else null
                        val desc = node.contentDescription?.toString()
                        if (candidates.size < MAX_SKIP_CANDIDATES && node.isVisibleToUser && !node.isEditable) {
                            val label = when {
                                text != null && SkipRules.isSkipLabel(text) -> text.trim()
                                desc != null && SkipRules.isSkipLabel(desc) -> desc.trim()
                                else -> null
                            }
                            if (label != null) candidates.add(AccessibilityNodeInfo.obtain(node) to label)
                        }
                        if (!hasAdMarker && (SkipRules.containsAdMarker(text) || SkipRules.containsAdMarker(desc))) {
                            hasAdMarker = true
                        }
                    }
                    if (depth < MAX_SCAN_DEPTH) {
                        for (i in 0 until node.childCount) {
                            val child = node.getChild(i) ?: continue
                            stack.addLast(child to depth + 1)
                        }
                    }
                } finally {
                    node.recycle()
                }
            }
        } catch (t: Throwable) {
            recycleCandidates(candidates)
            throw t
        } finally {
            while (stack.isNotEmpty()) stack.removeLast().first.recycle()
        }
        return ScanResult(hasAdMarker, candidates)
    }

    // ======================== PASSIVE：低频文本兜底 ========================

    /** 由事件入口在引擎判定到期（planPassiveLookup）后调用：只做节点查找与点击。 */
    private fun passiveLookup(pkg: String, now: Long) {
        val root = rootInActiveWindow ?: return
        try {
            if (root.packageName?.toString() != pkg) return
            val candidates = findSkipCandidatesByText(root, pkg)
            if (candidates.isEmpty()) return
            try {
                // PASSIVE 阶段只接受带明确广告特征的跳过文案，不做位置启发式；按优先级逐个尝试
                val ordered = candidates.sortedByDescending { (_, label) ->
                    SkipCandidatePolicy.rank(
                        explicit = SkipRules.isExplicitAdSkip(label),
                        likelyPosition = false,
                        hasAdMarkerOnScreen = null
                    )
                }
                for ((node, label) in ordered) {
                    val explicit = SkipRules.isExplicitAdSkip(label)
                    logD { "passive: lookup found=$label explicit=$explicit visible=${node.isVisibleToUser} winOk=${node.windowId == root.windowId}" }
                    if (!explicit) continue
                    if (!node.isVisibleToUser || node.windowId != root.windowId) continue
                    if (clickSkipTarget(node, safeScreenArea(root))) {
                        engine.markPassiveAction(now)
                        logD { "passive: clicked $label" }
                        recordAsync(pkg, QingPingDb.KIND_SPLASH)
                        break
                    }
                }
            } finally {
                recycleCandidates(candidates)
            }
        } finally {
            root.recycle()
        }
    }

    // ======================== 点击归因 ========================

    private fun onViewClicked(pkg: String, event: AccessibilityEvent, now: Long) {
        val plan = engine.planClick(pkg) ?: return
        if (plan.cancelShake) mainHandler.removeCallbacks(shakeRunnable)
        if (!plan.evaluateAttribution) return

        val source = event.source ?: return
        try {
            val sourcePkg = source.packageName?.toString()
            if (sourcePkg != null && sourcePkg != pkg) return
            val suspected = isSuspectedAdClick(source)
            logD { "click pkg=$pkg state=${engine.state} suspected=$suspected text=${source.text} desc=${source.contentDescription}" }
            if (engine.startWatchIfSuspected(pkg, suspected, now)) {
                mainHandler.removeCallbacks(watchRunnable)
                mainHandler.postDelayed(watchRunnable, WATCH_POLL_MS)
                syncRuntime()
            }
        } finally {
            source.recycle()
        }
    }

    /**
     * 误触归因：被点节点及其向上最多 2 层祖先中不得出现跳过/关闭文案；
     * 广告标记不只看被点节点自身子树（真实 CTA 按钮的“广告”角标通常在兄弟节点或父卡片上），
     * 还会在被点节点向上最多 2 层、面积不超过半屏的祖先的限面子树（≤30 节点、深度 ≤6）里查找，
     * 避免回到“整屏出现广告二字 + 点任意控件就归因”的宽泛判定。
     */
    private fun isSuspectedAdClick(source: AccessibilityNodeInfo): Boolean {
        val ancestors = ArrayList<AccessibilityNodeInfo>(MAX_CLICK_ANCESTOR_DEPTH)
        try {
            var node: AccessibilityNodeInfo? = source
            var owned = false
            var depth = 0
            while (node != null) {
                val cur = node
                // 一旦移动到祖先节点（owned），立刻登记到 ancestors，保证提前 return false 时也能在 finally 回收
                if (owned) ancestors.add(cur)
                val text = if (cur.isPassword) null else cur.text?.toString()
                val desc = cur.contentDescription?.toString()
                if (SkipRules.isSkipLabel(text) || SkipRules.isSkipLabel(desc) ||
                    SkipRules.isCloseLabel(text) || SkipRules.isCloseLabel(desc)) {
                    return false
                }
                if (depth == MAX_CLICK_ANCESTOR_DEPTH) break
                val parent = cur.parent ?: break
                node = parent
                owned = true
                depth++
            }

            if (subtreeHasAdMarker(source)) return true
            for (ancestor in ancestors) {
                if (exceedsAttributionArea(ancestor)) continue
                if (subtreeHasAdMarker(ancestor)) return true
            }
            return false
        } finally {
            for (ancestor in ancestors) ancestor.recycle()
        }
    }

    /** 祖先容器面积超过半屏时不再参与广告标记查找，避免滚动容器因页面上任意“广告”文字误归因。 */
    private fun exceedsAttributionArea(node: AccessibilityNodeInfo): Boolean {
        val dm = resources.displayMetrics
        val screenArea = dm.widthPixels.toLong().coerceAtLeast(0) * dm.heightPixels.toLong().coerceAtLeast(0)
        if (screenArea <= 0L) return false
        val bounds = Rect()
        node.getBoundsInScreen(bounds)
        val area = bounds.width().toLong().coerceAtLeast(0) * bounds.height().toLong().coerceAtLeast(0)
        return area > (screenArea * MAX_ATTRIBUTION_ANCESTOR_AREA_RATIO).toLong()
    }

    private fun subtreeHasAdMarker(source: AccessibilityNodeInfo): Boolean {
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.addLast(source to 0)
        var visited = 0
        try {
            while (stack.isNotEmpty() && visited < MAX_SUBTREE_NODES) {
                val (node, depth) = stack.removeLast()
                visited++
                val isRoot = node === source
                try {
                    if (!node.isPassword) {
                        val text = node.text?.toString()
                        val desc = node.contentDescription?.toString()
                        if (SkipRules.containsAdMarker(text) || SkipRules.containsAdMarker(desc)) return true
                    }
                    if (depth < MAX_SUBTREE_DEPTH) {
                        for (i in 0 until node.childCount) {
                            val child = node.getChild(i) ?: continue
                            stack.addLast(child to depth + 1)
                        }
                    }
                } finally {
                    if (!isRoot) node.recycle()
                }
            }
        } finally {
            while (stack.isNotEmpty()) {
                val (left, _) = stack.removeLast()
                if (left !== source) left.recycle()
            }
        }
        return false
    }

    // ======================== WATCH_REDIRECT：跳转返回 ========================

    /** 轮询前台窗口（而不是动态改 packageNames 把浏览器临时加进监听），避开时序竞态。 */
    private val watchRunnable = object : Runnable {
        override fun run() {
            val decision = engine.onWatchPoll(SystemClock.elapsedRealtime()) { activeWindowPackage() }
            when (decision) {
                GuardEngine.WatchDecision.Stop -> Unit
                GuardEngine.WatchDecision.Continue -> mainHandler.postDelayed(this, WATCH_POLL_MS)
                GuardEngine.WatchDecision.PostStateChanged -> syncRuntime()
                is GuardEngine.WatchDecision.PressBack -> {
                    logD { "watch: press BACK to origin=${decision.origin}" }
                    syncRuntime()
                    if (performGlobalAction(GLOBAL_ACTION_BACK)) {
                        recordAsync(decision.origin, QingPingDb.KIND_REDIRECT)
                    }
                }
                GuardEngine.WatchDecision.EnterIdle -> beginIdle()
                is GuardEngine.WatchDecision.EnterSplash -> beginSplashSession()
            }
        }
    }

    // ======================== 摇一摇自动返回（按应用 opt-in） ========================

    /**
     * 仅当：目标应用开启了 opt-in、处于 SPLASH、会话内 0 点击、尚未成功返回过时，
     * 每 200ms 观察前台包名；若变成非目标/非桌面/非系统包，执行一次 GLOBAL_ACTION_BACK。
     */
    private val shakeRunnable = object : Runnable {
        override fun run() {
            val decision = engine.onShakePoll(SystemClock.elapsedRealtime()) { activeWindowPackage() }
            when (decision) {
                GuardEngine.ShakeDecision.Stop -> Unit
                GuardEngine.ShakeDecision.Continue, GuardEngine.ShakeDecision.WaitWatch ->
                    mainHandler.postDelayed(this, SHAKE_POLL_MS)
                GuardEngine.ShakeDecision.PressBack -> {
                    val pkg = engine.targetPackage
                    logD { "shake: top != $pkg during SPLASH, press BACK" }
                    if (pkg != null && performGlobalAction(GLOBAL_ACTION_BACK)) {
                        recordAsync(pkg, QingPingDb.KIND_SHAKE)
                    }
                }
                GuardEngine.ShakeDecision.EnterIdle -> beginIdle()
                is GuardEngine.ShakeDecision.EnterSplash -> beginSplashSession()
            }
        }
    }

    // ======================== 工具方法 ========================

    @Suppress("DEPRECATION")
    private fun activeWindowPackage(): String? {
        val node = rootInActiveWindow ?: return null
        return try { node.packageName?.toString() } finally { node.recycle() }
    }

    private fun safeScreenArea(root: AccessibilityNodeInfo): Long {
        val bounds = Rect()
        root.getBoundsInScreen(bounds)
        var area = bounds.width().toLong().coerceAtLeast(0) * bounds.height().toLong().coerceAtLeast(0)
        if (area <= 0L) {
            val dm = resources.displayMetrics
            area = dm.widthPixels.toLong() * dm.heightPixels.toLong()
        }
        return area
    }

    private fun recordAsync(pkg: String, kind: String) {
        ioExecutor.execute {
            try {
                val label = appLabel(pkg)
                db.record(pkg, label, kind)
                GuardRuntime.recordAction(kind, pkg, label, System.currentTimeMillis())
            } catch (_: Exception) { }
        }
    }

    @Suppress("DEPRECATION")
    private fun appLabel(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString()
        } catch (_: PackageManager.NameNotFoundException) {
            pkg
        } catch (_: Exception) {
            pkg
        }
    }

    override fun onInterrupt() {
        engine.reset()
        beginIdle()
    }

    companion object {
        const val ACTION_UPDATE_TARGETS = "com.qingping.guard.UPDATE_TARGETS"

        /** API < 33 注册内部广播接收器时用于校验发送方的 signature 级权限（见 AndroidManifest） */
        const val INTERNAL_BROADCAST_PERMISSION = "com.qingping.guard.permission.INTERNAL"
        private const val TAG = "QingPing"

        // 状态机时序常量（SPLASH_WINDOW_MS / 节流 / WATCH_REDIRECT_MS / PASSIVE 间隔 / HOME_CONFIRM_*）见 GuardEngine.companion
        private const val MAX_SCAN_NODES = 260
        private const val MAX_SCAN_DEPTH = 18
        private const val MAX_SKIP_CANDIDATES = 8
        private const val MAX_SUBTREE_NODES = 30
        private const val MAX_SUBTREE_DEPTH = 6
        private const val MAX_CLICK_ANCESTOR_DEPTH = 2
        private const val MAX_CLICK_TARGET_AREA_RATIO = 0.25f
        private const val MAX_ATTRIBUTION_ANCESTOR_AREA_RATIO = 0.5f
        private const val WATCH_POLL_MS = 200L
        private const val SHAKE_POLL_MS = 200L

        private val SKIP_TEXT_QUERIES = arrayOf("跳过", "skip")
        private val SYSTEM_IGNORE_PACKAGES = setOf(
            "android", "com.android.systemui", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.android.packageinstaller",
            "com.google.android.packageinstaller", "com.android.phone", "com.android.server.telecom"
        )

        /**
         * 硬编码兜底：浏览器动态列举自 https VIEW + BROWSABLE，商店动态列举自 market:// VIEW + BROWSABLE；
         * 这里的包名只用于补齐查询不到或未声明 market 协议的常见浏览器/应用商店/安装器。
         * （com.miui.packageinstaller 是安装确认页：广告触发下载安装流程时也执行一次返回，保留。）
         */
        private val REDIRECT_TARGET_PACKAGES = setOf(
            // 浏览器
            "com.android.chrome", "com.android.browser", "com.heytap.browser", "com.oplus.browser",
            "com.mi.globalbrowser", "com.sec.android.app.sbrowser", "org.mozilla.firefox",
            "com.microsoft.emmx", "com.huawei.browser", "com.vivo.browser", "com.tencent.mtt", "com.oppo.browser",
            // 应用商店 / 安装确认页
            "com.google.android.vending", "com.oplus.appstore", "com.heytap.market",
            "com.huawei.appmarket", "com.hihonor.appmarket", "com.xiaomi.market", "com.bbk.appstore",
            "com.oppo.market", "com.tencent.android.qqdownloader", "com.wandoujia.phoenix2",
            "com.sec.android.app.samsungapps", "com.miui.packageinstaller"
        )
    }
}
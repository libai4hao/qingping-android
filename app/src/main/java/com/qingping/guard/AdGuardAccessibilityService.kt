package com.qingping.guard

import android.accessibilityservice.AccessibilityService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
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

    /** 一次已受理点击的确认上下文：约 300ms 后复查按钮是否消失，仍在则最多再试一次。 */
    private data class PendingSkipClick(
        val pkg: String,
        val label: String,
        val fromPassive: Boolean,
        val retriesLeft: Int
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
    private val configProvider by lazy { ConfigProvider(applicationContext, packageName) }
    @Volatile
    private var destroyed = false
    private var nextSplashTickIndex = 0
    private var appliedFilter: Set<String> = emptySet()
    private var receiverRegistered = false
    private var pendingSkipClick: PendingSkipClick? = null

    private val targetUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            requestConfigRefresh()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 同一实例被系统重连（未走 onDestroy）时，先清掉上一次连接遗留的定时器与状态机状态
        mainHandler.removeCallbacksAndMessages(null)
        nextSplashTickIndex = 0
        pendingSkipClick = null
        destroyed = false
        engine.reset()
        registerUpdateReceiver()
        // 配置在后台线程读取期间先把包过滤收窄到自身占位，避免空配置下监听所有应用的事件
        applyPackageFilter(force = true)
        requestConfigRefresh()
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

    /**
     * 在后台线程重读配置（勾选/摇一摇、默认桌面、跳转目标、输入法包名），再切回主线程应用。
     * 引擎保存配置快照，事件入口只读快照；主线程不做 PackageManager / InputMethodManager 查询。
     */
    private fun requestConfigRefresh() {
        if (destroyed) return
        val executor = ioExecutor
        try {
            executor.execute {
                val config = try { configProvider.readConfig() } catch (_: Exception) { null }
                if (config != null) {
                    mainHandler.post { applyConfig(config) }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            // 服务已销毁、线程池已关闭：丢弃本次刷新
        }
    }

    private fun applyConfig(config: GuardEngine.Config) {
        if (destroyed) return
        val changed = engine.onConfigUpdated(config)
        applyPackageFilter()
        if (changed) beginIdle()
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

    override fun onDestroy() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        pendingSkipClick = null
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
        cancelSplashTicks()
        cancelPendingSkipVerify()
        cancelWatchTimer()
        mainHandler.removeCallbacks(shakeRunnable)
        mainHandler.removeCallbacks(splashTimeoutRunnable)
        mainHandler.postDelayed(splashTimeoutRunnable, GuardEngine.SPLASH_WINDOW_MS)
        val pkg = engine.targetPackage
        if (pkg != null && engine.isShakeEnabled(pkg)) mainHandler.postDelayed(shakeRunnable, SHAKE_POLL_MS)
        nextSplashTickIndex = 0
        postNextSplashTick()
        syncRuntime()
    }

    /** 状态机刚进入 IDLE：停掉全部会话级定时器并同步运行态。 */
    private fun beginIdle() {
        mainHandler.removeCallbacks(homeConfirmRunnable)
        cancelSplashTicks()
        cancelPendingSkipVerify()
        cancelWatchTimer()
        mainHandler.removeCallbacks(shakeRunnable)
        mainHandler.removeCallbacks(splashTimeoutRunnable)
        syncRuntime()
    }

    private val splashTimeoutRunnable = Runnable {
        if (engine.onSplashTimeout()) {
            cancelSplashTicks()
            mainHandler.removeCallbacks(shakeRunnable)
            syncRuntime()
        }
    }

    /** 固定稀疏补扫：每个时点只触发一次节流检查，不自我续排；时点表走完（5.5s）后只靠事件触发。 */
    private fun postNextSplashTick() {
        if (engine.state != GuardEngine.State.SPLASH) return
        if (nextSplashTickIndex >= GuardEngine.SPLASH_TICKS_MS.size) return
        val delay = engine.nextSplashTickDelay(nextSplashTickIndex, SystemClock.elapsedRealtime())
        mainHandler.postDelayed(splashTickRunnable, delay.coerceAtLeast(1L))
    }

    private val splashTickRunnable = object : Runnable {
        override fun run() {
            nextSplashTickIndex++
            if (engine.state != GuardEngine.State.SPLASH) return
            val pkg = engine.targetPackage ?: return
            handleSplashEvent(pkg, SystemClock.elapsedRealtime())
            postNextSplashTick()
        }
    }

    private fun cancelSplashTicks() {
        mainHandler.removeCallbacks(splashTickRunnable)
        nextSplashTickIndex = 0
    }

    private fun cancelPendingSkipVerify() {
        mainHandler.removeCallbacks(skipVerifyRunnable)
        pendingSkipClick = null
    }

    private fun cancelWatchTimer() {
        mainHandler.removeCallbacks(watchRunnable)
    }

    // ======================== SPLASH：开屏跳过 ========================

    private fun handleSplashEvent(pkg: String, now: Long) {
        if (engine.state != GuardEngine.State.SPLASH || engine.targetPackage != pkg || engine.splashHandled) return
        // 已受理一次点击、正在等待 300ms 后复查按钮：期间不再扫描/重复点击
        if (pendingSkipClick != null) return
        val due = engine.splashCheckDue(now)
        if (!due.lookupDue && !due.scanDue) return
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
        } finally {
            root.recycle()
        }
    }

    private fun recycleCandidates(candidates: List<Pair<AccessibilityNodeInfo, String>>) {
        for ((node, _) in candidates) node.recycle()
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
        // performAction 返回 true 只代表系统受理了动作，需约 300ms 后复查按钮是否消失，确认消失才记数
        logD { "splash: click accepted for $label, verify in ${CLICK_VERIFY_DELAY_MS}ms" }
        scheduleSkipClickVerify(pkg, label, fromPassive = false)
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
                    if (!tooLarge && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        // 自己的点击可能随后触发 TYPE_VIEW_CLICKED（例如点到父容器时子树含“广告”）：记录时刻以便过滤回声
                        engine.markSelfClick(SystemClock.elapsedRealtime())
                        return true
                    }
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
        if (pendingSkipClick != null) return
        val root = rootInActiveWindow ?: return
        try {
            if (root.packageName?.toString() != pkg) return
            val candidates = findSkipCandidatesByText(root, pkg)
            if (candidates.isEmpty()) return
            try {
                // PASSIVE 阶段只接受带强广告特征的跳过文案（跳过广告 / Skip ad(s)），不做位置启发式；
                // “跳过15秒 / Skip 10s / skip in 5s”等带倒计时/秒数的普通跳过文案可能只是播放器快进/快退按钮，一律拒绝。
                val ordered = candidates.sortedByDescending { (_, label) ->
                    SkipCandidatePolicy.rank(
                        explicit = SkipRules.isPassiveSafe(label),
                        likelyPosition = false,
                        hasAdMarkerOnScreen = null
                    )
                }
                for ((node, label) in ordered) {
                    val passiveSafe = SkipRules.isPassiveSafe(label)
                    logD { "passive: lookup found=$label safe=$passiveSafe visible=${node.isVisibleToUser} winOk=${node.windowId == root.windowId}" }
                    if (!passiveSafe) continue
                    if (!node.isVisibleToUser || node.windowId != root.windowId) continue
                    if (clickSkipTarget(node, safeScreenArea(root))) {
                        engine.markPassiveAction(now)
                        logD { "passive: click accepted for $label, verify in ${CLICK_VERIFY_DELAY_MS}ms" }
                        scheduleSkipClickVerify(pkg, label, fromPassive = true)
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

    // ======================== 点击确认（ACTION_CLICK 返回 true ≠ 跳过成功） ========================

    private fun scheduleSkipClickVerify(pkg: String, label: String, fromPassive: Boolean) {
        mainHandler.removeCallbacks(skipVerifyRunnable)
        pendingSkipClick = PendingSkipClick(pkg, label, fromPassive, retriesLeft = 1)
        mainHandler.postDelayed(skipVerifyRunnable, CLICK_VERIFY_DELAY_MS)
    }

    private val skipVerifyRunnable = Runnable { verifyPendingSkipClick() }

    /**
     * 点击受理约 300ms 后复查：按钮已消失（或窗口已不是该应用）才记录统计；
     * 仍在则最多再点一次（同一次受理只重试一次），复查仍不消失则不记数，避免把未生效的点击计入统计。
     */
    private fun verifyPendingSkipClick() {
        val pending = pendingSkipClick ?: return
        pendingSkipClick = null
        if (engine.targetPackage != pending.pkg) return
        val sameState = if (pending.fromPassive) {
            engine.state == GuardEngine.State.PASSIVE
        } else {
            engine.state == GuardEngine.State.SPLASH && !engine.splashHandled
        }
        if (!sameState) return

        val root = rootInActiveWindow
        if (root == null) {
            confirmSkipGone(pending)
            return
        }
        try {
            if (root.packageName?.toString() != pending.pkg) {
                confirmSkipGone(pending)
                return
            }
            val candidates = findSkipCandidatesByText(root, pending.pkg)
            try {
                val remaining = candidates.filter { (node, label) ->
                    node.isVisibleToUser && node.windowId == root.windowId &&
                        if (pending.fromPassive) SkipRules.isPassiveSafe(label)
                        else isSameSkipButtonLabel(pending.label, label)
                }
                if (remaining.isEmpty()) {
                    confirmSkipGone(pending)
                    return
                }
                if (pending.retriesLeft > 0) {
                    val screenArea = safeScreenArea(root)
                    var clicked = false
                    for ((node, label) in remaining) {
                        if (clickSkipTarget(node, screenArea)) {
                            clicked = true
                            logD { "skip verify: $label still present, retried click accepted" }
                            break
                        }
                    }
                    if (clicked) {
                        pendingSkipClick = PendingSkipClick(pending.pkg, pending.label, pending.fromPassive, retriesLeft = 0)
                        mainHandler.postDelayed(skipVerifyRunnable, CLICK_VERIFY_DELAY_MS)
                        return
                    }
                }
                // 重试一次后按钮仍在（或再次点击未被受理）：不记统计；SPLASH 结束本会话尝试，PASSIVE 留待冷却后的下一次低频查找
                logD { "skip verify: ${pending.label} still present after retries, not recorded" }
                if (!pending.fromPassive) engine.markSplashHandled()
            } finally {
                recycleCandidates(candidates)
            }
        } finally {
            root.recycle()
        }
    }

    private fun confirmSkipGone(pending: PendingSkipClick) {
        if (pending.fromPassive) {
            if (engine.state == GuardEngine.State.PASSIVE && engine.targetPackage == pending.pkg) {
                logD { "skip verify: ${pending.label} gone, record passive click" }
                recordAsync(pending.pkg, QingPingDb.KIND_SPLASH)
            }
        } else {
            if (engine.state == GuardEngine.State.SPLASH && engine.targetPackage == pending.pkg && !engine.splashHandled) {
                logD { "skip verify: ${pending.label} gone, record splash click" }
                engine.markSplashHandled()
                cancelSplashTicks()
                recordAsync(pending.pkg, QingPingDb.KIND_SPLASH)
            }
        }
    }

    /** 倒计时文案可能从“跳过5”变为“跳过4”：忽略数字与空白后比较是否同一类跳过按钮。 */
    private fun isSameSkipButtonLabel(original: String, current: String): Boolean {
        if (original == current) return true
        return skipLabelFamily(original) == skipLabelFamily(current)
    }

    private fun skipLabelFamily(label: String): String =
        label.replace(Regex("\\d+"), "").replace(Regex("\\s+"), "").lowercase(java.util.Locale.ROOT)

    // ======================== 点击归因 ========================

    private fun onViewClicked(pkg: String, event: AccessibilityEvent, now: Long) {
        // 自己执行 ACTION_CLICK 可能触发 TYPE_VIEW_CLICKED（点到父容器时子树里的“跳过广告”还会命中归因），
        // 500ms 内的点击回声直接忽略：不统计为用户点击、不取消摇一摇、不进入 WATCH。
        if (engine.isSelfClickEcho(now)) {
            logD { "click ignored: self-click echo within ${GuardEngine.SELF_CLICK_IGNORE_MS}ms" }
            return
        }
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
        /** 点击受理后复查按钮是否消失的延迟；复查仍在最多再点一次 */
        private const val CLICK_VERIFY_DELAY_MS = 300L

        private val SKIP_TEXT_QUERIES = arrayOf("跳过", "skip")
    }
}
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
 * 清屏无障碍服务（状态机版）：
 *
 *   IDLE ──进入已勾选应用──▶ SPLASH（12s，扫描开屏“跳过”）──点击成功/超时──▶ PASSIVE（只看点击归因与窗口切换，低频文本兜底）
 *   PASSIVE ──被点节点子树判定为广告点击──▶ WATCH_REDIRECT（2.5s 轮询前台窗口）──▶ BACK 一次 ──▶ PASSIVE
 *   任意状态 ──切到桌面/其他应用──▶ IDLE 或对应的 SPLASH
 *
 * 边界：只对用户勾选的应用读取界面节点；包过滤器只包含「已勾选应用 + 桌面 + 自身包名占位」，
 * 浏览器/应用商店不进静态过滤列表；不截图、不联网、不保存页面文字。
 */
class AdGuardAccessibilityService : AccessibilityService() {

    private enum class State { IDLE, SPLASH, PASSIVE, WATCH_REDIRECT }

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

    // ---- 配置缓存：收到更新广播时刷新，避免每个事件都读 SharedPreferences ----
    private var selectedPackages: Set<String> = emptySet()
    private var shakePackages: Set<String> = emptySet()
    private var homePackages: Set<String> = emptySet()
    private var redirectTargets: Set<String> = emptySet()
    private var ignoredPackages: Set<String> = SYSTEM_IGNORE_PACKAGES
    private var appliedFilter: Set<String> = emptySet()
    private var receiverRegistered = false

    // ---- 状态机 ----
    private var state = State.IDLE
    private var resumeState = State.PASSIVE
    private var foregroundPackage: String? = null
    private var targetPackage: String? = null
    private var splashSince = 0L
    private var splashHandled = false
    private var clicksInSplash = 0
    private var shakeRecovered = false
    private var lastScanAt = 0L
    private var lastLookupAt = 0L
    private var trailingScanScheduled = false
    private var lastPassiveLookupAt = 0L
    private var lastPassiveActionAt = 0L
    private var watchOrigin: String? = null
    private var watchStartedAt = 0L
    private var pendingHomeConfirm = false
    private var homeConfirmRetries = 0

    private val targetUpdateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            refreshConfig()
            applyPackageFilter()
            val target = targetPackage
            if (target != null && target !in selectedPackages) {
                enterIdle()
                foregroundPackage = null
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // 同一实例被系统重连（未走 onDestroy）时，先清掉上一次连接遗留的定时器与状态机状态
        mainHandler.removeCallbacksAndMessages(null)
        homeConfirmRetries = 0
        enterIdle()
        foregroundPackage = null
        refreshConfig()
        registerUpdateReceiver()
        applyPackageFilter(force = true)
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

    private fun refreshConfig() {
        selectedPackages = QingPingPrefs.selectedPackages(this)
        shakePackages = QingPingPrefs.shakePackages(this)
        homePackages = queryHomePackages()
        redirectTargets = queryRedirectTargets()
        // 系统浮层 + 输入法：它们的窗口切换不代表用户离开了目标应用，不应中断开屏会话
        ignoredPackages = SYSTEM_IGNORE_PACKAGES + try {
            val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
            imm.enabledInputMethodList.map { it.packageName }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * 包过滤器只允许「已勾选应用 + 桌面 + 自身包名」。
     * packageNames 为空数组等于监听所有应用，所以一个都没勾选时必须用自身包名占位。
     */
    private fun applyPackageFilter(force: Boolean = false) {
        val watched = if (selectedPackages.isEmpty()) {
            setOf(packageName)
        } else {
            selectedPackages + homePackages + packageName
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
        GuardRuntime.state = GuardRuntime.STATE_IDLE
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
        if (state == State.IDLE && pkg in selectedPackages && pkg != foregroundPackage &&
            (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)) {
            if (activeWindowPackage() == pkg) {
                logD { "re-enter SPLASH for $pkg after transient home event" }
                foregroundPackage = pkg
                enterSplash(pkg, now)
            }
        }

        if (type == AccessibilityEvent.TYPE_VIEW_CLICKED && pkg in selectedPackages) {
            onViewClicked(pkg, event, now)
        }

        when (state) {
            State.SPLASH -> {
                if (pkg == targetPackage && (type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                        type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)) {
                    handleSplashEvent(pkg, now)
                }
            }
            State.PASSIVE -> {
                if (pkg == targetPackage && type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
                    passiveLookupIfDue(pkg, now)
                }
            }
            else -> Unit
        }
    }

    private fun onWindowStateChanged(pkg: String, now: Long) {
        // 系统浮层 / 输入法窗口切换：不代表离开目标应用，直接忽略
        if (pkg in ignoredPackages) return
        if (pkg in homePackages) {
            // 真机（ColorOS/Android 17）实测：冷启动应用时，系统会在应用 WINDOW_STATE_CHANGED 之后约 10–50ms
            // 补发一次桌面的 WINDOW_STATE_CHANGED（启动窗口阶段）。如果立刻 enterIdle，会把刚进入的 SPLASH
            // 取消掉，后续内容事件不再被处理，首个开屏广告就漏了，摇一摇的 200ms 轮询也来不及生效。
            // 因此桌面事件不立即生效，延迟 HOME_CONFIRM_DELAY_MS 后再用活动窗口确认仍是桌面才 enterIdle。
            mainHandler.removeCallbacks(homeConfirmRunnable)
            pendingHomeConfirm = true
            homeConfirmRetries = 0
            mainHandler.postDelayed(homeConfirmRunnable, HOME_CONFIRM_DELAY_MS)
            return
        }
        val pendingHome = pendingHomeConfirm
        if (pendingHome) {
            // 桌面事件之后很快又切回应用：说明刚才的桌面事件是瞬态的，且用户已离开原应用，按进入新应用处理。
            cancelHomeConfirm()
            foregroundPackage = null
        }
        if (!pendingHome && pkg == foregroundPackage) {
            // 同一应用内的 Activity/窗口变化，不重置开屏会话
            return
        }
        foregroundPackage = pkg
        logD { "window=$pkg fg->$pkg selected=${pkg in selectedPackages} state=$state" }
        if (pkg in selectedPackages) {
            enterSplash(pkg, now)
        } else {
            enterIdle()
        }
    }

    private val homeConfirmRunnable: Runnable = Runnable {
        val top = activeWindowPackage()
        if (top == null) {
            // 转场/桌面重绘时 rootInActiveWindow 可能短暂为空：有限重试；仍取不到就保守按“已离开”处理，
            // 否则 foregroundPackage 会停留在旧应用，用户重新打开同一应用时其 WSC 会被当成同包名窗口变化吞掉。
            if (homeConfirmRetries < MAX_HOME_CONFIRM_RETRIES) {
                homeConfirmRetries++
                mainHandler.postDelayed(homeConfirmRunnable, HOME_CONFIRM_RETRY_MS)
                return@Runnable
            }
            logD { "confirm home: active window unavailable after retries, treat as left (prev=$state fg=$foregroundPackage)" }
            cancelHomeConfirm()
            foregroundPackage = null
            enterIdle()
            return@Runnable
        }
        cancelHomeConfirm()
        when {
            top in homePackages -> {
                if (state == State.IDLE && foregroundPackage == top) return@Runnable
                logD { "confirmed home=$top, enterIdle (prev=$state fg=$foregroundPackage)" }
                foregroundPackage = top
                enterIdle()
            }
            top == targetPackage -> {
                // 刚才的桌面事件是瞬态的，实际仍停在原目标应用：保持当前状态（SPLASH / WATCH_REDIRECT / PASSIVE）
                logD { "confirm home: still in $top, keep state=$state" }
            }
            top in selectedPackages -> {
                foregroundPackage = top
                enterSplash(top, SystemClock.elapsedRealtime())
            }
            else -> {
                foregroundPackage = top
                enterIdle()
            }
        }
    }

    private fun cancelHomeConfirm() {
        mainHandler.removeCallbacks(homeConfirmRunnable)
        pendingHomeConfirm = false
        homeConfirmRetries = 0
    }

    // ======================== 状态迁移 ========================

    private fun enterSplash(pkg: String, now: Long) {
        cancelHomeConfirm()
        cancelTrailingScan()
        cancelWatchTimer()
        mainHandler.removeCallbacks(shakeRunnable)
        mainHandler.removeCallbacks(splashTimeoutRunnable)
        state = State.SPLASH
        GuardRuntime.state = GuardRuntime.STATE_SPLASH
        targetPackage = pkg
        splashSince = now
        splashHandled = false
        clicksInSplash = 0
        shakeRecovered = false
        lastScanAt = 0L
        lastLookupAt = 0L
        lastPassiveLookupAt = 0L
        mainHandler.postDelayed(splashTimeoutRunnable, SPLASH_WINDOW_MS)
        if (pkg in shakePackages) mainHandler.postDelayed(shakeRunnable, SHAKE_POLL_MS)
    }

    private fun enterIdle() {
        cancelHomeConfirm()
        cancelTrailingScan()
        cancelWatchTimer()
        mainHandler.removeCallbacks(shakeRunnable)
        mainHandler.removeCallbacks(splashTimeoutRunnable)
        state = State.IDLE
        GuardRuntime.state = GuardRuntime.STATE_IDLE
        targetPackage = null
        splashHandled = false
        clicksInSplash = 0
        shakeRecovered = false
        resumeState = State.PASSIVE
    }

    private val splashTimeoutRunnable = Runnable {
        if (state == State.SPLASH) {
            cancelTrailingScan()
            mainHandler.removeCallbacks(shakeRunnable)
            state = State.PASSIVE
            GuardRuntime.state = GuardRuntime.STATE_PASSIVE
        }
    }

    private fun cancelTrailingScan() {
        mainHandler.removeCallbacks(trailingScanRunnable)
        trailingScanScheduled = false
    }

    private fun cancelWatchTimer() {
        mainHandler.removeCallbacks(watchRunnable)
        watchOrigin = null
    }

    // ======================== SPLASH：开屏跳过 ========================

    private fun handleSplashEvent(pkg: String, now: Long) {
        if (state != State.SPLASH || targetPackage != pkg || splashHandled) return
        val lookupDue = now - lastLookupAt >= TEXT_LOOKUP_THROTTLE_MS
        val scanDue = now - lastScanAt >= SCAN_THROTTLE_MS
        if (!lookupDue && !scanDue) {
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
            if (lookupDue) {
                lastLookupAt = now
                val candidates = findSkipCandidatesByText(root, pkg)
                try {
                    logD { "splash: textLookup=${candidates.map { it.second }}" }
                    if (tryClickSkipCandidate(root, pkg, candidates, screenArea, hasAdMarkerOnScreen = null)) return
                } finally {
                    recycleCandidates(candidates)
                }
            }

            // 2) 全树回退扫描（650ms 节流）：同样收集多个候选，避免第一个不合格候选挡住后面的按钮
            if (scanDue) {
                lastScanAt = now
                val scan = scanWindow(root)
                try {
                    if (tryClickSkipCandidate(root, pkg, scan.candidates, screenArea, hasAdMarkerOnScreen = scan.hasAdMarker)) return
                } finally {
                    recycleCandidates(scan.candidates)
                }
            }

            // 仍有被节流跳过的检查（例如只做了其中一项）：按到期时间补一次尾部扫描
            if (!lookupDue || !scanDue) scheduleTrailingScan(now)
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
        val lookupWait = (TEXT_LOOKUP_THROTTLE_MS - (now - lastLookupAt)).coerceAtLeast(0L)
        val scanWait = (SCAN_THROTTLE_MS - (now - lastScanAt)).coerceAtLeast(0L)
        val delay = minOf(lookupWait, scanWait).coerceIn(1L, SCAN_THROTTLE_MS)
        mainHandler.postDelayed(trailingScanRunnable, delay)
    }

    private val trailingScanRunnable = Runnable {
        trailingScanScheduled = false
        if (state != State.SPLASH) return@Runnable
        val pkg = targetPackage ?: return@Runnable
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

        splashHandled = true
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
                        if (candidates.size < MAX_SKIP_CANDIDATES && node.isVisibleToUser) {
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

    private fun passiveLookupIfDue(pkg: String, now: Long) {
        if (state != State.PASSIVE || targetPackage != pkg) return
        if (now - lastPassiveLookupAt < PASSIVE_LOOKUP_INTERVAL_MS) return
        lastPassiveLookupAt = now
        if (now - lastPassiveActionAt < PASSIVE_ACTION_COOLDOWN_MS) return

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
                        lastPassiveActionAt = now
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
        if (pkg !in selectedPackages) return
        if (state == State.SPLASH && pkg == targetPackage) {
            clicksInSplash++
            if (clicksInSplash > 0) mainHandler.removeCallbacks(shakeRunnable)
        }
        if (state == State.WATCH_REDIRECT) return

        val source = event.source ?: return
        try {
            val sourcePkg = source.packageName?.toString()
            if (sourcePkg != null && sourcePkg != pkg) return
            val suspected = isSuspectedAdClick(source)
            logD { "click pkg=$pkg state=$state suspected=$suspected text=${source.text} desc=${source.contentDescription}" }
            if (suspected) {
                startWatchRedirect(pkg, now)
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

    private fun startWatchRedirect(origin: String, now: Long) {
        if (state == State.WATCH_REDIRECT) return
        resumeState = state
        watchOrigin = origin
        watchStartedAt = now
        state = State.WATCH_REDIRECT
        GuardRuntime.state = GuardRuntime.STATE_WATCH
        mainHandler.removeCallbacks(watchRunnable)
        mainHandler.postDelayed(watchRunnable, WATCH_POLL_MS)
    }

    /** 轮询前台窗口（而不是动态改 packageNames 把浏览器临时加进监听），避开时序竞态。 */
    private val watchRunnable = object : Runnable {
        override fun run() {
            if (state != State.WATCH_REDIRECT) return
            val origin = watchOrigin
            if (origin == null) {
                enterPostWatchState()
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - watchStartedAt >= WATCH_REDIRECT_MS) {
                enterPostWatchState()
                return
            }
            val top = activeWindowPackage()
            if (top != null && top in ignoredPackages) {
                // 系统浮层（权限弹窗/截屏等）不是跳转目标，继续观察
                mainHandler.postDelayed(this, WATCH_POLL_MS)
                return
            }
            if (top != null && top != origin && top != packageName) {
                when {
                    top in redirectTargets -> {
                        logD { "watch: top=$top is redirect target from $origin, press BACK" }
                        enterPostWatchState()
                        if (performGlobalAction(GLOBAL_ACTION_BACK)) {
                            recordAsync(origin, QingPingDb.KIND_REDIRECT)
                        }
                    }
                    top in homePackages -> {
                        foregroundPackage = top
                        enterIdle()
                    }
                    top in selectedPackages -> {
                        foregroundPackage = top
                        enterSplash(top, now)
                    }
                    else -> {
                        // 跳到其他未监控应用（例如广告拉起购物 App）：不执行返回，只结束本次观察
                        foregroundPackage = top
                        enterIdle()
                    }
                }
                return
            }
            mainHandler.postDelayed(this, WATCH_POLL_MS)
        }
    }

    private fun enterPostWatchState() {
        mainHandler.removeCallbacks(watchRunnable)
        watchOrigin = null
        if (state != State.WATCH_REDIRECT) return
        val now = SystemClock.elapsedRealtime()
        val next = if (resumeState == State.SPLASH && targetPackage != null &&
            now - splashSince <= SPLASH_WINDOW_MS) {
            State.SPLASH
        } else {
            State.PASSIVE
        }
        state = next
        GuardRuntime.state = if (next == State.SPLASH) GuardRuntime.STATE_SPLASH else GuardRuntime.STATE_PASSIVE
    }

    // ======================== 摇一摇自动返回（按应用 opt-in） ========================

    /**
     * 仅当：目标应用开启了 opt-in、处于 SPLASH、会话内 0 点击、尚未成功返回过时，
     * 每 200ms 观察前台包名；若变成非目标/非桌面/非系统包，执行一次 GLOBAL_ACTION_BACK。
     */
    private val shakeRunnable = object : Runnable {
        override fun run() {
            if (state != State.SPLASH && state != State.WATCH_REDIRECT) return
            val pkg = targetPackage ?: return
            if (pkg !in shakePackages || splashHandled || clicksInSplash > 0 || shakeRecovered) return
            val now = SystemClock.elapsedRealtime()
            if (now - splashSince >= SHAKE_WINDOW_MS) return
            if (state == State.WATCH_REDIRECT) {
                // 跳转确认期间不做摇一摇判定，但保持轮询心跳：Watch 结束回到 SPLASH 后继续生效
                mainHandler.postDelayed(this, SHAKE_POLL_MS)
                return
            }

            val top = activeWindowPackage()
            if (top != null && top != pkg && top != packageName) {
                if (top in ignoredPackages) {
                    // 系统浮层 / 输入法不结束开屏会话，继续观察
                    mainHandler.postDelayed(this, SHAKE_POLL_MS)
                    return
                }
                when {
                    top in homePackages -> {
                        foregroundPackage = top
                        enterIdle()
                        return
                    }
                    top in selectedPackages -> {
                        foregroundPackage = top
                        enterSplash(top, now)
                        return
                    }
                    else -> {
                        shakeRecovered = true
                        logD { "shake: top=$top != $pkg during SPLASH, press BACK" }
                        if (performGlobalAction(GLOBAL_ACTION_BACK)) {
                            recordAsync(pkg, QingPingDb.KIND_SHAKE)
                        }
                        return
                    }
                }
            }
            mainHandler.postDelayed(this, SHAKE_POLL_MS)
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
        enterIdle()
        foregroundPackage = null
    }

    companion object {
        const val ACTION_UPDATE_TARGETS = "com.qingping.guard.UPDATE_TARGETS"

        /** API < 33 注册内部广播接收器时用于校验发送方的 signature 级权限（见 AndroidManifest） */
        const val INTERNAL_BROADCAST_PERMISSION = "com.qingping.guard.permission.INTERNAL"
        private const val TAG = "QingPing"

        /** 开屏窗口时长：窗口切换后在此时间内按 SPLASH 处理，之后进入 PASSIVE */
        private const val SPLASH_WINDOW_MS = 12_000L
        private const val SHAKE_WINDOW_MS = 12_000L
        private const val TEXT_LOOKUP_THROTTLE_MS = 200L
        private const val SCAN_THROTTLE_MS = 650L
        private const val MAX_SCAN_NODES = 260
        private const val MAX_SCAN_DEPTH = 18
        private const val MAX_SKIP_CANDIDATES = 8
        private const val MAX_SUBTREE_NODES = 30
        private const val MAX_SUBTREE_DEPTH = 6
        private const val MAX_CLICK_ANCESTOR_DEPTH = 2
        private const val MAX_CLICK_TARGET_AREA_RATIO = 0.25f
        private const val MAX_ATTRIBUTION_ANCESTOR_AREA_RATIO = 0.5f
        private const val WATCH_REDIRECT_MS = 2_500L
        private const val WATCH_POLL_MS = 200L
        private const val PASSIVE_LOOKUP_INTERVAL_MS = 2_000L
        private const val PASSIVE_ACTION_COOLDOWN_MS = 3_000L
        private const val SHAKE_POLL_MS = 200L
        private const val HOME_CONFIRM_DELAY_MS = 300L
        private const val HOME_CONFIRM_RETRY_MS = 150L
        private const val MAX_HOME_CONFIRM_RETRIES = 2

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
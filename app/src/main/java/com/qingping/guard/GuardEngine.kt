package com.qingping.guard

/**
 * 清屏无障碍服务的纯 Kotlin 状态机（不依赖 Android API，时间由调用方以 elapsedRealtime 毫秒传入）：
 *
 *   IDLE ──进入已勾选应用──▶ SPLASH（12s）──点击成功/超时──▶ PASSIVE
 *   PASSIVE ──被点节点子树判定为广告点击──▶ WATCH_REDIRECT（2.5s 轮询）──▶ 返回一次 ──▶ PASSIVE / SPLASH
 *   任意状态 ──切到桌面/其他应用──▶ IDLE 或对应的 SPLASH
 *
 * 职责边界：状态机只做决策并更新自身状态（含节流计时、桌面确认重试计数、摇一摇/跳转观察的判定），
 * 不调度 Handler、不读节点树、不执行返回/记录；副作用由 AdGuardAccessibilityService 根据返回的决策执行，
 * 因此全部迁移路径都可以用 JVM 单测覆盖（见 GuardEngineTest）。
 */
class GuardEngine {

    enum class State { IDLE, SPLASH, PASSIVE, WATCH_REDIRECT }

    data class Config(
        val selfPackage: String = "",
        val selectedPackages: Set<String> = emptySet(),
        val shakePackages: Set<String> = emptySet(),
        val homePackages: Set<String> = emptySet(),
        val redirectTargets: Set<String> = emptySet(),
        val ignoredPackages: Set<String> = emptySet()
    )

    /** 窗口切换事件（TYPE_WINDOW_STATE_CHANGED）的处理结果。 */
    sealed class WindowDecision {
        /** 忽略：系统浮层/输入法，或同一应用内的窗口变化 */
        object Ignore : WindowDecision()

        /** 收到桌面事件：调用方应在 [HOME_CONFIRM_DELAY_MS] 后调用 [onHomeConfirm]（取代旧的桌面确认计时） */
        object StartHomeConfirm : WindowDecision()

        object EnterIdle : WindowDecision()

        data class EnterSplash(val pkg: String) : WindowDecision()
    }

    /** 桌面确认（延迟后读取活动窗口）的结果。 */
    sealed class HomeConfirmDecision {
        data class Retry(val delayMs: Long) : HomeConfirmDecision()

        /** 已确认回到桌面，或无活动窗口且重试耗尽按“已离开”处理：调用方进入 IDLE（清理定时器/运行态） */
        object EnterIdle : HomeConfirmDecision()

        /** 仍是原目标应用（瞬态桌面事件）：保持当前状态不变 */
        object Keep : HomeConfirmDecision()

        data class EnterSplash(val pkg: String) : HomeConfirmDecision()
    }

    /** WATCH_REDIRECT 轮询结果。 */
    sealed class WatchDecision {
        /** 已不在 WATCH_REDIRECT（防御） */
        object Stop : WatchDecision()

        object Continue : WatchDecision()

        /** origin 丢失或观察超时：状态已切回 SPLASH / PASSIVE，调用方只需同步运行态 */
        object PostStateChanged : WatchDecision()

        /** 命中跳转目标：状态已切回 SPLASH / PASSIVE，调用方执行一次返回，成功则记录 origin 的 redirect */
        data class PressBack(val origin: String) : WatchDecision()

        object EnterIdle : WatchDecision()

        data class EnterSplash(val pkg: String) : WatchDecision()
    }

    /** 摇一摇 200ms 轮询结果。 */
    sealed class ShakeDecision {
        object Stop : ShakeDecision()

        object Continue : ShakeDecision()

        /** WATCH_REDIRECT 期间只保持轮询心跳，不做判定 */
        object WaitWatch : ShakeDecision()

        /** 前台变成其他第三方应用：状态机已置 shakeRecovered，调用方执行一次返回并记录 shake */
        object PressBack : ShakeDecision()

        object EnterIdle : ShakeDecision()

        data class EnterSplash(val pkg: String) : ShakeDecision()
    }

    data class ClickPlan(
        /** 本次点击发生在 SPLASH 的目标应用内：调用方应取消摇一摇轮询（点击次数已计入 clicksInSplash） */
        val cancelShake: Boolean,
        /** 是否需要对 event.source 做广告点击归因（WATCH_REDIRECT 中或未勾选应用不需要） */
        val evaluateAttribution: Boolean
    )

    data class SplashDue(val lookupDue: Boolean, val scanDue: Boolean)

    private var config = Config()

    var state: State = State.IDLE
        private set
    var resumeState: State = State.PASSIVE
        private set
    var foregroundPackage: String? = null
        private set
    var targetPackage: String? = null
        private set
    var splashSince: Long = 0L
        private set
    var splashHandled: Boolean = false
        private set
    var clicksInSplash: Int = 0
        private set
    var shakeRecovered: Boolean = false
        private set
    var lastLookupAt: Long = 0L
        private set
    var lastScanAt: Long = 0L
        private set
    var lastPassiveLookupAt: Long = 0L
        private set
    var lastPassiveActionAt: Long = 0L
        private set
    var lastSelfClickAt: Long = 0L
        private set
    var watchOrigin: String? = null
        private set
    var watchStartedAt: Long = 0L
        private set
    var pendingHomeConfirm: Boolean = false
        private set
    var homeConfirmRetries: Int = 0
        private set

    val selectedPackages: Set<String> get() = config.selectedPackages
    val shakePackages: Set<String> get() = config.shakePackages
    val homePackages: Set<String> get() = config.homePackages
    val redirectTargets: Set<String> get() = config.redirectTargets
    val ignoredPackages: Set<String> get() = config.ignoredPackages

    fun isSelected(pkg: String): Boolean = pkg in config.selectedPackages

    fun isShakeEnabled(pkg: String): Boolean = pkg in config.shakePackages

    fun updateConfig(newConfig: Config) {
        config = newConfig
    }

    /**
     * 配置变更（勾选 / 摇一摇）：更新配置；若当前目标应用已被取消勾选则回到 IDLE 并清空前台包名。
     * @return true 表示状态发生了需要调用方清理定时器与运行态的变化
     */
    fun onConfigUpdated(newConfig: Config): Boolean {
        config = newConfig
        val target = targetPackage
        if (target != null && target !in config.selectedPackages) {
            enterIdle()
            foregroundPackage = null
            return true
        }
        return false
    }

    /** 服务重连 / 中断时回到初始状态（清掉全部内存状态与节流计时）。 */
    fun reset() {
        cancelPendingHomeConfirm()
        state = State.IDLE
        resumeState = State.PASSIVE
        foregroundPackage = null
        targetPackage = null
        splashSince = 0L
        splashHandled = false
        clicksInSplash = 0
        shakeRecovered = false
        lastLookupAt = 0L
        lastScanAt = 0L
        lastPassiveLookupAt = 0L
        lastPassiveActionAt = 0L
        lastSelfClickAt = 0L
        watchOrigin = null
        watchStartedAt = 0L
    }

    /** 进入新会话前先清除挂起的桌面确认（与旧实现里 enterSplash/enterIdle 统一 cancelHomeConfirm 等价）。 */
    private fun cancelPendingHomeConfirm() {
        pendingHomeConfirm = false
        homeConfirmRetries = 0
    }

    private fun enterSplash(pkg: String, now: Long) {
        cancelPendingHomeConfirm()
        state = State.SPLASH
        targetPackage = pkg
        splashSince = now
        splashHandled = false
        clicksInSplash = 0
        shakeRecovered = false
        lastScanAt = 0L
        lastLookupAt = 0L
        lastPassiveLookupAt = 0L
        watchOrigin = null
        watchStartedAt = 0L
    }

    private fun enterIdle() {
        cancelPendingHomeConfirm()
        state = State.IDLE
        targetPackage = null
        splashHandled = false
        clicksInSplash = 0
        shakeRecovered = false
        resumeState = State.PASSIVE
        watchOrigin = null
        watchStartedAt = 0L
    }

    fun onWindowStateChanged(pkg: String, now: Long): WindowDecision {
        if (pkg in config.ignoredPackages) return WindowDecision.Ignore
        if (pkg in config.homePackages) {
            // 冷启动应用时系统可能在应用 WSC 之后 10–50ms 补发一次桌面 WSC，因此桌面事件延迟确认
            pendingHomeConfirm = true
            homeConfirmRetries = 0
            return WindowDecision.StartHomeConfirm
        }
        val pendingHome = pendingHomeConfirm
        if (pendingHome) {
            // 桌面事件之后很快又切回应用：刚才的桌面事件是瞬态的，且用户已离开原应用，按进入新应用处理
            cancelPendingHomeConfirm()
            foregroundPackage = null
        }
        if (!pendingHome && pkg == foregroundPackage) {
            // 同一应用内的 Activity / 窗口变化，不重置开屏会话
            return WindowDecision.Ignore
        }
        foregroundPackage = pkg
        return if (pkg in config.selectedPackages) {
            enterSplash(pkg, now)
            WindowDecision.EnterSplash(pkg)
        } else {
            enterIdle()
            WindowDecision.EnterIdle
        }
    }

    /**
     * 桌面确认：延迟后读取活动窗口包名 top（可能为 null）。
     * top 为 null 时有限重试，仍取不到就保守按“已离开”处理，否则 foregroundPackage 会停留在旧应用，
     * 用户重新打开同一应用时其 WSC 会被当成同包名窗口变化吞掉。
     */
    fun onHomeConfirm(now: Long, top: String?): HomeConfirmDecision {
        if (top == null) {
            if (homeConfirmRetries < MAX_HOME_CONFIRM_RETRIES) {
                homeConfirmRetries++
                return HomeConfirmDecision.Retry(HOME_CONFIRM_RETRY_MS)
            }
            cancelPendingHomeConfirm()
            foregroundPackage = null
            enterIdle()
            return HomeConfirmDecision.EnterIdle
        }
        cancelPendingHomeConfirm()
        return when {
            top in config.homePackages -> {
                if (state == State.IDLE && foregroundPackage == top) {
                    HomeConfirmDecision.Keep
                } else {
                    foregroundPackage = top
                    enterIdle()
                    HomeConfirmDecision.EnterIdle
                }
            }
            top == targetPackage -> HomeConfirmDecision.Keep
            top in config.selectedPackages -> {
                foregroundPackage = top
                enterSplash(top, now)
                HomeConfirmDecision.EnterSplash(top)
            }
            else -> {
                foregroundPackage = top
                enterIdle()
                HomeConfirmDecision.EnterIdle
            }
        }
    }

    /** 兜底：IDLE 下收到已勾选应用的事件且已确认它是活动窗口时，重新进入 SPLASH。 */
    fun onReenterSplash(pkg: String, now: Long): Boolean {
        if (state != State.IDLE || pkg !in config.selectedPackages || pkg == foregroundPackage) return false
        foregroundPackage = pkg
        enterSplash(pkg, now)
        return true
    }

    /** SPLASH 窗口到期：SPLASH → PASSIVE。返回 true 表示发生了迁移。 */
    fun onSplashTimeout(): Boolean {
        if (state != State.SPLASH) return false
        state = State.PASSIVE
        return true
    }

    // ---- SPLASH 节流：文本查找 200ms / 全树扫描 650ms ----

    fun splashCheckDue(now: Long): SplashDue = SplashDue(
        lookupDue = now - lastLookupAt >= TEXT_LOOKUP_THROTTLE_MS,
        scanDue = now - lastScanAt >= SCAN_THROTTLE_MS
    )

    fun markLookupAt(now: Long) {
        lastLookupAt = now
    }

    fun markScanAt(now: Long) {
        lastScanAt = now
    }

    /**
     * 固定的 SPLASH 稀疏补扫时点（相对 splashSince 的毫秒偏移）中第 index 个时点相对 now 的剩余延迟。
     * 补扫不再自我续排：每个时点最多触发一次节流检查，5.5 秒后只靠内容/窗口事件触发。
     */
    fun nextSplashTickDelay(index: Int, now: Long): Long {
        val offset = SPLASH_TICKS_MS[index]
        return (splashSince + offset - now).coerceAtLeast(0L)
    }

    /** 记录服务自己执行 ACTION_CLICK 的时刻，用于过滤随后由该动作触发的 TYPE_VIEW_CLICKED 回声。 */
    fun markSelfClick(now: Long) {
        lastSelfClickAt = now
    }

    /** 是否是自己点击动作触发的点击事件回声（[SELF_CLICK_IGNORE_MS] 窗口内）。 */
    fun isSelfClickEcho(now: Long): Boolean =
        lastSelfClickAt > 0L && now >= lastSelfClickAt && now - lastSelfClickAt <= SELF_CLICK_IGNORE_MS

    fun markSplashHandled() {
        splashHandled = true
    }

    // ---- PASSIVE 低频文本兜底 ----

    /** 低频兜底是否到期：间隔 2 秒，且距上次成功动作 ≥3 秒（冷却期内也消耗本次间隔计时，与旧实现一致）。 */
    fun planPassiveLookup(now: Long): Boolean {
        if (state != State.PASSIVE) return false
        if (now - lastPassiveLookupAt < PASSIVE_LOOKUP_INTERVAL_MS) return false
        lastPassiveLookupAt = now
        return now - lastPassiveActionAt >= PASSIVE_ACTION_COOLDOWN_MS
    }

    fun markPassiveAction(now: Long) {
        lastPassiveActionAt = now
    }

    // ---- 点击归因 / WATCH_REDIRECT ----

    /** 点击事件预处理：未勾选应用返回 null；SPLASH 目标应用内点击计入 clicksInSplash。 */
    fun planClick(pkg: String): ClickPlan? {
        if (pkg !in config.selectedPackages) return null
        var cancelShake = false
        if (state == State.SPLASH && pkg == targetPackage) {
            clicksInSplash++
            cancelShake = true
        }
        // 只在 SPLASH / PASSIVE 做广告点击归因：IDLE 下没有对应会话，进入 WATCH 后无法回到正确状态
        val evaluateAttribution = state == State.SPLASH || state == State.PASSIVE
        return ClickPlan(cancelShake, evaluateAttribution = evaluateAttribution)
    }

    /** 归因结果为疑似广告点击时进入 WATCH_REDIRECT；返回 true 表示已进入。 */
    fun startWatchIfSuspected(origin: String, suspected: Boolean, now: Long): Boolean {
        if (!suspected || state == State.WATCH_REDIRECT) return false
        if (state != State.SPLASH && state != State.PASSIVE) return false
        resumeState = state
        watchOrigin = origin
        watchStartedAt = now
        state = State.WATCH_REDIRECT
        return true
    }

    /**
     * WATCH_REDIRECT 的单次轮询判定。topProvider 只在需要读取前台窗口时调用（保持旧实现的延迟读取时机）。
     */
    fun onWatchPoll(now: Long, topProvider: () -> String?): WatchDecision {
        if (state != State.WATCH_REDIRECT) return WatchDecision.Stop
        val origin = watchOrigin
        if (origin == null) {
            enterPostWatchState(now)
            return WatchDecision.PostStateChanged
        }
        if (now - watchStartedAt >= WATCH_REDIRECT_MS) {
            enterPostWatchState(now)
            return WatchDecision.PostStateChanged
        }
        val top = topProvider()
        if (top != null && top in config.ignoredPackages) {
            // 系统浮层（权限弹窗/截屏等）不是跳转目标，继续观察
            return WatchDecision.Continue
        }
        if (top != null && top != origin && top != config.selfPackage) {
            return when {
                top in config.redirectTargets -> {
                    enterPostWatchState(now)
                    WatchDecision.PressBack(origin)
                }
                top in config.homePackages -> {
                    foregroundPackage = top
                    enterIdle()
                    WatchDecision.EnterIdle
                }
                top in config.selectedPackages -> {
                    foregroundPackage = top
                    enterSplash(top, now)
                    WatchDecision.EnterSplash(top)
                }
                else -> {
                    // 跳到其他未监控应用（例如广告拉起购物 App）：不执行返回，只结束本次观察
                    foregroundPackage = top
                    enterIdle()
                    WatchDecision.EnterIdle
                }
            }
        }
        return WatchDecision.Continue
    }

    private fun enterPostWatchState(now: Long) {
        watchOrigin = null
        if (state != State.WATCH_REDIRECT) return
        val next = if (resumeState == State.SPLASH && targetPackage != null &&
            now - splashSince <= SPLASH_WINDOW_MS) {
            State.SPLASH
        } else {
            State.PASSIVE
        }
        state = next
    }

    // ---- 摇一摇自动返回（按应用 opt-in） ----

    /**
     * 仅当：目标应用开启了 opt-in、处于 SPLASH（或 WATCH_REDIRECT 仅保持心跳）、会话内 0 点击、尚未成功返回过时，
     * 每 200ms 观察前台包名；若变成非目标/非桌面/非系统包，置 shakeRecovered 并由调用方执行一次返回。
     */
    fun onShakePoll(now: Long, topProvider: () -> String?): ShakeDecision {
        if (state != State.SPLASH && state != State.WATCH_REDIRECT) return ShakeDecision.Stop
        val pkg = targetPackage ?: return ShakeDecision.Stop
        if (pkg !in config.shakePackages || splashHandled || clicksInSplash > 0 || shakeRecovered) return ShakeDecision.Stop
        if (now - splashSince >= SHAKE_WINDOW_MS) return ShakeDecision.Stop
        if (state == State.WATCH_REDIRECT) {
            // 跳转确认期间不做摇一摇判定，但保持轮询心跳：Watch 结束回到 SPLASH 后继续生效
            return ShakeDecision.WaitWatch
        }

        val top = topProvider()
        if (top != null && top != pkg && top != config.selfPackage) {
            if (top in config.ignoredPackages) return ShakeDecision.Continue
            return when {
                top in config.homePackages -> {
                    foregroundPackage = top
                    enterIdle()
                    ShakeDecision.EnterIdle
                }
                top in config.selectedPackages -> {
                    foregroundPackage = top
                    enterSplash(top, now)
                    ShakeDecision.EnterSplash(top)
                }
                else -> {
                    shakeRecovered = true
                    ShakeDecision.PressBack
                }
            }
        }
        return ShakeDecision.Continue
    }

    companion object {
        /** 开屏窗口时长：进入已勾选应用后在此时间内按 SPLASH 处理，之后进入 PASSIVE */
        const val SPLASH_WINDOW_MS = 12_000L
        const val SHAKE_WINDOW_MS = 12_000L
        const val TEXT_LOOKUP_THROTTLE_MS = 200L
        const val SCAN_THROTTLE_MS = 650L
        const val WATCH_REDIRECT_MS = 2_500L
        const val PASSIVE_LOOKUP_INTERVAL_MS = 2_000L
        const val PASSIVE_ACTION_COOLDOWN_MS = 3_000L
        const val HOME_CONFIRM_DELAY_MS = 300L
        const val HOME_CONFIRM_RETRY_MS = 150L
        const val MAX_HOME_CONFIRM_RETRIES = 2

        /** 点击 ACTION_CLICK 后忽略自身触发的 TYPE_VIEW_CLICKED 回声窗口 */
        const val SELF_CLICK_IGNORE_MS = 500L

        /**
         * SPLASH 固定稀疏补扫时点（相对 splashSince 的毫秒偏移）：不依赖应用是否发送内容事件，
         * 也不再像旧尾部补扫那样自我续排；每个时点仍受文本查找 200ms / 全树扫描 650ms 节流约束。
         */
        val SPLASH_TICKS_MS = longArrayOf(150, 350, 600, 1000, 1500, 2200, 3000, 4000, 5500)
    }
}
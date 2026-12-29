package com.qingping.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GuardEngine 纯函数状态机单测（不依赖 Android API）：
 * 覆盖 IDLE/SPLASH/PASSIVE/WATCH_REDIRECT 全部迁移路径、桌面事件延迟确认与重试、SPLASH 节流、
 * PASSIVE 冷却、点击归因入口、WATCH 轮询分支、摇一摇 opt-in 判定与窗口分类。
 */
class GuardEngineTest {

    private companion object {
        const val APP = "com.example.app"
        const val OTHER = "com.example.other"
        const val SHAKE = "com.example.shake"
        const val UNSELECTED = "com.example.shop"
        const val HOME = "com.example.home"
        const val CHROME = "com.example.chrome"
        const val SYSTEM_UI = "com.android.systemui"
        const val SELF = "com.qingping.guard"
        val SPLASH_TICKS = longArrayOf(150, 350, 600, 1000, 1500, 2200, 3000, 4000, 5500)
    }

    private fun defaultConfig() = GuardEngine.Config(
        selfPackage = SELF,
        selectedPackages = setOf(APP, OTHER, SHAKE),
        shakePackages = setOf(SHAKE),
        homePackages = setOf(HOME),
        redirectTargets = setOf(CHROME),
        ignoredPackages = setOf(SYSTEM_UI)
    )

    private fun engine(config: GuardEngine.Config = defaultConfig()): GuardEngine =
        GuardEngine().apply { updateConfig(config) }

    private fun GuardEngine.enterSplash(pkg: String = APP, now: Long = 1_000L) {
        assertEquals(GuardEngine.WindowDecision.EnterSplash(pkg), onWindowStateChanged(pkg, now))
        assertEquals(GuardEngine.State.SPLASH, state)
    }

    @Test
    fun windowStateEntersSplashAndIgnoresSystemUiOrSamePackage() {
        val e = engine()
        assertEquals(GuardEngine.WindowDecision.Ignore, e.onWindowStateChanged(SYSTEM_UI, 100L))
        assertEquals(GuardEngine.State.IDLE, e.state)

        assertEquals(GuardEngine.WindowDecision.EnterSplash(APP), e.onWindowStateChanged(APP, 1_000L))
        assertEquals(GuardEngine.State.SPLASH, e.state)
        assertEquals(APP, e.targetPackage)
        assertEquals(APP, e.foregroundPackage)
        assertEquals(1_000L, e.splashSince)

        // 同一应用内的窗口变化不重置开屏会话
        assertEquals(GuardEngine.WindowDecision.Ignore, e.onWindowStateChanged(APP, 1_500L))
        assertEquals(GuardEngine.State.SPLASH, e.state)
        assertEquals(1_000L, e.splashSince)

        // 切到未勾选应用：回到 IDLE，并保留前台包名以去重
        assertEquals(GuardEngine.WindowDecision.EnterIdle, e.onWindowStateChanged(UNSELECTED, 2_000L))
        assertEquals(GuardEngine.State.IDLE, e.state)
        assertNull(e.targetPackage)
        assertEquals(UNSELECTED, e.foregroundPackage)
        // 再次收到同一个未勾选应用窗口变化：忽略
        assertEquals(GuardEngine.WindowDecision.Ignore, e.onWindowStateChanged(UNSELECTED, 2_100L))
    }

    @Test
    fun transientHomeEventIsClearedByFollowingAppWindow() {
        val e = engine()
        e.enterSplash(APP, 1_000L)

        assertEquals(GuardEngine.WindowDecision.StartHomeConfirm, e.onWindowStateChanged(HOME, 1_100L))
        assertTrue(e.pendingHomeConfirm)
        assertEquals(0, e.homeConfirmRetries)
        assertEquals(GuardEngine.State.SPLASH, e.state)

        // 桌面事件后很快回到已勾选应用：桌面事件是瞬态的，按重新进入应用处理
        assertEquals(GuardEngine.WindowDecision.EnterSplash(APP), e.onWindowStateChanged(APP, 1_200L))
        assertFalse(e.pendingHomeConfirm)
        assertEquals(GuardEngine.State.SPLASH, e.state)
        assertEquals(1_200L, e.splashSince)
        assertEquals(APP, e.targetPackage)
    }

    @Test
    fun homeConfirmRetriesThenFallsBackToIdleWhenTopUnavailable() {
        val e = engine()
        assertEquals(GuardEngine.WindowDecision.StartHomeConfirm, e.onWindowStateChanged(HOME, 100L))

        assertEquals(GuardEngine.HomeConfirmDecision.Retry(GuardEngine.HOME_CONFIRM_RETRY_MS), e.onHomeConfirm(400L, null))
        assertEquals(1, e.homeConfirmRetries)
        assertTrue(e.pendingHomeConfirm)

        assertEquals(GuardEngine.HomeConfirmDecision.Retry(GuardEngine.HOME_CONFIRM_RETRY_MS), e.onHomeConfirm(550L, null))
        assertEquals(2, e.homeConfirmRetries)
        assertTrue(e.pendingHomeConfirm)

        assertEquals(GuardEngine.HomeConfirmDecision.EnterIdle, e.onHomeConfirm(700L, null))
        assertEquals(GuardEngine.State.IDLE, e.state)
        assertNull(e.foregroundPackage)
        assertFalse(e.pendingHomeConfirm)
        assertEquals(0, e.homeConfirmRetries)
    }

    @Test
    fun homeConfirmKeepsSplashWhenStillInTargetApp() {
        val e = engine()
        e.enterSplash(APP, 1_000L)
        assertEquals(GuardEngine.WindowDecision.StartHomeConfirm, e.onWindowStateChanged(HOME, 1_100L))

        assertEquals(GuardEngine.HomeConfirmDecision.Keep, e.onHomeConfirm(1_400L, APP))
        assertEquals(GuardEngine.State.SPLASH, e.state)
        assertEquals(APP, e.targetPackage)
        assertFalse(e.pendingHomeConfirm)
        assertEquals(0, e.homeConfirmRetries)
    }

    @Test
    fun homeConfirmClassifiesTopPackage() {
        // 确认回到桌面
        engine().let { e ->
            e.enterSplash(APP, 1_000L)
            e.onWindowStateChanged(HOME, 1_100L)
            assertEquals(GuardEngine.HomeConfirmDecision.EnterIdle, e.onHomeConfirm(1_400L, HOME))
            assertEquals(GuardEngine.State.IDLE, e.state)
            assertEquals(HOME, e.foregroundPackage)
            assertNull(e.targetPackage)
        }
        // 已处于桌面且前台也是桌面：重复确认保持 IDLE
        engine().let { e ->
            assertEquals(GuardEngine.WindowDecision.StartHomeConfirm, e.onWindowStateChanged(HOME, 100L))
            assertEquals(GuardEngine.HomeConfirmDecision.EnterIdle, e.onHomeConfirm(400L, HOME))
            assertEquals(HOME, e.foregroundPackage)
            assertEquals(GuardEngine.WindowDecision.StartHomeConfirm, e.onWindowStateChanged(HOME, 500L))
            assertEquals(GuardEngine.HomeConfirmDecision.Keep, e.onHomeConfirm(800L, HOME))
            assertEquals(GuardEngine.State.IDLE, e.state)
        }
        // 确认停在另一个已勾选应用：进入它的 SPLASH
        engine().let { e ->
            e.enterSplash(APP, 1_000L)
            e.onWindowStateChanged(HOME, 1_100L)
            assertEquals(GuardEngine.HomeConfirmDecision.EnterSplash(OTHER), e.onHomeConfirm(1_400L, OTHER))
            assertEquals(GuardEngine.State.SPLASH, e.state)
            assertEquals(OTHER, e.targetPackage)
            assertEquals(OTHER, e.foregroundPackage)
            assertEquals(1_400L, e.splashSince)
        }
        // 确认停在其他未监控应用：进入 IDLE 并记录前台
        engine().let { e ->
            e.enterSplash(APP, 1_000L)
            e.onWindowStateChanged(HOME, 1_100L)
            assertEquals(GuardEngine.HomeConfirmDecision.EnterIdle, e.onHomeConfirm(1_400L, UNSELECTED))
            assertEquals(GuardEngine.State.IDLE, e.state)
            assertEquals(UNSELECTED, e.foregroundPackage)
            assertNull(e.targetPackage)
        }
    }

    @Test
    fun configUpdateDropsTargetOnlyWhenItIsNoLongerSelected() {
        val e = engine()
        e.enterSplash(APP, 1_000L)

        val withoutApp = defaultConfig().copy(selectedPackages = setOf(OTHER, SHAKE))
        assertTrue(e.onConfigUpdated(withoutApp))
        assertEquals(GuardEngine.State.IDLE, e.state)
        assertNull(e.targetPackage)
        assertNull(e.foregroundPackage)
        assertFalse(e.isSelected(APP))

        e.enterSplash(OTHER, 2_000L)
        assertEquals(false, e.onConfigUpdated(withoutApp))
        assertEquals(GuardEngine.State.SPLASH, e.state)
        assertEquals(OTHER, e.targetPackage)
    }

    @Test
    fun splashTimeoutOnlyTransitionsFromSplash() {
        val e = engine()
        assertFalse(e.onSplashTimeout())
        assertEquals(GuardEngine.State.IDLE, e.state)

        e.enterSplash(APP, 1_000L)
        assertTrue(e.onSplashTimeout())
        assertEquals(GuardEngine.State.PASSIVE, e.state)
        assertEquals(APP, e.targetPackage)
        assertFalse(e.onSplashTimeout())
    }

    @Test
    fun splashThrottleSeparatesTextLookupAndFullScan() {
        val e = engine()
        e.enterSplash(APP, 1_000L)
        assertEquals(GuardEngine.SplashDue(true, true), e.splashCheckDue(1_000L))

        e.markLookupAt(1_000L)
        assertEquals(GuardEngine.SplashDue(false, true), e.splashCheckDue(1_100L))
        e.markScanAt(1_100L)
        // 文本查找还差 100ms、全树扫描还差 650ms；节流只决定是否到期，不再生成自我续排的尾部补扫
        assertEquals(GuardEngine.SplashDue(false, false), e.splashCheckDue(1_199L))

        assertEquals(GuardEngine.SplashDue(true, false), e.splashCheckDue(1_200L))
        e.markLookupAt(1_200L)

        // 650ms 后全树扫描也到期
        assertEquals(GuardEngine.SplashDue(true, true), e.splashCheckDue(1_750L))
    }

    @Test
    fun splashFallbackTicksAreFixedSparseAndBounded() {
        val e = engine()
        e.enterSplash(APP, 1_000L)
        // 固定稀疏时点：严格递增、最早 150ms、最晚 5500ms（仍在 12s 开屏窗口内，之后只靠事件触发）
        val ticks = GuardEngine.SPLASH_TICKS_MS
        assertEquals(150L, ticks.first())
        assertEquals(5_500L, ticks.last())
        for (i in 1 until ticks.size) {
            assertTrue("时点必须严格递增", ticks[i] > ticks[i - 1])
        }
        assertEquals(SPLASH_TICKS.size, ticks.size)
        assertTrue(ticks.last() < GuardEngine.SPLASH_WINDOW_MS)

        // 相对 splashSince 的剩余延迟
        assertEquals(150L, e.nextSplashTickDelay(0, 1_000L))
        assertEquals(1_500L, e.nextSplashTickDelay(4, 1_000L)) // 时点 1500ms 相对 splashSince=1000 → 还剩 1500ms
        assertEquals(200L, e.nextSplashTickDelay(0, 950L))     // 时点 1150ms，now=950 → 还剩 200ms
        assertEquals(0L, e.nextSplashTickDelay(0, 2_000L))     // 已过期返回 0，由调用方立即触发一次
    }

    @Test
    fun selfClickEchoIsIgnoredOnlyInsideWindow() {
        val e = engine()
        assertFalse(e.isSelfClickEcho(1_000L))
        e.markSelfClick(1_000L)
        // 自身 ACTION_CLICK 触发的 TYPE_VIEW_CLICKED 回声：窗口内（含边界）忽略
        assertTrue(e.isSelfClickEcho(1_000L))
        assertTrue(e.isSelfClickEcho(1_499L))
        assertTrue(e.isSelfClickEcho(1_500L))
        // 超过 500ms 后恢复正常归因；时钟回退时也不误吞
        assertFalse(e.isSelfClickEcho(1_501L))
        assertFalse(e.isSelfClickEcho(999L))

        e.reset()
        assertEquals(0L, e.lastSelfClickAt)
        assertFalse(e.isSelfClickEcho(1_000L))
    }

    @Test
    fun enteringNewSplashResetsThrottleAndPerSessionCounters() {
        val e = engine()
        e.enterSplash(APP, 1_000L)
        e.markLookupAt(1_000L)
        e.markScanAt(1_000L)
        e.markSplashHandled()
        assertEquals(GuardEngine.ClickPlan(cancelShake = true, evaluateAttribution = true), e.planClick(APP))
        assertEquals(1, e.clicksInSplash)
        e.markPassiveAction(1_000L)
        assertEquals(GuardEngine.SplashDue(false, false), e.splashCheckDue(1_100L))

        e.enterSplash(OTHER, 2_000L)
        assertEquals(0L, e.lastLookupAt)
        assertEquals(0L, e.lastScanAt)
        assertEquals(0L, e.lastPassiveLookupAt)
        assertFalse(e.splashHandled)
        assertEquals(0, e.clicksInSplash)
        assertFalse(e.shakeRecovered)
        assertEquals(GuardEngine.SplashDue(true, true), e.splashCheckDue(2_000L))
        // 跨会话的冷却时间仍保留（lastPassiveActionAt 不清）
        assertEquals(1_000L, e.lastPassiveActionAt)
    }

    @Test
    fun passiveLookupRespectsIntervalAndActionCooldown() {
        val e = engine()
        assertFalse(e.planPassiveLookup(100_000L))
        e.enterSplash(APP, 1_000L)
        assertFalse(e.planPassiveLookup(100_000L))
        assertTrue(e.onSplashTimeout())

        // 首次：距上次动作 3100ms ≥ 3000ms 冷却且距上次查找 ≥ 2000ms
        assertTrue(e.planPassiveLookup(3_100L))
        assertEquals(3_100L, e.lastPassiveLookupAt)
        // 间隔不足 2s
        assertFalse(e.planPassiveLookup(3_500L))
        assertEquals(3_100L, e.lastPassiveLookupAt)

        e.markPassiveAction(3_100L)
        // 间隔到了但冷却不足 3s：消耗本次间隔计时并返回 false
        assertFalse(e.planPassiveLookup(5_101L))
        assertEquals(5_101L, e.lastPassiveLookupAt)
        assertFalse(e.planPassiveLookup(5_200L))
        assertEquals(5_101L, e.lastPassiveLookupAt)
        // 间隔与冷却都满足
        assertTrue(e.planPassiveLookup(7_101L))
        assertEquals(7_101L, e.lastPassiveLookupAt)
    }

    @Test
    fun clickPlanCountsSplashClicksAndSkipsAttributionDuringWatch() {
        val e = engine()
        assertNull(e.planClick(UNSELECTED))

        e.enterSplash(APP, 1_000L)
        assertEquals(GuardEngine.ClickPlan(cancelShake = true, evaluateAttribution = true), e.planClick(APP))
        assertEquals(1, e.clicksInSplash)
        // 非目标（其他已勾选应用）的点击不计数、不取消摇一摇
        assertEquals(GuardEngine.ClickPlan(cancelShake = false, evaluateAttribution = true), e.planClick(OTHER))
        assertEquals(1, e.clicksInSplash)

        assertFalse(e.startWatchIfSuspected(APP, suspected = false, now = 1_200L))
        assertEquals(GuardEngine.State.SPLASH, e.state)
        assertTrue(e.startWatchIfSuspected(APP, suspected = true, now = 1_200L))
        assertEquals(GuardEngine.State.WATCH_REDIRECT, e.state)
        assertEquals(GuardEngine.State.SPLASH, e.resumeState)
        assertEquals(APP, e.watchOrigin)
        assertEquals(1_200L, e.watchStartedAt)

        // WATCH 期间再点击：不计数、不再做归因
        assertEquals(GuardEngine.ClickPlan(cancelShake = false, evaluateAttribution = false), e.planClick(APP))
        assertEquals(1, e.clicksInSplash)
        assertFalse(e.startWatchIfSuspected(APP, suspected = true, now = 1_300L))
        assertEquals(1_200L, e.watchStartedAt)
    }

    @Test
    fun idleClickIsNotAttributedAndNeverStartsWatch() {
        val e = engine()
        assertEquals(GuardEngine.State.IDLE, e.state)
        // IDLE 下已勾选应用的点击不做广告归因、不计入开屏点击、不进入 WATCH
        assertEquals(GuardEngine.ClickPlan(cancelShake = false, evaluateAttribution = false), e.planClick(APP))
        assertEquals(0, e.clicksInSplash)
        assertFalse(e.startWatchIfSuspected(APP, suspected = true, now = 1_100L))
        assertEquals(GuardEngine.State.IDLE, e.state)
        assertNull(e.watchOrigin)

        // PASSIVE 下仍可进入 WATCH；超时后回到 PASSIVE
        e.enterSplash(APP, 1_000L)
        assertTrue(e.onSplashTimeout())
        assertEquals(GuardEngine.ClickPlan(cancelShake = false, evaluateAttribution = true), e.planClick(APP))
        assertTrue(e.startWatchIfSuspected(APP, suspected = true, now = 20_000L))
        assertEquals(GuardEngine.State.WATCH_REDIRECT, e.state)
        assertEquals(GuardEngine.State.PASSIVE, e.resumeState)
        assertEquals(GuardEngine.WatchDecision.PostStateChanged, e.onWatchPoll(20_000L + GuardEngine.WATCH_REDIRECT_MS) { null })
        assertEquals(GuardEngine.State.PASSIVE, e.state)
        assertEquals(APP, e.targetPackage)
    }

    @Test
    fun watchTimeoutReturnsToSplashWithinWindowOrPassiveAfter() {
        // 仍在 12s 开屏窗口内 → 回到 SPLASH
        engine().let { e ->
            e.enterSplash(APP, 1_000L)
            assertTrue(e.startWatchIfSuspected(APP, suspected = true, now = 1_000L))
            assertEquals(
                GuardEngine.WatchDecision.Continue,
                e.onWatchPoll(1_200L) { APP }
            )
            assertEquals(
                GuardEngine.WatchDecision.PostStateChanged,
                e.onWatchPoll(1_000L + GuardEngine.WATCH_REDIRECT_MS) { CHROME }
            )
            assertEquals(GuardEngine.State.SPLASH, e.state)
            assertNull(e.watchOrigin)
        }
        // 边界：正好 12s → 仍回到 SPLASH
        engine().let { e ->
            e.enterSplash(APP, 1_000L)
            assertTrue(e.startWatchIfSuspected(APP, suspected = true, now = 1_000L))
            assertEquals(
                GuardEngine.WatchDecision.PostStateChanged,
                e.onWatchPoll(1_000L + GuardEngine.SPLASH_WINDOW_MS) { null }
            )
            assertEquals(GuardEngine.State.SPLASH, e.state)
        }
        // 超过 12s → 回到 PASSIVE
        engine().let { e ->
            e.enterSplash(APP, 1_000L)
            assertTrue(e.startWatchIfSuspected(APP, suspected = true, now = 1_000L))
            assertEquals(
                GuardEngine.WatchDecision.PostStateChanged,
                e.onWatchPoll(1_000L + GuardEngine.SPLASH_WINDOW_MS + 1L) { null }
            )
            assertEquals(GuardEngine.State.PASSIVE, e.state)
        }
        // 不在 WATCH 状态时防御性返回 Stop，且不读取前台窗口
        engine().let { e ->
            e.enterSplash(APP, 1_000L)
            assertEquals(
                GuardEngine.WatchDecision.Stop,
                e.onWatchPoll(1_200L) { error("should not read top outside WATCH") }
            )
        }
    }

    @Test
    fun watchPollClassifiesTopPackage() {
        fun inWatch(): GuardEngine = engine().also {
            it.enterSplash(APP, 1_000L)
            assertTrue(it.startWatchIfSuspected(APP, suspected = true, now = 1_000L))
        }

        // 未变化 / 系统浮层 / 自身 / null：继续观察
        for (top in listOf(APP, SYSTEM_UI, SELF, null)) {
            val e = inWatch()
            assertEquals(GuardEngine.WatchDecision.Continue, e.onWatchPoll(1_200L) { top })
            assertEquals(GuardEngine.State.WATCH_REDIRECT, e.state)
            assertEquals(APP, e.watchOrigin)
        }

        // 命中跳转目标：返回一次，状态回到 post-watch
        inWatch().let { e ->
            assertEquals(GuardEngine.WatchDecision.PressBack(APP), e.onWatchPoll(1_200L) { CHROME })
            assertEquals(GuardEngine.State.SPLASH, e.state)
            assertNull(e.watchOrigin)
        }
        // 回到桌面
        inWatch().let { e ->
            assertEquals(GuardEngine.WatchDecision.EnterIdle, e.onWatchPoll(1_200L) { HOME })
            assertEquals(GuardEngine.State.IDLE, e.state)
            assertEquals(HOME, e.foregroundPackage)
            assertNull(e.targetPackage)
        }
        // 跳到另一已勾选应用：进入它的 SPLASH
        inWatch().let { e ->
            assertEquals(GuardEngine.WatchDecision.EnterSplash(OTHER), e.onWatchPoll(1_200L) { OTHER })
            assertEquals(GuardEngine.State.SPLASH, e.state)
            assertEquals(OTHER, e.targetPackage)
            assertEquals(OTHER, e.foregroundPackage)
            assertEquals(1_200L, e.splashSince)
        }
        // 跳到其他未监控应用：不返回，结束观察
        inWatch().let { e ->
            assertEquals(GuardEngine.WatchDecision.EnterIdle, e.onWatchPoll(1_200L) { UNSELECTED })
            assertEquals(GuardEngine.State.IDLE, e.state)
            assertEquals(UNSELECTED, e.foregroundPackage)
        }
    }

    @Test
    fun shakePollOptInGuardsStopWithoutReadingTop() {
        // 未开启 opt-in（APP 不在 shakePackages）
        engine().let { e ->
            e.enterSplash(APP, 1_000L)
            assertEquals(
                GuardEngine.ShakeDecision.Stop,
                e.onShakePoll(1_100L) { error("should not read top when not opted in") }
            )
        }
        // 不在 SPLASH / WATCH 状态
        engine().let { e ->
            assertEquals(GuardEngine.ShakeDecision.Stop, e.onShakePoll(1_100L) { error("no top") })
        }
        // 已点击过跳过
        engine().let { e ->
            e.enterSplash(SHAKE, 1_000L)
            e.planClick(SHAKE)
            assertEquals(GuardEngine.ShakeDecision.Stop, e.onShakePoll(1_100L) { error("no top after click") })
        }
        // 已处理完成
        engine().let { e ->
            e.enterSplash(SHAKE, 1_000L)
            e.markSplashHandled()
            assertEquals(GuardEngine.ShakeDecision.Stop, e.onShakePoll(1_100L) { error("no top after handled") })
        }
        // 超过 12s 窗口（边界 >= 即停止）
        engine().let { e ->
            e.enterSplash(SHAKE, 1_000L)
            assertEquals(
                GuardEngine.ShakeDecision.Stop,
                e.onShakePoll(1_000L + GuardEngine.SHAKE_WINDOW_MS) { error("no top after window") }
            )
        }
    }

    @Test
    fun shakePollContinuesWhenTopIsTargetSelfSystemOrNull() {
        val e = engine()
        e.enterSplash(SHAKE, 1_000L)
        for (top in listOf(SHAKE, SELF, SYSTEM_UI, null)) {
            assertEquals(GuardEngine.ShakeDecision.Continue, e.onShakePoll(1_100L) { top })
            assertEquals(GuardEngine.State.SPLASH, e.state)
            assertFalse(e.shakeRecovered)
        }
    }

    @Test
    fun shakePollDuringWatchOnlyKeepsHeartbeat() {
        val e = engine()
        e.enterSplash(SHAKE, 1_000L)
        assertTrue(e.startWatchIfSuspected(SHAKE, suspected = true, now = 1_100L))
        assertEquals(GuardEngine.State.WATCH_REDIRECT, e.state)
        assertEquals(
            GuardEngine.ShakeDecision.WaitWatch,
            e.onShakePoll(1_200L) { error("should not read top during WATCH") }
        )
        assertFalse(e.shakeRecovered)
    }

    @Test
    fun shakePollPressBackOnceWhenTopIsOtherThirdPartyApp() {
        val e = engine()
        e.enterSplash(SHAKE, 1_000L)
        assertEquals(GuardEngine.ShakeDecision.PressBack, e.onShakePoll(1_100L) { UNSELECTED })
        assertTrue(e.shakeRecovered)
        assertEquals(GuardEngine.State.SPLASH, e.state)
        assertEquals(SHAKE, e.targetPackage)

        // 已恢复过一次：不再重复触发，且不再读取 top
        assertEquals(
            GuardEngine.ShakeDecision.Stop,
            e.onShakePoll(1_200L) { error("should not read top after recovered") }
        )
    }

    @Test
    fun shakePollHandlesHomeAndOtherSelectedPackages() {
        engine().let { e ->
            e.enterSplash(SHAKE, 1_000L)
            assertEquals(GuardEngine.ShakeDecision.EnterIdle, e.onShakePoll(1_100L) { HOME })
            assertEquals(GuardEngine.State.IDLE, e.state)
            assertEquals(HOME, e.foregroundPackage)
            assertNull(e.targetPackage)
        }
        engine().let { e ->
            e.enterSplash(SHAKE, 1_000L)
            assertEquals(GuardEngine.ShakeDecision.EnterSplash(OTHER), e.onShakePoll(1_100L) { OTHER })
            assertEquals(GuardEngine.State.SPLASH, e.state)
            assertEquals(OTHER, e.targetPackage)
            assertEquals(OTHER, e.foregroundPackage)
            assertEquals(1_100L, e.splashSince)
        }
    }

    @Test
    fun reenterSplashOnlyFromIdleForSelectedApp() {
        val e = engine()
        assertTrue(e.onReenterSplash(APP, 100L))
        assertEquals(GuardEngine.State.SPLASH, e.state)
        assertEquals(APP, e.targetPackage)
        assertEquals(APP, e.foregroundPackage)
        assertEquals(100L, e.splashSince)

        // 已在 SPLASH：不重复触发
        assertFalse(e.onReenterSplash(APP, 200L))
        assertEquals(100L, e.splashSince)

        // 切到未勾选应用后处于 IDLE（fg=UNSELECTED）：已勾选应用可重新进入，未勾选的不行
        val idle = engine()
        assertEquals(GuardEngine.WindowDecision.EnterIdle, idle.onWindowStateChanged(UNSELECTED, 100L))
        assertFalse(idle.onReenterSplash(UNSELECTED, 200L))
        assertTrue(idle.onReenterSplash(APP, 200L))
        assertEquals(GuardEngine.State.SPLASH, idle.state)
        assertFalse(idle.onReenterSplash(APP, 300L))

        // PASSIVE 状态不触发兜底重入
        val passive = engine()
        passive.enterSplash(APP, 1_000L)
        assertTrue(passive.onSplashTimeout())
        assertFalse(passive.onReenterSplash(APP, 2_000L))
        assertEquals(GuardEngine.State.PASSIVE, passive.state)
    }

    @Test
    fun resetClearsSessionState() {
        val e = engine()
        e.enterSplash(APP, 1_000L)
        e.planClick(APP)
        e.markLookupAt(1_000L)
        e.markScanAt(1_000L)
        e.markSplashHandled()
        e.markPassiveAction(1_000L)
        assertTrue(e.startWatchIfSuspected(APP, suspected = true, now = 1_100L))
        e.onWindowStateChanged(HOME, 1_150L)

        e.reset()
        assertEquals(GuardEngine.State.IDLE, e.state)
        assertEquals(GuardEngine.State.PASSIVE, e.resumeState)
        assertNull(e.foregroundPackage)
        assertNull(e.targetPackage)
        assertEquals(0L, e.splashSince)
        assertFalse(e.splashHandled)
        assertEquals(0, e.clicksInSplash)
        assertFalse(e.shakeRecovered)
        assertEquals(0L, e.lastLookupAt)
        assertEquals(0L, e.lastScanAt)
        assertEquals(0L, e.lastPassiveLookupAt)
        assertEquals(0L, e.lastPassiveActionAt)
        assertNull(e.watchOrigin)
        assertEquals(0L, e.watchStartedAt)
        assertFalse(e.pendingHomeConfirm)
        assertEquals(0, e.homeConfirmRetries)
        assertEquals(0L, e.lastSelfClickAt)
        // 配置保留，重置后仍可正常进入 SPLASH
        assertTrue(e.isSelected(APP))
        e.enterSplash(APP, 5_000L)
    }
}
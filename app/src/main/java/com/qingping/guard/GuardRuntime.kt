package com.qingping.guard

/**
 * 无障碍服务在同一进程内暴露的只读运行态快照，供首页状态卡展示「服务在干嘛 / 最近一次拦截」。
 * 只保存内存态，不落盘：进程被杀后自然清空，重新启用服务后从空状态开始。
 */
object GuardRuntime {
    const val STATE_IDLE = "IDLE"
    const val STATE_SPLASH = "SPLASH"
    const val STATE_PASSIVE = "PASSIVE"
    const val STATE_WATCH = "WATCH_REDIRECT"

    @Volatile
    var state: String = STATE_IDLE

    @Volatile
    var lastActionKind: String? = null

    @Volatile
    var lastActionPkg: String? = null

    @Volatile
    var lastActionLabel: String? = null

    @Volatile
    var lastActionAt: Long = 0L

    fun recordAction(kind: String, pkg: String, label: String, at: Long) {
        lastActionKind = kind
        lastActionPkg = pkg
        lastActionLabel = label
        lastActionAt = at
    }

    /** 状态机中文描述：首页状态卡展示用。 */
    fun stateLabel(state: String): String = when (state) {
        STATE_SPLASH -> "开屏处理中"
        STATE_PASSIVE -> "待命中"
        STATE_WATCH -> "正在确认跳转"
        else -> "空闲"
    }
}
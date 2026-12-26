package com.qingping.guard

/**
 * 跳过候选的接受条件与优先级（纯 Kotlin，便于 JVM 单测）。
 *
 * - hasAdMarkerOnScreen 为 null 表示只做了按文本查找、未做全树扫描，此时不凭“屏幕有广告标记”接受；
 * - 同时命中多个候选时按 [rank] 从高到低依次尝试，避免第一个不合格候选挡住后面的真正跳过按钮。
 */
object SkipCandidatePolicy {
    const val RANK_NONE = 0
    const val RANK_AD_MARKER = 1
    const val RANK_POSITION = 2
    const val RANK_EXPLICIT = 3

    fun rank(explicit: Boolean, likelyPosition: Boolean, hasAdMarkerOnScreen: Boolean?): Int = when {
        explicit -> RANK_EXPLICIT
        likelyPosition -> RANK_POSITION
        hasAdMarkerOnScreen == true -> RANK_AD_MARKER
        else -> RANK_NONE
    }

    fun accepted(explicit: Boolean, likelyPosition: Boolean, hasAdMarkerOnScreen: Boolean?): Boolean =
        rank(explicit, likelyPosition, hasAdMarkerOnScreen) > RANK_NONE
}
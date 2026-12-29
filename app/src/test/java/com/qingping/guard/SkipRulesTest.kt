package com.qingping.guard

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipRulesTest {

    @Test
    fun matchesSkipLabels() {
        val shouldMatch = listOf(
            "跳过", "跳过广告", "跳过开屏广告", "跳过5", "跳过5s", "跳过 5", "跳过5秒", "跳过 3 秒",
            "5s跳过", "5秒跳过", "5 | 跳过", "3s | 跳过", "跳过 | 5", "跳过广告 5s", "跳过广告 | 3s",
            "跳过 >", "跳过5s ›", "跳过广告 >",
            "skip", "Skip", "SKIP", "skip ad", "Skip Ads", "skip 5", "5 skip", "skip in 5s", "skip in 5"
        )
        for (label in shouldMatch) {
            assertTrue("应匹配跳过文案: [$label]", SkipRules.isSkipLabel(label))
        }
    }

    @Test
    fun rejectsNonSkipLabels() {
        val shouldNotMatch = listOf(
            "跳过 登录", "跳过登录", "skip skip", "关闭", "关闭广告", "跳过?3", "2", "跳过(5)", "",
            "跳过下一页", "skip to content", "广告"
        )
        for (label in shouldNotMatch) {
            assertFalse("不应匹配跳过文案: [$label]", SkipRules.isSkipLabel(label))
        }
        assertFalse(SkipRules.isSkipLabel(null))
    }

    @Test
    fun explicitAdSkipRequiresAdWording() {
        assertTrue(SkipRules.isExplicitAdSkip("跳过广告"))
        assertTrue(SkipRules.isExplicitAdSkip("跳过开屏广告"))
        assertTrue(SkipRules.isExplicitAdSkip("跳过广告 5s"))
        assertTrue(SkipRules.isExplicitAdSkip("跳过开屏广告 | 3s"))
        assertTrue(SkipRules.isExplicitAdSkip("Skip Ads"))
        assertTrue(SkipRules.isExplicitAdSkip("Skip ad"))
        // 倒计时/秒数本身不再算强广告特征：可能是视频、播客的快进/快退按钮
        assertFalse(SkipRules.isExplicitAdSkip("跳过5"))
        assertFalse(SkipRules.isExplicitAdSkip("5s跳过"))
        assertFalse(SkipRules.isExplicitAdSkip("跳过 5 秒"))
        assertFalse(SkipRules.isExplicitAdSkip("skip in 3s"))
        assertFalse(SkipRules.isExplicitAdSkip("跳过15秒"))
        assertFalse(SkipRules.isExplicitAdSkip("Skip 10s"))
        assertFalse(SkipRules.isExplicitAdSkip("跳过"))
        assertFalse(SkipRules.isExplicitAdSkip("Skip"))
        assertFalse(SkipRules.isExplicitAdSkip("跳过 >"))
        assertFalse(SkipRules.isExplicitAdSkip("跳过 登录"))
    }

    @Test
    fun passiveSafeOnlyAcceptsAdWordedSkipLabels() {
        val safe = listOf("跳过广告", "跳过开屏广告", "跳过广告 5s", "跳过开屏广告 | 3s", "Skip Ads", "skip ad")
        for (label in safe) {
            assertTrue("应允许 PASSIVE 点击: [$label]", SkipRules.isPassiveSafe(label))
        }
        // 视频/播客常见快进、快退、倒计时类文案，以及无广告字样的普通“跳过”均不得在 PASSIVE 触发点击
        val unsafe = listOf(
            "跳过15秒", "跳过 15 秒", "15s跳过", "跳过15", "Skip 10s", "Skip 15s", "skip in 5s",
            "跳过5", "跳过5s", "跳过 5 秒", "5s跳过", "跳过", "Skip", "跳过 >"
        )
        for (label in unsafe) {
            assertFalse("不应允许 PASSIVE 点击: [$label]", SkipRules.isPassiveSafe(label))
        }
        // “快进 15 秒”本身不是跳过文案，当然也不允许 PASSIVE 点击
        assertFalse(SkipRules.isSkipLabel("快进15秒"))
        assertFalse(SkipRules.isPassiveSafe("快进15秒"))
        assertFalse(SkipRules.isPassiveSafe(null))
    }

    @Test
    fun matchesCloseLabels() {
        val shouldMatch = listOf("关闭", "关闭广告", "关闭 5", "关闭5s", "关闭广告 | 3s", "close", "Close Ad", "dismiss", "×", "✕", "✖")
        for (label in shouldMatch) {
            assertTrue("应匹配关闭文案: [$label]", SkipRules.isCloseLabel(label))
        }
        val shouldNotMatch = listOf("关闭其他应用", "关闭后台", "关闭 登录", "close window", "", "广告")
        for (label in shouldNotMatch) {
            assertFalse("不应匹配关闭文案: [$label]", SkipRules.isCloseLabel(label))
        }
        assertFalse(SkipRules.isCloseLabel(null))
    }

    @Test
    fun detectsAdMarkers() {
        val shouldMatch = listOf("广告", "广告 · 了解更多", "推广", "赞助", "商业推广", "Ad Choices", "Sponsored", "Advertisement", "AD", "限时广告")
        for (label in shouldMatch) {
            assertTrue("应命中广告标记: [$label]", SkipRules.containsAdMarker(label))
        }
        val shouldNotMatch = listOf("shadow", "road", "header", "add", "broadcast", "", null)
        for (label in shouldNotMatch) {
            assertFalse("不应命中广告标记: [$label]", SkipRules.containsAdMarker(label))
        }
    }
}
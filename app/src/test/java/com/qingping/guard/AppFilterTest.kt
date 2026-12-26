package com.qingping.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppFilterTest {

    @Test
    fun emptyOrBlankQueryMatchesAll() {
        assertTrue(appMatchesQuery("知乎", "com.zhihu.android", ""))
        assertTrue(appMatchesQuery("知乎", "com.zhihu.android", "   "))
    }

    @Test
    fun matchesChineseLabelBySubstring() {
        assertTrue(appMatchesQuery("百度贴吧", "com.baidu.tieba", "贴吧"))
        assertTrue(appMatchesQuery("百度贴吧", "com.baidu.tieba", " 百度 "))
        assertFalse(appMatchesQuery("百度贴吧", "com.baidu.tieba", "知乎"))
    }

    @Test
    fun matchesPackageNameIgnoringCase() {
        assertTrue(appMatchesQuery("百度贴吧", "com.baidu.tieba", "tieba"))
        assertTrue(appMatchesQuery("知乎", "com.zhihu.android", "ZHIHU"))
        assertFalse(appMatchesQuery("知乎", "com.zhihu.android", "tieba"))
    }

    @Test
    fun matchesEnglishLabelIgnoringCase() {
        assertTrue(appMatchesQuery("Venera Prime", "com.github.wgh136.venera.prime", "venera"))
        assertTrue(appMatchesQuery("TIM", "com.tencent.tim", "tim"))
        assertFalse(appMatchesQuery("TIM", "com.tencent.tim", "tencentx"))
    }

    private val apps = listOf(
        LaunchableApp("com.zhihu.android", "知乎", null),
        LaunchableApp("com.baidu.tieba", "百度贴吧", null),
        LaunchableApp("com.baidu.netdisk", "百度网盘", null),
        LaunchableApp("com.tencent.tim", "TIM", null)
    )

    @Test
    fun filterWithoutConditionsReturnsSameList() {
        val result = filterApps(apps, "  ", onlySelected = false, selected = emptySet())
        assertTrue("无筛选条件应直接返回原列表", result === apps)
    }

    @Test
    fun filterByQueryOnly() {
        val result = filterApps(apps, "baidu", onlySelected = false, selected = emptySet())
        assertEquals(listOf("com.baidu.tieba", "com.baidu.netdisk"), result.map { it.packageName })
    }

    @Test
    fun filterBySelectedOnly() {
        val result = filterApps(apps, "", onlySelected = true, selected = setOf("com.zhihu.android", "com.tencent.tim"))
        assertEquals(listOf("com.zhihu.android", "com.tencent.tim"), result.map { it.packageName })
    }

    @Test
    fun filterCombinesQueryAndSelected() {
        val result = filterApps(apps, "baidu", onlySelected = true, selected = setOf("com.baidu.tieba", "com.zhihu.android"))
        assertEquals(listOf("com.baidu.tieba"), result.map { it.packageName })
    }

    @Test
    fun filterCanReturnEmpty() {
        val result = filterApps(apps, "不存在", onlySelected = false, selected = emptySet())
        assertTrue(result.isEmpty())
        val noneSelected = filterApps(apps, "", onlySelected = true, selected = emptySet())
        assertTrue(noneSelected.isEmpty())
    }
}
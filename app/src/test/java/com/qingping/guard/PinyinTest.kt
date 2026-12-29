package com.qingping.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PinyinTest {

    @Test
    fun normalizesTonelessFullPinyinAndInitials() {
        assertEquals("zhihu" to "zh", normalizePinyin("zhī hū"))
        assertEquals("baidutieba" to "bdtb", normalizePinyin("bǎi dù tiē bā"))
        assertEquals("" to "", normalizePinyin(""))
        assertEquals("" to "", normalizePinyin("   "))
    }

    @Test
    fun matchesPinyinFullAndInitials() {
        assertTrue(appMatchesQuery("知乎", "com.zhihu.android", "zh", "zhihu", "zh"))
        assertTrue(appMatchesQuery("百度贴吧", "com.baidu.tieba", "tb", "baidutieba", "bdtb"))
        assertTrue(appMatchesQuery("百度贴吧", "com.baidu.tieba", "tieba", "baidutieba", "bdtb"))
        assertFalse(appMatchesQuery("知乎", "com.zhihu.android", "tb", "zhihu", "zh"))
        // 含非字母数字的查询不走拼音匹配
        assertFalse(appMatchesQuery("知乎", "com.zhihu.android", "知乎x", "zhihu", "zh"))
        // 没有拼音键时退化为原来的应用名/包名匹配（贴吧的包名里没有 zh，因此不命中）
        assertFalse(appMatchesQuery("百度贴吧", "com.baidu.tieba", "zh", "", ""))
    }

    @Test
    fun filterAppsUsesAppPinyinFields() {
        val apps = listOf(
            LaunchableApp("com.zhihu.android", "知乎", pinyinFull = "zhihu", pinyinInitials = "zh"),
            LaunchableApp("com.baidu.tieba", "百度贴吧", pinyinFull = "baidutieba", pinyinInitials = "bdtb")
        )
        assertEquals(listOf("com.zhihu.android"), filterApps(apps, "zh", onlySelected = false, selected = emptySet()).map { it.packageName })
        assertEquals(listOf("com.baidu.tieba"), filterApps(apps, "tb", onlySelected = false, selected = emptySet()).map { it.packageName })
    }
}
package com.qingping.guard

import org.junit.Assert.assertEquals
import org.junit.Test

class LogKindTest {

    @Test
    fun mapsKnownKindsToChineseLabels() {
        assertEquals("开屏跳过", interceptKindLabel(QingPingDb.KIND_SPLASH))
        assertEquals("跳转返回", interceptKindLabel(QingPingDb.KIND_REDIRECT))
        assertEquals("摇一摇返回", interceptKindLabel(QingPingDb.KIND_SHAKE))
    }

    @Test
    fun keepsUnknownKindAsIs() {
        assertEquals("other", interceptKindLabel("other"))
    }
}
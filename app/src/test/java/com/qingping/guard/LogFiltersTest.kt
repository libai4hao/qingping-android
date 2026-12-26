package com.qingping.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class LogFiltersTest {

    private val tz = TimeZone.getTimeZone("Asia/Shanghai")

    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        Calendar.getInstance(tz).apply {
            clear()
            set(year, month - 1, day, hour, minute, 0)
        }.timeInMillis

    private fun row(id: Long, kind: String, createdAt: Long) =
        InterceptLogEntry(id, "com.zhihu.android", "知乎", kind, createdAt)

    @Test
    fun filterLogsNullMeansAllAndKindFiltersInOrder() {
        val rows = listOf(
            row(3, QingPingDb.KIND_SHAKE, 3000),
            row(2, QingPingDb.KIND_SPLASH, 2000),
            row(1, QingPingDb.KIND_SPLASH, 1000)
        )
        assertEquals(rows, filterLogs(rows, null))
        assertEquals(listOf(2L, 1L), filterLogs(rows, QingPingDb.KIND_SPLASH).map { it.id })
        assertEquals(listOf(3L), filterLogs(rows, QingPingDb.KIND_SHAKE).map { it.id })
        assertTrue(filterLogs(rows, QingPingDb.KIND_REDIRECT).isEmpty())
    }

    @Test
    fun dayLabelTodayYesterdayAndEarlierDates() {
        val now = at(2026, 12, 27, 2, 30)
        assertEquals("今天", logDayLabel(at(2026, 12, 27, 0, 5), now, tz))
        assertEquals("今天", logDayLabel(at(2026, 12, 27, 2, 29), now, tz))
        assertEquals("昨天", logDayLabel(at(2026, 12, 26, 23, 50), now, tz))
        assertEquals("昨天", logDayLabel(at(2026, 12, 26, 0, 0), now, tz))
        assertEquals("2026-12-25", logDayLabel(at(2026, 12, 25, 12, 0), now, tz))
        assertEquals("2025-12-27", logDayLabel(at(2025, 12, 27, 12, 0), now, tz))
    }

    @Test
    fun dayLabelAcrossDstStillTodayYesterday() {
        val ny = TimeZone.getTimeZone("America/New_York")
        fun atNy(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
            Calendar.getInstance(ny).apply {
                clear()
                set(year, month - 1, day, hour, minute, 0)
            }.timeInMillis
        // 2026-03-08 美东进入夏令时（当天 23 小时）；2026-11-01 退出夏令时（当天 25 小时）
        assertEquals("昨天", logDayLabel(atNy(2026, 3, 8, 0, 30), atNy(2026, 3, 9, 0, 30), ny))
        assertEquals("今天", logDayLabel(atNy(2026, 3, 9, 0, 5), atNy(2026, 3, 9, 0, 30), ny))
        assertEquals("昨天", logDayLabel(atNy(2026, 11, 1, 0, 30), atNy(2026, 11, 2, 0, 30), ny))
    }
}
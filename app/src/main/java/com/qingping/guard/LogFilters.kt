package com.qingping.guard

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** 按拦截类型筛选日志（null = 全部）。纯函数，便于单测。 */
internal fun filterLogs(rows: List<InterceptLogEntry>, kind: String?): List<InterceptLogEntry> =
    if (kind == null) rows else rows.filter { it.kind == kind }

private fun startOfDay(millis: Long, tz: TimeZone): Long {
    val c = Calendar.getInstance(tz)
    c.timeInMillis = millis
    c.set(Calendar.HOUR_OF_DAY, 0)
    c.set(Calendar.MINUTE, 0)
    c.set(Calendar.SECOND, 0)
    c.set(Calendar.MILLISECOND, 0)
    return c.timeInMillis
}

/** 日志日期分组标题：今天 / 昨天 / yyyy-MM-dd。纯函数（可注入时区），便于单测。 */
internal fun logDayLabel(createdAt: Long, now: Long, tz: TimeZone = TimeZone.getDefault()): String {
    val today = startOfDay(now, tz)
    val day = startOfDay(createdAt, tz)
    val diffDays = Math.round((today - day).toDouble() / 86_400_000.0).toInt()
    return when {
        diffDays <= 0 -> "今天"
        diffDays == 1 -> "昨天"
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).apply { timeZone = tz }.format(Date(createdAt))
    }
}
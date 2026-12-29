package com.qingping.guard

/**
 * 纯 Kotlin 文案规则，不依赖 Android API，便于 JVM 单元测试。
 *
 * 统一前提：text 与 contentDescription 各自单独做整串匹配，不能拼成 "text desc" 再匹配，
 * 否则 "skip" + "skip" 会变成 "skip skip" 而漏判，"跳过" + "登录" 会变成 "跳过 登录" 而误判。
 */
object SkipRules {
    /** 倒计时片段：1~2 位数字 + 可选空格 + 可选单位（s/秒） */
    private const val T = """(?:\d{1,2}\s*(?:s|秒)?)"""

    private val SKIP_REGEX = Regex(
        """(?:$T\s*[|｜]?\s*)?(?:跳过(?:开屏广告|广告)?|skip(?: ads?)?)(?:\s*[|｜]?\s*$T)?\s*[>›»]?|skip in \d{1,2}s?""",
        RegexOption.IGNORE_CASE
    )

    private val CLOSE_REGEX = Regex(
        """(?:关闭(?:广告)?|close(?: ad)?|dismiss)(?:\s*[|｜]?\s*$T)?|[×✕✖]""",
        RegexOption.IGNORE_CASE
    )

    /**
     * 强广告特征：跳过文案本身必须含“广告 / Skip ad(s)”字样。
     * 带数字/“秒”的倒计时文案（例如视频/播客的“跳过15秒”“Skip 10s”“skip in 5s”）不算强广告特征：
     * 它们可能只是快进/快退类播放器控件，不能作为 PASSIVE 直接点击或 SPLASH 无条件接受的依据。
     */
    private val EXPLICIT_AD_SKIP_REGEX = Regex(
        """跳过(?:开屏)?广告|skip\s*ads?""",
        RegexOption.IGNORE_CASE
    )

    private val AD_MARKERS = listOf("广告", "推广", "赞助", "商业推广", "ad choices", "sponsored", "advertisement")
    private val AD_WORD_REGEX = Regex("""\bad\b""")

    /** 整串匹配跳过类文案：跳过 / 跳过广告 / 跳过5 / 跳过5s / 5s跳过 / 5 | 跳过 / 跳过 > / skip / skip ad / skip in 5s 等 */
    fun isSkipLabel(value: CharSequence?): Boolean {
        val s = value?.toString()?.trim() ?: return false
        return s.isNotEmpty() && SKIP_REGEX.matches(s)
    }

    /** 跳过文案本身带强广告特征：只认“跳过广告 / 跳过开屏广告 / Skip ad(s)”。 */
    fun isExplicitAdSkip(value: CharSequence?): Boolean {
        val s = value?.toString()?.trim() ?: return false
        if (s.isEmpty() || !SKIP_REGEX.matches(s)) return false
        return EXPLICIT_AD_SKIP_REGEX.containsMatchIn(s)
    }

    /**
     * PASSIVE 阶段可安全点击的跳过文案：必须是跳过类文案且带“广告 / Skip ad(s)”字样。
     * 带倒计时数字或“秒”的普通“跳过 N 秒 / Skip Ns / skip in Ns”不在此列，避免误点播放器快进/快退按钮。
     */
    fun isPassiveSafe(value: CharSequence?): Boolean = isExplicitAdSkip(value)

    /** 整串匹配关闭类文案：关闭 / 关闭广告 / 关闭 5 / close / close ad / dismiss / × / ✕ / ✖ */
    fun isCloseLabel(value: CharSequence?): Boolean {
        val s = value?.toString()?.trim() ?: return false
        return s.isNotEmpty() && CLOSE_REGEX.matches(s)
    }

    /** 是否包含广告标记：广告 / 推广 / 赞助 / 商业推广 / ad choices / sponsored / advertisement / 独立单词 ad */
    fun containsAdMarker(value: CharSequence?): Boolean {
        val s = value?.toString()?.lowercase() ?: return false
        if (s.isEmpty()) return false
        return AD_MARKERS.any { s.contains(it) } || AD_WORD_REGEX.containsMatchIn(s)
    }
}
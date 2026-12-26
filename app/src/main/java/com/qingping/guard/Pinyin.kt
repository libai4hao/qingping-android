package com.qingping.guard

import android.os.Build
import android.icu.text.Transliterator
import java.text.Normalizer
import java.util.Locale

/**
 * 拼音键的纯 Kotlin 部分（可 JVM 单测）：把带声调的拼音串（如 "zhī hū"）规整为
 * 全拼 "zhihu" 与首字母 "zh"。
 * 设备端转写由下方 [devicePinyinKeys] 用系统 ICU 的 Han-Latin 音译完成（API 29+）；
 * 共享转写器刻意用 Any? 持有，避免 API < 29 设备在类校验阶段解析 android.icu.text.Transliterator。
 */
internal fun normalizePinyin(raw: String): Pair<String, String> {
    if (raw.isEmpty()) return "" to ""
    val nfd = Normalizer.normalize(raw, Normalizer.Form.NFD)
    val sb = StringBuilder(nfd.length)
    for (ch in nfd) {
        if (Character.getType(ch) == Character.NON_SPACING_MARK.toInt()) continue
        sb.append(ch)
    }
    val lower = sb.toString().lowercase(Locale.ROOT)
    val tokens = lower.split(Regex("[^a-z0-9]+")).filter { it.isNotEmpty() }
    if (tokens.isEmpty()) return "" to ""
    val full = tokens.joinToString("")
    val initials = buildString { for (t in tokens) append(t[0]) }
    return full to initials
}

/** 缓存共享的 Han-Latin 转写器（仅单线程后台加载列表时调用），避免每个应用都新建一次。 */
@Volatile
private var cachedHanLatin: Any? = null

/**
 * 设备端转写：Android 10（API 29）起系统内置 ICU 的 Han-Latin 音译；
 * 更低版本返回空串，此时搜索退化为仅匹配应用名/包名（功能可用，只是不支持拼音）。
 */
internal fun devicePinyinKeys(label: String): Pair<String, String> {
    if (label.isEmpty()) return "" to ""
    if (Build.VERSION.SDK_INT < 29) return "" to ""
    val raw = try {
        val t = cachedHanLatin ?: Transliterator.getInstance("Han-Latin").also { cachedHanLatin = it }
        (t as Transliterator).transliterate(label) ?: ""
    } catch (_: Exception) {
        ""
    }
    return normalizePinyin(raw)
}
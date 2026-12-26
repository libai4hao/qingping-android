package com.qingping.guard

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.TextView

/** 全应用统一色板（首页 / 统计页 / 日志页共用）。 */
internal object QingPingColors {
    val BG = 0xFFF5F7FA.toInt()
    val CARD = 0xFFFFFFFF.toInt()
    val PRIMARY = 0xFF17202A.toInt()
    val BODY = 0xFF263238.toInt()
    val SECONDARY = 0xFF637080.toInt()
    val HINT = 0xFF647180.toInt()
    val FAINT = 0xFF7A8794.toInt()
    val ACCENT = 0xFF2563EB.toInt()
    val DANGER = 0xFFDC2626.toInt()
    val DIVIDER = 0xFFE4E9EF.toInt()
    val OK = 0xFF16A34A.toInt()
    val KIND_SPLASH = 0xFF2563EB.toInt()
    val KIND_REDIRECT = 0xFFD97706.toInt()
    val KIND_SHAKE = 0xFF8B5CF6.toInt()
}

internal fun Context.qpDp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

internal fun Context.roundedBg(color: Int, radiusDp: Int, strokeColor: Int? = null, strokeWidthDp: Int = 1): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = radiusDp * resources.displayMetrics.density
        if (strokeColor != null) setStroke((strokeWidthDp * resources.displayMetrics.density).toInt().coerceAtLeast(1), strokeColor)
    }

internal fun circleBg(color: Int): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setColor(color)
}

/** Android 15（targetSdk 35）强制 edge-to-edge：给根布局补系统栏内边距，并在之后统一左右边距。 */
internal fun applySystemBarInsets(root: View, horizontalPadding: Int) {
    root.setOnApplyWindowInsetsListener { v, insets ->
        val top: Int
        val bottom: Int
        if (Build.VERSION.SDK_INT >= 30) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            top = bars.top
            bottom = bars.bottom
        } else {
            @Suppress("DEPRECATION")
            top = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            bottom = insets.systemWindowInsetBottom
        }
        v.setPadding(horizontalPadding, top, horizontalPadding, bottom)
        insets
    }
    root.requestApplyInsets()
}

internal fun Context.qpText(text: CharSequence = "", sizeSp: Float = 14f, color: Int = QingPingColors.BODY): TextView =
    TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
    }

/** 主操作：蓝底白字圆角按钮。 */
internal fun Context.qpPrimaryButton(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
    text = label
    textSize = 14f
    setTextColor(Color.WHITE)
    gravity = Gravity.CENTER
    setPadding(qpDp(16), qpDp(10), qpDp(16), qpDp(10))
    background = roundedBg(QingPingColors.ACCENT, 10)
    isClickable = true
    isFocusable = true
    setOnClickListener { onClick() }
}

/** 次操作：白底描边圆角按钮；danger=true 时文字与描边用红色。 */
internal fun Context.qpOutlineButton(label: String, danger: Boolean = false, onClick: () -> Unit): TextView = TextView(this).apply {
    val tint = if (danger) QingPingColors.DANGER else QingPingColors.BODY
    text = label
    textSize = 14f
    setTextColor(tint)
    gravity = Gravity.CENTER
    setPadding(qpDp(16), qpDp(10), qpDp(16), qpDp(10))
    background = roundedBg(QingPingColors.CARD, 10, strokeColor = if (danger) 0xFFFCA5A5.toInt() else QingPingColors.DIVIDER)
    isClickable = true
    isFocusable = true
    setOnClickListener { onClick() }
}

/** 文字链按钮：无底色、无边框。 */
internal fun Context.qpTextButton(
    label: String,
    color: Int = QingPingColors.ACCENT,
    sizeSp: Float = 14f,
    onClick: () -> Unit
): TextView = TextView(this).apply {
    text = label
    textSize = sizeSp
    setTextColor(color)
    gravity = Gravity.CENTER_VERTICAL
    setPadding(qpDp(10), qpDp(8), qpDp(10), qpDp(8))
    isClickable = true
    isFocusable = true
    setOnClickListener { onClick() }
}

/** 拦截类型的中文展示名（纯函数，便于单测）。 */
internal fun interceptKindLabel(kind: String): String = when (kind) {
    QingPingDb.KIND_SPLASH -> "开屏跳过"
    QingPingDb.KIND_REDIRECT -> "跳转返回"
    QingPingDb.KIND_SHAKE -> "摇一摇返回"
    else -> kind
}

internal fun kindColor(kind: String): Int = when (kind) {
    QingPingDb.KIND_SPLASH -> QingPingColors.KIND_SPLASH
    QingPingDb.KIND_REDIRECT -> QingPingColors.KIND_REDIRECT
    QingPingDb.KIND_SHAKE -> QingPingColors.KIND_SHAKE
    else -> QingPingColors.SECONDARY
}

internal fun kindSoftBg(kind: String): Int = when (kind) {
    QingPingDb.KIND_SPLASH -> 0xFFE8F0FE.toInt()
    QingPingDb.KIND_REDIRECT -> 0xFFFEF3E2.toInt()
    QingPingDb.KIND_SHAKE -> 0xFFF1EAFE.toInt()
    else -> 0xFFEEF1F5.toInt()
}
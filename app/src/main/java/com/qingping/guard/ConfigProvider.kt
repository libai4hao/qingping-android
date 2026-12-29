package com.qingping.guard

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.view.inputmethod.InputMethodManager

/**
 * 服务配置装配器：集中读取勾选/摇一摇偏好，并查询桌面、浏览器/商店跳转目标与输入法包名。
 *
 * 这些 PackageManager / InputMethodManager 查询不应在主线程反复执行：
 * 服务在连接时与收到刷新广播（勾选变化、首页 onResume 等）后调用 [readConfig]，并把结果交给 [GuardEngine] 缓存，
 * 事件入口只读引擎里的配置快照。桌面与输入法可能随用户设置变化，因此每次刷新都重新查询而不永久缓存旧值。
 */
internal class ConfigProvider(context: Context, private val selfPackage: String) {

    private val appContext: Context = context.applicationContext
    private val pm: PackageManager = appContext.packageManager

    fun readConfig(): GuardEngine.Config {
        val selected = QingPingPrefs.selectedPackages(appContext)
        val shake = QingPingPrefs.shakePackages(appContext)
        val home = queryHomePackages()
        val redirect = queryRedirectTargets()
        // 系统浮层 + 输入法：它们的窗口切换不代表用户离开了目标应用，不应中断开屏会话
        val ignored = SYSTEM_IGNORE_PACKAGES + enabledInputMethodPackages()
        return GuardEngine.Config(
            selfPackage = selfPackage,
            selectedPackages = selected,
            shakePackages = shake,
            homePackages = home,
            redirectTargets = redirect,
            ignoredPackages = ignored
        )
    }

    private fun enabledInputMethodPackages(): Set<String> = try {
        val imm = appContext.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.enabledInputMethodList?.map { it.packageName }?.toSet() ?: emptySet()
    } catch (_: Exception) {
        emptySet()
    }

    @Suppress("DEPRECATION")
    private fun queryActivities(intent: Intent): List<ResolveInfo> {
        return if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            pm.queryIntentActivities(intent, 0)
        }
    }

    private fun queryHomePackages(): Set<String> {
        val result = mutableSetOf<String>()
        try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            // 优先取系统当前默认桌面（resolveActivity + MATCH_DEFAULT_ONLY）。
            // 不能把 queryIntentActivities 的结果全算作桌面：ColorOS 的 com.android.settings/.FallbackHome
            // 也声明了 HOME intent，会让“打开系统设置”被误判成“回到桌面”。
            val resolved = if (Build.VERSION.SDK_INT >= 33) {
                pm.resolveActivity(intent, PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()))
            } else {
                pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
            }
            val resolvedPkg = resolved?.activityInfo?.packageName
            if (resolvedPkg != null) {
                result.add(resolvedPkg)
            } else {
                queryActivities(intent).mapNotNullTo(result) { it.activityInfo?.packageName }
            }
        } catch (_: Exception) { }
        result.remove(selfPackage)
        return result
    }

    private fun queryRedirectTargets(): Set<String> {
        val packages = REDIRECT_TARGET_PACKAGES.toMutableSet()
        try {
            val https = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.invalid/"))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            queryActivities(https).mapNotNullTo(packages) { it.activityInfo?.packageName }
            // 应用商店：动态枚举本机能处理 market:// 的商店，补足硬编码清单对国内厂商商店的遗漏
            val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=com.example"))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            queryActivities(market).mapNotNullTo(packages) { it.activityInfo?.packageName }
        } catch (_: Exception) { }
        packages.remove(selfPackage)
        return packages
    }

    companion object {
        private val SYSTEM_IGNORE_PACKAGES = setOf(
            "android", "com.android.systemui", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "com.android.packageinstaller",
            "com.google.android.packageinstaller", "com.android.phone", "com.android.server.telecom"
        )

        /**
         * 硬编码兜底：浏览器动态列举自 https VIEW + BROWSABLE，商店动态列举自 market:// VIEW + BROWSABLE；
         * 这里的包名只用于补齐查询不到或未声明 market 协议的常见浏览器/应用商店/安装器。
         * （com.miui.packageinstaller 是安装确认页：广告触发下载安装流程时也执行一次返回，保留。）
         */
        private val REDIRECT_TARGET_PACKAGES = setOf(
            // 浏览器
            "com.android.chrome", "com.android.browser", "com.heytap.browser", "com.oplus.browser",
            "com.mi.globalbrowser", "com.sec.android.app.sbrowser", "org.mozilla.firefox",
            "com.microsoft.emmx", "com.huawei.browser", "com.vivo.browser", "com.tencent.mtt", "com.oppo.browser",
            // 应用商店 / 安装确认页
            "com.google.android.vending", "com.oplus.appstore", "com.heytap.market",
            "com.huawei.appmarket", "com.hihonor.appmarket", "com.xiaomi.market", "com.bbk.appstore",
            "com.oppo.market", "com.tencent.android.qqdownloader", "com.wandoujia.phoenix2",
            "com.sec.android.app.samsungapps", "com.miui.packageinstaller"
        )
    }
}
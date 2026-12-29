package com.qingping.guard

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.util.LruCache
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateFormat
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import java.text.Collator
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

internal data class LaunchableApp(
    val packageName: String,
    val label: String,
    val pinyinFull: String = "",
    val pinyinInitials: String = ""
)

/**
 * 搜索匹配：应用名 / 包名包含关键字即命中（忽略大小写，空关键字命中全部）；
 * 关键字为字母数字时额外匹配拼音全拼与首字母（如 zhihu / zh → 知乎，tb → 贴吧）。
 */
internal fun appMatchesQuery(
    label: String,
    packageName: String,
    query: String,
    pinyinFull: String = "",
    pinyinInitials: String = ""
): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    if (label.contains(q, ignoreCase = true) || packageName.contains(q, ignoreCase = true)) return true
    if (pinyinFull.isEmpty() && pinyinInitials.isEmpty()) return false
    val ql = q.lowercase(Locale.ROOT)
    if (!ql.all { it in 'a'..'z' || it in '0'..'9' }) return false
    return ql in pinyinFull || ql in pinyinInitials
}

/** 列表过滤：搜索关键字与“已勾选”Tab 同时生效；两者都未启用时直接返回原列表。 */
internal fun filterApps(
    apps: List<LaunchableApp>,
    query: String,
    onlySelected: Boolean,
    selected: Set<String>
): List<LaunchableApp> {
    if (query.isBlank() && !onlySelected) return apps
    return apps.filter { app ->
        (!onlySelected || app.packageName in selected) &&
            appMatchesQuery(app.label, app.packageName, query, app.pinyinFull, app.pinyinInitials)
    }
}

class MainActivity : Activity() {

    private lateinit var serviceDot: View
    private lateinit var statusMain: TextView
    private lateinit var statusSub: TextView
    private lateinit var statusAction: TextView
    private lateinit var appsHint: TextView
    private lateinit var filterHint: TextView
    private lateinit var searchBox: EditText
    private lateinit var clearSearchBtn: TextView
    private lateinit var tabAll: TextView
    private lateinit var tabSelected: TextView
    private lateinit var tabIndicatorAll: View
    private lateinit var tabIndicatorSelected: View
    private lateinit var allTabColumn: LinearLayout
    private lateinit var selectedTabColumn: LinearLayout
    private lateinit var appAdapter: AppAdapter

    private enum class AppTab { ALL, SELECTED }

    private val horizontalPadding by lazy(LazyThreadSafetyMode.NONE) { qpDp(18) }
    private val db by lazy { QingPingDb.get(applicationContext) }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    /** 应用图标 LruCache（最多 128 个）：列表先出名称/拼音，可见行再异步取图标并回填 */
    private val iconCache = LruCache<String, Drawable>(128)
    private val iconLoading: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private var cachedApps: List<LaunchableApp>? = null
    private var appsLoading = false
    private var selectedSet: Set<String> = emptySet()
    private var shakeSet: Set<String> = emptySet()
    private var searchQuery: String = ""
    private var currentTab: AppTab = AppTab.ALL

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Activity 重建（旋转 / 字体缩放 / 分屏）后恢复搜索词与当前 Tab
        if (savedInstanceState != null) {
            searchQuery = savedInstanceState.getString(KEY_SEARCH_QUERY).orEmpty()
            currentTab = if (savedInstanceState.getString(KEY_TAB) == AppTab.SELECTED.name) AppTab.SELECTED else AppTab.ALL
        }
        buildUi()
        // 首次加载统一由随后的 onResume 触发，避免 onCreate + onResume 重复渲染
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_SEARCH_QUERY, searchQuery)
        outState.putString(KEY_TAB, currentTab.name)
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        // 用户可能已更换默认桌面/输入法：回首页时让无障碍服务重读配置与桌面包，避免回桌面事件识别不到
        requestServiceConfigRefresh()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    // ======================== 界面搭建：固定头部（标题/状态卡/搜索/Tab）+ 可滚动应用列表 ========================

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(QingPingColors.BG)
        }
        applySystemBarInsets(root, horizontalPadding)

        // 标题行 + 右上角「统计」「日志」入口
        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(
            qpText("清屏", 22f, QingPingColors.PRIMARY).apply { setTypeface(typeface, Typeface.BOLD) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        titleRow.addView(qpTextButton("统计") { startActivity(Intent(this@MainActivity, StatsActivity::class.java)) })
        titleRow.addView(qpTextButton("日志") { startActivity(Intent(this@MainActivity, LogActivity::class.java)) })
        root.addView(titleRow, matchWidth())
        root.addView(qpText("开屏广告辅助跳过 · 误触跳转快速返回 · 本地统计", 13f, QingPingColors.FAINT).apply {
            setPadding(0, 0, 0, qpDp(10))
        }, matchWidth())

        // 服务状态卡：状态圆点 + 主文案 + 副文案（最近动作 / 引导）+ 右侧操作
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(QingPingColors.CARD, 12)
            setPadding(qpDp(12), qpDp(12), qpDp(6), qpDp(12))
        }
        serviceDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(qpDp(10), qpDp(10)).apply { rightMargin = qpDp(10) }
        }
        statusMain = qpText("", 15f, QingPingColors.PRIMARY).apply { setTypeface(typeface, Typeface.BOLD) }
        statusSub = qpText("", 12f, QingPingColors.HINT).apply { setPadding(0, qpDp(3), 0, 0) }
        val statusCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        statusCol.addView(statusMain, matchWidth())
        statusCol.addView(statusSub, matchWidth())
        statusAction = qpTextButton("管理") { onStatusAction() }
        statusCard.addView(serviceDot)
        statusCard.addView(statusCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        statusCard.addView(statusAction)
        root.addView(statusCard, matchWidthWithTop(qpDp(10)))

        // 搜索条：白色圆角卡片
        val searchBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(QingPingColors.CARD, 10)
            setPadding(qpDp(12), 0, qpDp(8), 0)
        }
        searchBox = EditText(this).apply {
            hint = "搜索应用名 / 包名 / 拼音"
            textSize = 14f
            setSingleLine(true)
            setTextColor(QingPingColors.BODY)
            setHintTextColor(QingPingColors.FAINT)
            background = null
            setPadding(0, qpDp(10), 0, qpDp(10))
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setText(searchQuery)
            setSelection(text.length)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString().orEmpty()
                    if (q != searchQuery) {
                        searchQuery = q
                        refreshFilterUi()
                    }
                }
            })
            setOnEditorActionListener { v, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    hideKeyboard(v)
                    true
                } else {
                    false
                }
            }
        }
        clearSearchBtn = TextView(this).apply {
            text = "✕"
            textSize = 12f
            setTextColor(QingPingColors.SECONDARY)
            gravity = Gravity.CENTER
            setPadding(qpDp(8), qpDp(6), qpDp(8), qpDp(6))
            background = circleBg(0xFFEEF1F5.toInt())
            visibility = View.GONE
            contentDescription = "清空搜索"
            setOnClickListener { searchBox.setText("") }
        }
        searchBar.addView(searchBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        searchBar.addView(clearSearchBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(searchBar, matchWidthWithTop(qpDp(10)))

        // Tab 栏：全部应用 / 已勾选（选中蓝字 + 指示条）
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, qpDp(4), 0, 0)
        }
        tabAll = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, qpDp(14), 0, qpDp(14))
            // 朗读交给外层可点击的 Tab 容器（带 contentDescription 与 isSelected），子标题不重复朗读
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        tabSelected = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setPadding(0, qpDp(14), 0, qpDp(14))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        tabIndicatorAll = View(this).apply {
            setBackgroundColor(QingPingColors.ACCENT)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, qpDp(2))
        }
        tabIndicatorSelected = View(this).apply {
            setBackgroundColor(QingPingColors.ACCENT)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, qpDp(2))
        }
        allTabColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { selectTab(AppTab.ALL) }
        }
        allTabColumn.addView(tabAll, matchWidth())
        allTabColumn.addView(tabIndicatorAll)
        selectedTabColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { selectTab(AppTab.SELECTED) }
        }
        selectedTabColumn.addView(tabSelected, matchWidth())
        selectedTabColumn.addView(tabIndicatorSelected)
        tabBar.addView(allTabColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabBar.addView(selectedTabColumn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(tabBar, matchWidth())

        filterHint = qpText("", 13f, QingPingColors.HINT).apply {
            gravity = Gravity.CENTER
            setPadding(qpDp(4), qpDp(4), qpDp(4), qpDp(10))
            visibility = View.GONE
        }
        root.addView(filterHint, matchWidth())
        appsHint = qpText(APPS_HINT, 12f, QingPingColors.FAINT).apply {
            setPadding(qpDp(2), qpDp(4), qpDp(2), qpDp(8))
        }
        root.addView(appsHint, matchWidth())

        // 应用列表（唯一可滚动区域）
        appAdapter = AppAdapter()
        val listView = ListView(this).apply {
            // 固定 id 让 ListView 在 Activity 重建时自动保存/恢复滚动位置
            id = android.R.id.list
            setBackgroundColor(QingPingColors.BG)
            divider = null
            dividerHeight = 0
            clipToPadding = false
            adapter = appAdapter
        }
        root.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // 底部：刷新入口 + 版本号
        val bottomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, qpDp(2), 0, qpDp(4))
        }
        bottomRow.addView(qpTextButton("刷新应用列表", QingPingColors.ACCENT, 13f) {
            cachedApps = null
            loadAppsAsync(force = true)
        })
        bottomRow.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bottomRow.addView(qpText("清屏 v${versionName()}", 11f, QingPingColors.FAINT).apply {
            setPadding(0, 0, qpDp(4), 0)
        })
        root.addView(bottomRow, matchWidth())
        setContentView(root)
    }

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    // ======================== 状态刷新 ========================

    private fun refreshUi() {
        selectedSet = QingPingPrefs.selectedPackages(this)
        shakeSet = QingPingPrefs.shakePackages(this)
        updateServiceStatus()
        refreshFilterUi()
        loadAppsAsync()
    }

    private fun onStatusAction() {
        if (isAccessibilityServiceEnabled()) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        } else {
            requestAccessibilityEnable()
        }
    }

    /** 切换“全部应用 / 已勾选”Tab；切换时清空搜索词，避免上个 Tab 的关键字导致新 Tab 看似空白。 */
    private fun selectTab(tab: AppTab) {
        if (currentTab == tab) return
        currentTab = tab
        if (searchQuery.isNotEmpty()) {
            searchQuery = ""
            searchBox.setText("")
            searchBox.setSelection(0)
        }
        refreshFilterUi()
    }

    /** 过滤相关 UI 的唯一刷新入口：重建可见列表 + 更新 Tab 高亮/计数/空态提示/清空按钮。 */
    private fun refreshFilterUi() {
        appAdapter.setFilter(searchQuery, currentTab == AppTab.SELECTED)
        updateFilterHint()
    }

    private fun updateTabs() {
        val onSelectedTab = currentTab == AppTab.SELECTED
        val total = appAdapter.totalCount()
        val selectedCount = selectedSet.size
        tabAll.text = "全部应用（$total）"
        tabSelected.text = "已勾选（$selectedCount）"
        tabAll.setTextColor(if (onSelectedTab) QingPingColors.SECONDARY else QingPingColors.ACCENT)
        tabSelected.setTextColor(if (onSelectedTab) QingPingColors.ACCENT else QingPingColors.SECONDARY)
        tabAll.setTypeface(null, if (onSelectedTab) Typeface.NORMAL else Typeface.BOLD)
        tabSelected.setTypeface(null, if (onSelectedTab) Typeface.BOLD else Typeface.NORMAL)
        tabIndicatorAll.visibility = if (onSelectedTab) View.INVISIBLE else View.VISIBLE
        tabIndicatorSelected.visibility = if (onSelectedTab) View.VISIBLE else View.INVISIBLE
        // TalkBack：Tab 容器承担朗读，isSelected 让系统播报“已选中”
        allTabColumn.isSelected = !onSelectedTab
        selectedTabColumn.isSelected = onSelectedTab
        allTabColumn.contentDescription = "全部应用，$total 个"
        selectedTabColumn.contentDescription = "已勾选，$selectedCount 个"
    }

    private fun updateFilterHint() {
        val visibleCount = appAdapter.visibleCount()
        val q = searchQuery.trim()
        val onSelectedTab = currentTab == AppTab.SELECTED
        val hasFilter = q.isNotEmpty() || onSelectedTab
        val loading = appsLoading && appAdapter.totalCount() == 0
        updateTabs()
        clearSearchBtn.visibility = if (searchQuery.isEmpty()) View.GONE else View.VISIBLE
        // 加载中即使恢复了搜索词/Tab（当前没有可见行）也先显示加载态，不显示“没有匹配/没有已勾选”的空态
        val showEmptyHint = !loading && hasFilter && visibleCount == 0
        filterHint.visibility = if (showEmptyHint) View.VISIBLE else View.GONE
        appsHint.visibility = if (showEmptyHint) View.GONE else View.VISIBLE
        if (showEmptyHint) {
            filterHint.text = when {
                onSelectedTab && selectedSet.isEmpty() -> "还没有勾选任何应用。\n切到「全部应用」勾选后会出现在这里。"
                onSelectedTab && q.isNotEmpty() -> "已勾选的应用里没有匹配“$q”的。"
                onSelectedTab -> "没有已勾选的应用。"
                else -> "没有匹配“$q”的应用。"
            }
            return
        }
        // 列表还在后台加载时给出提示
        appsHint.text = if (loading) "正在读取应用列表…" else APPS_HINT
    }

    private fun hideKeyboard(view: View) {
        val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
        view.clearFocus()
    }

    private fun updateServiceStatus() {
        val enabled = isAccessibilityServiceEnabled()
        serviceDot.background = circleBg(if (enabled) QingPingColors.OK else QingPingColors.FAINT)
        if (enabled) {
            statusMain.text = "服务已启用 · 监控 ${selectedSet.size} 个应用"
            statusAction.text = "管理"
            val last = GuardRuntime.lastAction
            val stateText = GuardRuntime.stateLabel(GuardRuntime.state)
            statusSub.text = if (last != null) {
                val who = last.appLabel.ifEmpty { last.packageName }
                "最近：${DateFormat.format("HH:mm", Date(last.at))} $who · ${interceptKindLabel(last.kind)} · 当前${stateText}"
            } else {
                "当前${stateText} · 本次会话暂无拦截记录"
            }
        } else {
            statusMain.text = "服务未启用"
            statusAction.text = "去开启"
            statusSub.text = if (selectedSet.isEmpty()) {
                "① 开启无障碍服务  ② 勾选 1–2 个应用开始拦截"
            } else {
                "请先开启无障碍服务，清屏才会处理已勾选的应用"
            }
        }
    }

    // ======================== 勾选 / 摇一摇配置 ========================

    private fun toggleMonitor(app: LaunchableApp, checked: Boolean) {
        val pkg = app.packageName
        QingPingPrefs.setSelected(this@MainActivity, pkg, checked)
        selectedSet = if (checked) selectedSet + pkg else selectedSet - pkg
        if (!checked) shakeSet = shakeSet - pkg
        notifyTargetsChanged()
        if (currentTab == AppTab.SELECTED) {
            refreshFilterUi()
        } else {
            appAdapter.notifyDataSetChanged()
            updateFilterHint()
        }
    }

    private fun openShakeDialog(app: LaunchableApp) {
        val pkg = app.packageName
        if (pkg !in selectedSet) {
            Toast.makeText(this, "先勾选该应用，再配置摇一摇返回", Toast.LENGTH_SHORT).show()
            return
        }
        val box = CheckBox(this).apply {
            text = "开屏期无点击被拉起其他应用时自动返回（摇一摇）"
            textSize = 14f
            setTextColor(QingPingColors.BODY)
            isChecked = pkg in shakeSet
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(qpDp(22), qpDp(8), qpDp(22), 0)
        }
        wrap.addView(qpText(
            "仅在该应用开屏期、本次进入后没有任何点击、前台变成其他第三方应用时执行一次返回。默认关闭；可能把用户自己快速切走误判为摇一摇。",
            12f, QingPingColors.HINT
        ).apply { setPadding(0, 0, 0, qpDp(10)) }, matchWidth())
        wrap.addView(box)
        AlertDialog.Builder(this)
            .setTitle("${app.label} · 摇一摇返回")
            .setView(wrap)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                val enabled = box.isChecked
                QingPingPrefs.setShake(this, pkg, enabled)
                shakeSet = if (enabled) shakeSet + pkg else shakeSet - pkg
                notifyTargetsChanged()
                appAdapter.notifyDataSetChanged()
            }
            .show()
    }

    // ======================== 应用列表加载 ========================

    /**
     * 加载应用列表（仅首次 / 手动刷新时真正查询；从设置页等其他界面返回时保留缓存，不重复扫包和重载图标）。
     * force=true 时忽略缓存重新查询。
     */
    private fun loadAppsAsync(force: Boolean = false) {
        if (appsLoading) return
        if (!force && cachedApps != null) return
        appsLoading = true
        updateFilterHint()
        val pm = applicationContext.packageManager
        val selfPkg = applicationContext.packageName
        val t0 = SystemClock.elapsedRealtime()
        ioExecutor.execute {
            val apps = try { queryLaunchableApps(pm, selfPkg) } catch (_: Exception) { emptyList() }
            if (isDebuggable()) {
                Log.d("QingPing", "loadApps: ${apps.size} apps (names only) in ${SystemClock.elapsedRealtime() - t0}ms")
            }
            runOnUiThread {
                appsLoading = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                cachedApps = apps
                appAdapter.submit(apps)
                updateFilterHint()
            }
        }
    }

    private fun isDebuggable(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    @Suppress("DEPRECATION")
    private fun queryLaunchableApps(pm: PackageManager, selfPkg: String): List<LaunchableApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val matches = if (Build.VERSION.SDK_INT >= 33) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            pm.queryIntentActivities(intent, 0)
        }
        val collator = Collator.getInstance(Locale.CHINA)
        // 先按包名去重（一个包可能有多个入口 Activity），只取标签与拼音键；图标由可见行异步加载并缓存，
        // 避免 119 个应用逐个取图标把首屏拖到约 2 秒。
        val byPackage = LinkedHashMap<String, LaunchableApp>()
        for (resolve in matches) {
            val info = resolve.activityInfo?.applicationInfo ?: continue
            val pkg = info.packageName
            if (pkg == selfPkg || byPackage.containsKey(pkg)) continue
            val label = try { pm.getApplicationLabel(info).toString() } catch (_: Exception) { pkg }
            val (pyFull, pyInitials) = devicePinyinKeys(label)
            byPackage[pkg] = LaunchableApp(pkg, label, pyFull, pyInitials)
        }
        // 中文按拼音排序（Collator zh_CN），拉丁字母标签排在其后并按字母序
        return byPackage.values.sortedWith(Comparator<LaunchableApp> { a, b -> collator.compare(a.label, b.label) })
    }

    /** 可见行按需加载图标：LruCache 命中直接显示；未命中在后台线程取一次，完成后刷新列表。 */
    private fun requestIcon(pkg: String) {
        if (iconCache.get(pkg) != null) return
        if (!iconLoading.add(pkg)) return
        val pm = applicationContext.packageManager
        ioExecutor.execute {
            var icon: Drawable? = null
            try {
                icon = pm.getApplicationIcon(pkg)
            } catch (_: Exception) {
            }
            if (icon != null) iconCache.put(pkg, icon)
            iconLoading.remove(pkg)
            if (icon != null) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) appAdapter.notifyDataSetChanged()
                }
            }
        }
    }

    private fun requestAccessibilityEnable() {
        AlertDialog.Builder(this)
            .setTitle("启用清屏辅助服务")
            .setMessage(
                "清屏需要使用 Android 无障碍服务，才能识别你勾选应用中的“跳过”控件，并在疑似广告点击导致打开浏览器/应用商店时执行返回。\n\n" +
                    "服务只在本机处理界面节点，不截图、不联网、不保存页面文字；统计仅保存应用包名、拦截类型、次数与时间。启用后仍可随时在系统设置中关闭。\n\n" +
                    "请仅勾选你希望清屏处理的应用。\n\n" +
                    "提示（Android 13 及以上）：通过安装包直接安装时，如果无障碍开关显示为灰色，请先到「应用信息 → 右上角菜单 → 允许受限设置」后再开启。"
            )
            .setNegativeButton("暂不启用", null)
            .setPositiveButton("前往系统设置") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .show()
    }

    private fun isAccessibilityServiceEnabled(): Boolean {
        val expected = ComponentName(this, AdGuardAccessibilityService::class.java)
        val manager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        val enabledServices = manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        return enabledServices.any { info ->
            info.resolveInfo.serviceInfo.packageName == expected.packageName &&
                info.resolveInfo.serviceInfo.name == expected.className
        }
    }

    private fun requestServiceConfigRefresh() {
        sendBroadcast(Intent(AdGuardAccessibilityService.ACTION_UPDATE_TARGETS).setPackage(packageName))
    }

    private fun notifyTargetsChanged() {
        requestServiceConfigRefresh()
        updateServiceStatus()
    }

    // ======================== 应用列表行：整行勾选 + 行尾「⋯」摇一摇设置 ========================

    private inner class AppAdapter : BaseAdapter() {
        private var apps: List<LaunchableApp> = emptyList()
        private var visible: List<LaunchableApp> = emptyList()
        private var query: String = ""
        private var selectedOnly: Boolean = false

        fun submit(list: List<LaunchableApp>) {
            apps = list
            rebuild()
        }

        fun setFilter(q: String, onlySelectedFilter: Boolean) {
            query = q
            selectedOnly = onlySelectedFilter
            rebuild()
        }

        fun visibleCount(): Int = visible.size
        fun totalCount(): Int = apps.size

        private fun rebuild() {
            visible = filterApps(apps, query, selectedOnly, selectedSet)
            notifyDataSetChanged()
        }

        override fun getCount(): Int = visible.size
        override fun getItem(position: Int): Any = visible[position]
        override fun getItemId(position: Int): Long = visible[position].packageName.hashCode().toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row: LinearLayout
            val holder: RowHolder
            if (convertView == null) {
                row = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(QingPingColors.CARD)
                }
                val content = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(qpDp(12), qpDp(10), qpDp(4), qpDp(10))
                }
                val icon = ImageView(this@MainActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    layoutParams = LinearLayout.LayoutParams(qpDp(40), qpDp(40))
                }
                val texts = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                val name = qpText("", 15f, QingPingColors.PRIMARY).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    // 整行已用 contentDescription 朗读「应用名 + 勾选状态」，子文本不再重复朗读
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                val pkgView = qpText("", 11f, QingPingColors.FAINT).apply {
                    setPadding(0, qpDp(2), 0, 0)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                texts.addView(name, matchWidth())
                texts.addView(pkgView, matchWidth())
                val textLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                textLp.leftMargin = qpDp(12)
                content.addView(icon)
                content.addView(texts, textLp)

                val shakeTag = qpText("摇一摇", 11f, QingPingColors.ACCENT).apply {
                    background = roundedBg(0xFFE8F0FE.toInt(), 6)
                    setPadding(qpDp(6), qpDp(2), qpDp(6), qpDp(2))
                    visibility = View.GONE
                }
                content.addView(shakeTag, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = qpDp(2)
                })

                val more = TextView(this@MainActivity).apply {
                    text = "⋯"
                    textSize = 20f
                    setTextColor(QingPingColors.SECONDARY)
                    gravity = Gravity.CENTER
                    setPadding(qpDp(10), qpDp(2), qpDp(10), qpDp(6))
                    contentDescription = "摇一摇返回设置"
                }
                content.addView(more, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                val check = CheckBox(this@MainActivity).apply {
                    isClickable = false
                    isFocusable = false
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }
                content.addView(check, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

                row.addView(content, matchWidth())
                row.addView(separator())
                holder = RowHolder(content, icon, name, pkgView, shakeTag, more, check)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as RowHolder
            }

            val app = visible[position]
            val pkg = app.packageName
            val monitored = pkg in selectedSet
            val icon = iconCache.get(pkg)
            holder.icon.setImageDrawable(icon)
            if (icon == null) requestIcon(pkg)
            holder.name.text = app.label
            holder.pkg.text = pkg
            holder.check.isChecked = monitored
            holder.shakeTag.visibility = if (monitored && pkg in shakeSet) View.VISIBLE else View.GONE
            holder.content.contentDescription = "${app.label}，${if (monitored) "已勾选，点击取消" else "未勾选，点击勾选"}"
            holder.content.setOnClickListener { toggleMonitor(app, !(pkg in selectedSet)) }
            holder.more.setOnClickListener { openShakeDialog(app) }
            return row
        }
    }

    private class RowHolder(
        val content: LinearLayout,
        val icon: ImageView,
        val name: TextView,
        val pkg: TextView,
        val shakeTag: TextView,
        val more: TextView,
        val check: CheckBox
    )

    private fun separator() = View(this).apply {
        setBackgroundColor(QingPingColors.DIVIDER)
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
    }

    private fun matchWidth() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun matchWidthWithTop(top: Int) = matchWidth().apply { topMargin = top }

    companion object {
        private const val APPS_HINT = "已勾选的应用才会被检查。建议先只选 1–2 个应用验证；行尾「⋯」可配置摇一摇返回。"
        private const val KEY_SEARCH_QUERY = "state_search_query"
        private const val KEY_TAB = "state_app_tab"
    }
}
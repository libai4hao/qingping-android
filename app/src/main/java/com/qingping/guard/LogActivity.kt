package com.qingping.guard

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.Date
import java.util.concurrent.Executors

/**
 * 拦截日志页：按时间倒序、按日期分组展示拦截记录，支持按类型筛选（全部 / 开屏跳过 / 跳转返回 / 摇一摇返回）。
 * 只展示本机 SQLite 中保存的时间、应用、类型、包名，不涉及任何页面文字。
 */
class LogActivity : Activity() {

    private lateinit var emptyHint: TextView
    private lateinit var listView: ListView
    private lateinit var adapter: LogAdapter
    private val chipViews = LinkedHashMap<String?, TextView>()
    private val iconCache = HashMap<String, Drawable?>()

    private val db by lazy { QingPingDb.get(applicationContext) }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val horizontalPadding by lazy(LazyThreadSafetyMode.NONE) { qpDp(18) }

    private var allRows: List<InterceptLogEntry> = emptyList()
    private var currentKind: String? = null
    private var loaded = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            currentKind = savedInstanceState.getString(KEY_KIND)
        }
        buildUi()
        updateChips()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_KIND, currentKind)
    }

    override fun onResume() {
        super.onResume()
        loadLogs()
    }

    override fun onDestroy() {
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(QingPingColors.BG)
        }
        applySystemBarInsets(root, horizontalPadding)

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(qpTextButton("‹ 返回", QingPingColors.BODY, 15f) { finish() }.apply {
            setPadding(0, qpDp(8), qpDp(12), qpDp(8))
        })
        titleRow.addView(
            qpText("拦截日志", 22f, QingPingColors.PRIMARY).apply { setTypeface(typeface, Typeface.BOLD) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        titleRow.addView(qpTextButton("清空", QingPingColors.DANGER, 14f) { confirmClearLogs() })
        root.addView(titleRow, matchWidth())
        root.addView(qpText("按时间倒序，最多保留 500 条；只保存在本机：时间、应用、拦截类型，不保存页面文字。", 12f, QingPingColors.FAINT).apply {
            setPadding(0, 0, 0, qpDp(10))
        }, matchWidth())

        // 类型筛选 chip 行
        val chipDefs = listOf<Pair<String?, String>>(
            null to "全部",
            QingPingDb.KIND_SPLASH to "开屏跳过",
            QingPingDb.KIND_REDIRECT to "跳转返回",
            QingPingDb.KIND_SHAKE to "摇一摇返回"
        )
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, qpDp(2), 0, qpDp(8))
        }
        for ((kind, label) in chipDefs) {
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER
                setPadding(qpDp(12), qpDp(6), qpDp(12), qpDp(6))
                minHeight = qpDp(48)
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (currentKind != kind) {
                        currentKind = kind
                        updateChips()
                        refreshFiltered()
                    }
                }
            }
            chipViews[kind] = chip
            chipRow.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = qpDp(8)
            })
        }
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipRow)
        }
        root.addView(chipScroll, matchWidth())

        emptyHint = qpText("", 14f, QingPingColors.HINT).apply {
            gravity = Gravity.CENTER
            setPadding(qpDp(12), qpDp(48), qpDp(12), qpDp(48))
            visibility = View.GONE
        }
        root.addView(emptyHint, matchWidth())

        adapter = LogAdapter()
        listView = ListView(this).apply {
            setBackgroundColor(QingPingColors.BG)
            divider = null
            dividerHeight = 0
            clipToPadding = false
            adapter = this@LogActivity.adapter
        }
        root.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun updateChips() {
        for ((kind, view) in chipViews) {
            val selected = kind == currentKind
            view.setTextColor(if (selected) 0xFFFFFFFF.toInt() else QingPingColors.SECONDARY)
            view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            view.background = if (selected) {
                roundedBg(QingPingColors.ACCENT, 16)
            } else {
                roundedBg(QingPingColors.CARD, 16, strokeColor = QingPingColors.DIVIDER)
            }
        }
    }

    private fun loadLogs() {
        val pm = applicationContext.packageManager
        ioExecutor.execute {
            val rows = try { db.recentLogs() } catch (_: Exception) { emptyList() }
            // 图标在后台线程查询到局部 map，再在 UI 线程合并进 iconCache，避免跨线程读写同一个 HashMap
            val fetched = HashMap<String, Drawable?>()
            for (row in rows) {
                if (!iconCache.containsKey(row.packageName) && !fetched.containsKey(row.packageName)) {
                    fetched[row.packageName] = try { pm.getApplicationIcon(row.packageName) } catch (_: Exception) { null }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                iconCache.putAll(fetched)
                allRows = rows
                loaded = true
                refreshFiltered()
            }
        }
    }

    private fun refreshFiltered() {
        val visible = filterLogs(allRows, currentKind)
        val now = System.currentTimeMillis()
        val items = ArrayList<LogItem>(visible.size + 8)
        var lastLabel: String? = null
        for (entry in visible) {
            val label = logDayLabel(entry.createdAt, now)
            if (label != lastLabel) {
                items += LogItem.Header(label)
                lastLabel = label
            }
            items += LogItem.Entry(entry)
        }
        adapter.submit(items)
        val empty = visible.isEmpty()
        emptyHint.visibility = if (empty) View.VISIBLE else View.GONE
        listView.visibility = if (empty) View.GONE else View.VISIBLE
        if (empty) {
            emptyHint.text = when {
                !loaded -> "正在读取日志…"
                allRows.isEmpty() -> "暂无拦截记录。\n成功点击开屏“跳过”、广告跳转被返回或摇一摇返回后会记录在这里。"
                else -> "「${interceptKindLabel(currentKind ?: "")}」下暂无记录。"
            }
        }
    }

    private fun confirmClearLogs() {
        AlertDialog.Builder(this)
            .setTitle("清空拦截日志？")
            .setMessage("只删除日志记录，不会更改统计数据与已勾选的应用；统计页的「最近 24 小时日志」取自日志表，会随之归零。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                ioExecutor.execute {
                    try { db.clearLogs() } catch (_: Exception) { }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        allRows = emptyList()
                        refreshFiltered()
                    }
                }
            }
            .show()
    }

    private sealed class LogItem {
        data class Header(val label: String) : LogItem()
        data class Entry(val entry: InterceptLogEntry) : LogItem()
    }

    private inner class LogAdapter : BaseAdapter() {
        private var items: List<LogItem> = emptyList()

        fun submit(list: List<LogItem>) {
            items = list
            notifyDataSetChanged()
        }

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = when (val item = items[position]) {
            is LogItem.Entry -> item.entry.id
            is LogItem.Header -> item.label.hashCode().toLong()
        }

        override fun getViewTypeCount(): Int = 2
        override fun getItemViewType(position: Int): Int = if (items[position] is LogItem.Header) 0 else 1

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            return when (val item = items[position]) {
                is LogItem.Header -> {
                    val header = (convertView as? TextView) ?: qpText("", 12f, QingPingColors.FAINT).apply {
                        setPadding(qpDp(4), qpDp(12), qpDp(4), qpDp(6))
                    }
                    header.text = item.label
                    header
                }
                is LogItem.Entry -> bindEntry(item.entry, convertView)
            }
        }

        private fun bindEntry(entry: InterceptLogEntry, convertView: View?): View {
            val row: LinearLayout
            val holder: EntryHolder
            if (convertView == null) {
                row = LinearLayout(this@LogActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(QingPingColors.CARD)
                }
                val content = LinearLayout(this@LogActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(qpDp(12), qpDp(10), qpDp(12), qpDp(10))
                }
                val icon = ImageView(this@LogActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    layoutParams = LinearLayout.LayoutParams(qpDp(36), qpDp(36))
                }
                val col = LinearLayout(this@LogActivity).apply { orientation = LinearLayout.VERTICAL }
                val topLine = LinearLayout(this@LogActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                val kind = TextView(this@LogActivity).apply {
                    textSize = 11f
                    setPadding(qpDp(6), qpDp(1), qpDp(6), qpDp(1))
                    gravity = Gravity.CENTER
                }
                val title = qpText("", 15f, QingPingColors.PRIMARY).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                topLine.addView(kind)
                topLine.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = qpDp(8) })
                val detail = qpText("", 11f, QingPingColors.FAINT).apply {
                    setPadding(0, qpDp(4), 0, 0)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                col.addView(topLine, matchWidth())
                col.addView(detail, matchWidth())
                content.addView(icon)
                content.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = qpDp(10) })
                row.addView(content, matchWidth())
                row.addView(View(this@LogActivity).apply {
                    setBackgroundColor(QingPingColors.DIVIDER)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                })
                holder = EntryHolder(icon, kind, title, detail)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as EntryHolder
            }

            holder.icon.setImageDrawable(iconCache[entry.packageName])
            holder.kind.text = interceptKindLabel(entry.kind)
            holder.kind.setTextColor(kindColor(entry.kind))
            holder.kind.background = roundedBg(kindSoftBg(entry.kind), 6)
            holder.title.text = entry.appLabel
            val time = DateFormat.format("HH:mm:ss", Date(entry.createdAt)).toString()
            holder.detail.text = "$time    ${entry.packageName}"
            return row
        }
    }

    private class EntryHolder(val icon: ImageView, val kind: TextView, val title: TextView, val detail: TextView)

    private fun matchWidth() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    companion object {
        private const val KEY_KIND = "state_log_kind"
    }
}
package com.qingping.guard

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.TextUtils
import android.text.format.DateFormat
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.Date
import java.util.concurrent.Executors

/** 统计页：总览卡 + 按应用累计列表 + 清空统计。数据全部来自本机 app_stats 表。 */
class StatsActivity : Activity() {

    private lateinit var summaryTitle: TextView
    private lateinit var summaryLine: TextView
    private lateinit var summaryRecent: TextView
    private lateinit var emptyHint: TextView
    private lateinit var adapter: StatsAdapter
    private val db by lazy { QingPingDb.get(applicationContext) }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val horizontalPadding by lazy(LazyThreadSafetyMode.NONE) { qpDp(18) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        loadAsync()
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
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        titleRow.addView(
            qpText("拦截统计", 22f, QingPingColors.PRIMARY).apply { setTypeface(typeface, Typeface.BOLD) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        )
        titleRow.addView(qpTextButton("日志") { startActivity(Intent(this@StatsActivity, LogActivity::class.java)) })
        root.addView(titleRow, matchWidth())
        root.addView(qpText("按应用累计 · 只保存在本机", 13f, QingPingColors.FAINT).apply {
            setPadding(0, 0, 0, qpDp(10))
        }, matchWidth())

        // 总览卡
        val summaryCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(QingPingColors.CARD, 12)
            setPadding(qpDp(14), qpDp(14), qpDp(14), qpDp(14))
        }
        summaryTitle = qpText("累计拦截 0 次", 18f, QingPingColors.PRIMARY).apply { setTypeface(typeface, Typeface.BOLD) }
        summaryLine = qpText("开屏跳过 0 · 跳转返回 0 · 摇一摇返回 0", 13f, QingPingColors.SECONDARY).apply {
            setPadding(0, qpDp(6), 0, 0)
        }
        summaryRecent = qpText("最近 24 小时日志：0 条", 12f, QingPingColors.HINT).apply {
            setPadding(0, qpDp(4), 0, 0)
        }
        summaryCard.addView(summaryTitle, matchWidth())
        summaryCard.addView(summaryLine, matchWidth())
        summaryCard.addView(summaryRecent, matchWidth())
        root.addView(summaryCard, matchWidth())
        root.addView(qpText("说明：摇一摇返回自 0.1.3 起单独统计；更早版本中它的次数合并记在「跳转返回」里，不做回溯拆分。", 11f, QingPingColors.FAINT).apply {
            setPadding(qpDp(2), qpDp(6), qpDp(2), 0)
        }, matchWidth())

        root.addView(qpText("按应用统计", 16f, QingPingColors.PRIMARY).apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, qpDp(14), 0, qpDp(6))
        }, matchWidth())

        emptyHint = qpText(
            "暂无统计数据。\n成功点击开屏“跳过”、广告跳转被返回或摇一摇返回后，会按应用累计在这里。",
            13f, QingPingColors.HINT
        ).apply {
            gravity = Gravity.CENTER
            setPadding(qpDp(12), qpDp(36), qpDp(12), qpDp(36))
            visibility = View.GONE
        }
        root.addView(emptyHint, matchWidth())

        adapter = StatsAdapter()
        val listView = ListView(this).apply {
            setBackgroundColor(QingPingColors.BG)
            divider = null
            dividerHeight = 0
            clipToPadding = false
            adapter = this@StatsActivity.adapter
        }
        root.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        root.addView(qpOutlineButton("清空统计", danger = true) { confirmClear() }, matchWidth().apply {
            topMargin = qpDp(4)
            bottomMargin = qpDp(8)
        })
        setContentView(root)
    }

    private fun loadAsync() {
        val pm = applicationContext.packageManager
        ioExecutor.execute {
            val summary = try { db.summary() } catch (_: Exception) { StatsSummary(0, 0, 0, 0, 0) }
            val rows = try { db.allStats() } catch (_: Exception) { emptyList() }
            val icons = HashMap<String, Drawable?>()
            for (stat in rows) {
                if (!icons.containsKey(stat.packageName)) {
                    icons[stat.packageName] = try { pm.getApplicationIcon(stat.packageName) } catch (_: Exception) { null }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                render(summary, rows, icons)
            }
        }
    }

    private fun render(summary: StatsSummary, rows: List<AppStat>, icons: Map<String, Drawable?>) {
        summaryTitle.text = "累计拦截 ${summary.total} 次"
        summaryLine.text = "开屏跳过 ${summary.splashSkipped} · 跳转返回 ${summary.redirectRecovered} · 摇一摇返回 ${summary.shakeReturned}"
        summaryRecent.text = "最近 24 小时日志：${summary.last24h} 条"
        adapter.submit(rows, icons)
        emptyHint.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle("清空统计？")
            .setMessage("只清除按应用的累计计数，不会删除拦截日志（页面上的「最近 24 小时日志」取自日志表，不随统计清空变化），也不会更改已勾选的应用。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                ioExecutor.execute {
                    try { db.clearStats() } catch (_: Exception) { }
                    runOnUiThread { if (!isFinishing && !isDestroyed) loadAsync() }
                }
            }
            .show()
    }

    private inner class StatsAdapter : BaseAdapter() {
        private var rows: List<AppStat> = emptyList()
        private var icons: Map<String, Drawable?> = emptyMap()

        fun submit(list: List<AppStat>, iconMap: Map<String, Drawable?>) {
            rows = list
            icons = iconMap
            notifyDataSetChanged()
        }

        override fun getCount(): Int = rows.size
        override fun getItem(position: Int): Any = rows[position]
        override fun getItemId(position: Int): Long = rows[position].packageName.hashCode().toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val row: LinearLayout
            val holder: Holder
            if (convertView == null) {
                row = LinearLayout(this@StatsActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(QingPingColors.CARD)
                }
                val content = LinearLayout(this@StatsActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(qpDp(12), qpDp(10), qpDp(12), qpDp(10))
                }
                val icon = ImageView(this@StatsActivity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    layoutParams = LinearLayout.LayoutParams(qpDp(36), qpDp(36))
                }
                val col = LinearLayout(this@StatsActivity).apply { orientation = LinearLayout.VERTICAL }
                val title = qpText("", 15f, QingPingColors.PRIMARY).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val counts = qpText("", 12f, QingPingColors.SECONDARY).apply { setPadding(0, qpDp(3), 0, 0) }
                val detail = qpText("", 11f, QingPingColors.FAINT).apply {
                    setPadding(0, qpDp(2), 0, 0)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                col.addView(title, matchWidth())
                col.addView(counts, matchWidth())
                col.addView(detail, matchWidth())
                content.addView(icon)
                content.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { leftMargin = qpDp(12) })
                row.addView(content, matchWidth())
                row.addView(View(this@StatsActivity).apply {
                    setBackgroundColor(QingPingColors.DIVIDER)
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
                })
                holder = Holder(icon, title, counts, detail)
                row.tag = holder
            } else {
                row = convertView as LinearLayout
                holder = row.tag as Holder
            }

            val stat = rows[position]
            holder.icon.setImageDrawable(icons[stat.packageName])
            holder.title.text = stat.appLabel
            holder.counts.text = "总计 ${stat.total} · 开屏跳过 ${stat.splashSkipped} · 跳转返回 ${stat.redirectRecovered} · 摇一摇 ${stat.shakeReturned}"
            val last = if (stat.lastAt > 0L) DateFormat.format("MM-dd HH:mm", Date(stat.lastAt)).toString() else "—"
            holder.detail.text = "最近 $last · ${stat.packageName}"
            return row
        }
    }

    private class Holder(val icon: ImageView, val title: TextView, val counts: TextView, val detail: TextView)

    private fun matchWidth() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
}
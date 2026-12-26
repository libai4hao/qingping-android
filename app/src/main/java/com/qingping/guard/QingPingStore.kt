package com.qingping.guard

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

object QingPingPrefs {
    private const val PREFS = "qingping_settings"
    private const val KEY_TARGETS = "target_packages"
    private const val KEY_SHAKE = "shake_packages"

    fun selectedPackages(context: Context): Set<String> = readSet(context, KEY_TARGETS)

    fun setSelected(context: Context, packageName: String, selected: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val values = readSet(context, KEY_TARGETS).toMutableSet()
        if (selected) values.add(packageName) else values.remove(packageName)
        prefs.edit().putStringSet(KEY_TARGETS, values).apply()
        if (!selected) {
            // 取消监控时一并关闭“摇一摇自动返回”，避免残留配置
            val shake = readSet(context, KEY_SHAKE).toMutableSet()
            if (shake.remove(packageName)) {
                prefs.edit().putStringSet(KEY_SHAKE, shake).apply()
            }
        }
    }

    /** 摇一摇自动返回：按应用 opt-in，且仅对仍被勾选监控的应用生效。 */
    fun shakePackages(context: Context): Set<String> = readSet(context, KEY_SHAKE).intersect(selectedPackages(context))

    fun setShake(context: Context, packageName: String, enabled: Boolean) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val values = readSet(context, KEY_SHAKE).toMutableSet()
        if (enabled && packageName in selectedPackages(context)) values.add(packageName) else values.remove(packageName)
        prefs.edit().putStringSet(KEY_SHAKE, values).apply()
    }

    private fun readSet(context: Context, key: String): Set<String> {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(key, emptySet())
            ?.toSet() ?: emptySet()
    }
}

data class AppStat(
    val packageName: String,
    val appLabel: String,
    val total: Int,
    val splashSkipped: Int,
    val redirectRecovered: Int,
    val shakeReturned: Int,
    val lastAt: Long
)

data class InterceptLogEntry(
    val id: Long,
    val packageName: String,
    val appLabel: String,
    val kind: String,
    val createdAt: Long
)

data class StatsSummary(
    val total: Int,
    val splashSkipped: Int,
    val redirectRecovered: Int,
    val shakeReturned: Int,
    val last24h: Int
)

class QingPingDb private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE app_stats (
                package_name TEXT PRIMARY KEY NOT NULL,
                app_label TEXT NOT NULL,
                total INTEGER NOT NULL DEFAULT 0,
                splash_skipped INTEGER NOT NULL DEFAULT 0,
                redirect_recovered INTEGER NOT NULL DEFAULT 0,
                shake_returned INTEGER NOT NULL DEFAULT 0,
                last_at INTEGER NOT NULL DEFAULT 0
            )""".trimIndent()
        )
        createLogTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 -> v2：新增拦截日志表，原有 app_stats 计数保留不动
        if (oldVersion < 2) createLogTable(db)
        // v2 -> v3：统计表新增摇一摇返回列；历史数据不回溯拆分（0.1.2 及之前的摇一摇记在 redirect_recovered 中）
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE app_stats ADD COLUMN shake_returned INTEGER NOT NULL DEFAULT 0")
        }
    }

    private fun createLogTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS intercept_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                package_name TEXT NOT NULL,
                app_label TEXT NOT NULL,
                kind TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )""".trimIndent()
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_intercept_log_created ON intercept_log(created_at)")
    }

    /**
     * 计数 +1，并追加一条拦截日志（只保留最近 MAX_LOG_ROWS 条）。
     * minSdk 23 对应的 SQLite 为 3.8.10，不支持 ON CONFLICT DO UPDATE（需 3.24+ / API 30+），
     * 因此使用同一事务内的 INSERT OR IGNORE + UPDATE 两条语句。
     */
    @Synchronized
    fun record(packageName: String, appLabel: String, kind: String) {
        val db = writableDatabase
        val now = System.currentTimeMillis()
        db.beginTransaction()
        try {
            db.execSQL(
                "INSERT OR IGNORE INTO app_stats(package_name, app_label, total, splash_skipped, redirect_recovered, shake_returned, last_at) VALUES(?, ?, 0, 0, 0, 0, 0)",
                arrayOf(packageName, appLabel)
            )
            val splash = if (kind == KIND_SPLASH) 1 else 0
            val redirect = if (kind == KIND_REDIRECT) 1 else 0
            val shake = if (kind == KIND_SHAKE) 1 else 0
            db.execSQL(
                "UPDATE app_stats SET app_label = ?, total = total + 1, splash_skipped = splash_skipped + ?, redirect_recovered = redirect_recovered + ?, shake_returned = shake_returned + ?, last_at = ? WHERE package_name = ?",
                arrayOf(appLabel, splash, redirect, shake, now, packageName)
            )
            db.execSQL(
                "INSERT INTO intercept_log(package_name, app_label, kind, created_at) VALUES(?, ?, ?, ?)",
                arrayOf(packageName, appLabel, kind, now)
            )
            db.execSQL("DELETE FROM intercept_log WHERE id NOT IN (SELECT id FROM intercept_log ORDER BY id DESC LIMIT $MAX_LOG_ROWS)")
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 最近拦截日志，按时间倒序（最新在前）。 */
    @Synchronized
    fun recentLogs(limit: Int = DEFAULT_LOG_QUERY_LIMIT): List<InterceptLogEntry> {
        val result = mutableListOf<InterceptLogEntry>()
        readableDatabase.query(
            "intercept_log",
            arrayOf("id", "package_name", "app_label", "kind", "created_at"),
            null, null, null, null, "created_at DESC, id DESC", limit.toString()
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += InterceptLogEntry(
                    id = cursor.getLong(0),
                    packageName = cursor.getString(1),
                    appLabel = cursor.getString(2),
                    kind = cursor.getString(3),
                    createdAt = cursor.getLong(4)
                )
            }
        }
        return result
    }

    @Synchronized
    fun clearLogs() {
        writableDatabase.delete("intercept_log", null, null)
    }

    @Synchronized
    fun allStats(): List<AppStat> {
        val result = mutableListOf<AppStat>()
        readableDatabase.query(
            "app_stats",
            arrayOf("package_name", "app_label", "total", "splash_skipped", "redirect_recovered", "shake_returned", "last_at"),
            null, null, null, null, "total DESC, last_at DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += AppStat(
                    packageName = cursor.getString(0),
                    appLabel = cursor.getString(1),
                    total = cursor.getInt(2),
                    splashSkipped = cursor.getInt(3),
                    redirectRecovered = cursor.getInt(4),
                    shakeReturned = cursor.getInt(5),
                    lastAt = cursor.getLong(6)
                )
            }
        }
        return result
    }

    /** 统计页顶部总览：各计数合计（app_stats）+ 最近 24 小时日志条数（intercept_log；清空统计不影响、清空日志会归零）。 */
    @Synchronized
    fun summary(now: Long = System.currentTimeMillis()): StatsSummary {
        var total = 0
        var splash = 0
        var redirect = 0
        var shake = 0
        readableDatabase.rawQuery(
            "SELECT COALESCE(SUM(total),0), COALESCE(SUM(splash_skipped),0), COALESCE(SUM(redirect_recovered),0), COALESCE(SUM(shake_returned),0) FROM app_stats",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                total = c.getInt(0)
                splash = c.getInt(1)
                redirect = c.getInt(2)
                shake = c.getInt(3)
            }
        }
        var last24h = 0
        readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM intercept_log WHERE created_at >= ?",
            arrayOf((now - 24L * 60 * 60 * 1000).toString())
        ).use { c ->
            if (c.moveToFirst()) last24h = c.getInt(0)
        }
        return StatsSummary(total, splash, redirect, shake, last24h)
    }

    @Synchronized
    fun clearStats() {
        writableDatabase.delete("app_stats", null, null)
    }

    companion object {
        const val KIND_SPLASH = "splash"
        const val KIND_REDIRECT = "redirect"
        const val KIND_SHAKE = "shake"
        private const val DB_NAME = "qingping.db"
        private const val DB_VERSION = 3
        private const val MAX_LOG_ROWS = 500
        private const val DEFAULT_LOG_QUERY_LIMIT = 500

        @Volatile
        private var instance: QingPingDb? = null

        fun get(context: Context): QingPingDb {
            return instance ?: synchronized(this) {
                instance ?: QingPingDb(context.applicationContext).also { instance = it }
            }
        }
    }
}
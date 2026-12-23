package com.loclab.freelocation.engine

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase

/**
 * 给没有命令行的 LSPosed（官方版及多数分支）写作用域用的独立入口，以 root 身份经 app_process 运行：
 *
 *   su -c "CLASSPATH=<本 App 的 base.apk> app_process /system/bin com.loclab.freelocation.engine.ScopeDbWriter \
 *          <db> <模块包名> <模块 apk 路径> <user_id> <要加入的包名...>"
 *
 * 直接在线上的 modules_config.db 上走 SQLite 事务（SQLite 自己处理跨进程加锁和 WAL），只启用本模块并追加作用域，
 * 不动别的模块、不删已有条目。LSPosed 守护进程会把作用域缓存在内存里，所以写完需要重启手机才生效。
 * 输出一行 "OK mid=<n> added=<n>" 或 "ERR <原因>"。
 */
object ScopeDbWriter {

    @JvmStatic
    fun main(args: Array<String>) {
        val result = runCatching { run(args) }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
        println(result)
        System.exit(if (result.startsWith("OK")) 0 else 1)
    }

    private fun run(args: Array<String>): String {
        if (args.firstOrNull() == "--remove") {
            return remove(args.drop(1))
        }
        if (args.size < 5) return "ERR usage: <db> <module_pkg> <apk_path> <user_id> <pkg...>"
        val dbPath = args[0]
        val modulePkg = args[1]
        val apkPath = args[2]
        val userId = args[3].toInt()
        val apps = args.drop(4)

        val db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE)
        db.use {
            it.beginTransaction()
            try {
                var mid = findMid(it, modulePkg)
                if (mid == null) {
                    val cv = ContentValues().apply {
                        put("module_pkg_name", modulePkg)
                        put("apk_path", apkPath)
                        put("enabled", 1)
                    }
                    it.insertOrThrow("modules", null, cv)
                    mid = findMid(it, modulePkg) ?: return "ERR insert module failed"
                } else {
                    it.execSQL("UPDATE modules SET enabled = 1, apk_path = ? WHERE mid = ?", arrayOf<Any>(apkPath, mid))
                }
                var added = 0
                for (app in apps) {
                    val cv = ContentValues().apply {
                        put("mid", mid)
                        put("app_pkg_name", app)
                        put("user_id", userId)
                    }
                    if (it.insertWithOnConflict("scope", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++
                }
                it.setTransactionSuccessful()
                return "OK mid=$mid added=$added"
            } finally {
                it.endTransaction()
            }
        }
    }

    private fun remove(args: List<String>): String {
        if (args.size < 4) return "ERR usage: --remove <db> <module_pkg> <user_id> <pkg...>"
        val dbPath = args[0]
        val modulePkg = args[1]
        val userId = args[2].toInt()
        val apps = args.drop(3)

        val db = SQLiteDatabase.openDatabase(dbPath, null, SQLiteDatabase.OPEN_READWRITE)
        db.use {
            it.beginTransaction()
            try {
                val mid = findMid(it, modulePkg) ?: run {
                    it.setTransactionSuccessful()
                    return "OK mid=none removed=0"
                }
                var removed = 0
                for (app in apps) {
                    removed += it.delete(
                        "scope",
                        "mid = ? AND app_pkg_name = ? AND user_id = ?",
                        arrayOf(mid.toString(), app, userId.toString())
                    )
                }
                it.setTransactionSuccessful()
                return "OK mid=$mid removed=$removed"
            } finally {
                it.endTransaction()
            }
        }
    }

    private fun findMid(db: SQLiteDatabase, pkg: String): Int? =
        db.rawQuery("SELECT mid FROM modules WHERE module_pkg_name = ?", arrayOf(pkg)).use { c ->
            if (c.moveToFirst()) c.getInt(0) else null
        }
}

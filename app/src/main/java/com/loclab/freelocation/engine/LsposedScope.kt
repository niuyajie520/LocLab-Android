package com.loclab.freelocation.engine

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Reads which apps this module is scoped to in LSPosed (and forks such as Vector that keep the
 * same database layout). Pure LSPosed mode only works for apps in that scope, so an empty scope
 * means nothing gets hooked and every app keeps seeing the real location.
 */
object LsposedScope {

    private const val CONFIG_DB = "/data/adb/lspd/config/modules_config.db"

    /** Scope entries that never receive location hooks. */
    private val IGNORED = setOf("android", "system")

    /**
     * Returns the hooked app packages for [context]'s module, or null when the scope cannot be
     * read (no root, no LSPosed database, unexpected schema).
     */
    fun readHookedApps(context: Context): Set<String>? {
        val selfPkg = context.packageName
        val copy = File(context.cacheDir, "lspd_scope_${System.nanoTime()}.db")
        return try {
            if (!copyDatabaseViaRoot(copy)) return null
            val db = SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY)
            val apps = db.use {
                val sqlEnabled = "SELECT s.app_pkg_name FROM scope s JOIN modules m ON m.mid = s.mid " +
                    "WHERE m.module_pkg_name = ? AND m.enabled = 1"
                val sqlAll = "SELECT s.app_pkg_name FROM scope s JOIN modules m ON m.mid = s.mid " +
                    "WHERE m.module_pkg_name = ?"
                val cursor = try {
                    it.rawQuery(sqlEnabled, arrayOf(selfPkg))
                } catch (_: SQLiteException) {
                    it.rawQuery(sqlAll, arrayOf(selfPkg))
                }
                cursor.use { c ->
                    buildSet { while (c.moveToNext()) c.getString(0)?.let(::add) }
                }
            }
            apps - IGNORED - selfPkg
        } catch (_: Exception) {
            null
        } finally {
            copy.delete()
            File(copy.path + "-journal").delete()
            File(copy.path + "-wal").delete()
            File(copy.path + "-shm").delete()
        }
    }

    /** Streams the database (and optional WAL/SHM sidecars) through `su -c cat` so our process owns the copy. */
    private fun copyDatabaseViaRoot(dest: File): Boolean {
        val su = RootShell.findSuBinary() ?: return false
        if (!streamRootFile(su, CONFIG_DB, dest)) return false
        // Best-effort copy of SQLite WAL sidecars so recent LSPosed/Vector Manager toggles are visible.
        streamRootFile(su, "$CONFIG_DB-wal", File(dest.path + "-wal"))
        streamRootFile(su, "$CONFIG_DB-shm", File(dest.path + "-shm"))
        return true
    }

    private fun streamRootFile(su: String, srcPath: String, dest: File): Boolean {
        val process = ProcessBuilder(su, "-c", "cat '$srcPath' 2>/dev/null").start()
        return try {
            process.inputStream.use { input -> dest.outputStream().use { input.copyTo(it) } }
            val ok = process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0 && dest.length() > 0
            if (!ok) dest.delete()
            ok
        } catch (_: Exception) {
            dest.delete()
            false
        } finally {
            process.destroy()
        }
    }
}

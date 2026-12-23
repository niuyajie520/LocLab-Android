package com.loclab.freelocation.engine

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.os.Process
import com.loclab.freelocation.R
import com.loclab.freelocation.util.ProcessCompat
import java.io.File

/**
 * Reads which apps this module is scoped to in LSPosed (and forks such as Vector that keep the
 * same database layout). Pure LSPosed mode only works for apps in that scope, so an empty scope
 * means nothing gets hooked and every app keeps seeing the real location.
 */
object LsposedScope {

    private const val CONFIG_DB = "/data/adb/lspd/config/modules_config.db"

    /** Scope entries that never receive regular app location hooks. */
    private val IGNORED = setOf(SYSTEM_SCOPE, "android", PHONE_SCOPE)

    /** 作用域里是否包含系统框架（LSPosed 数据库里记作 "system"，manifest 里记作 "android"）。 */
    fun containsSystemScope(scope: Set<String>?): Boolean =
        scope != null && (SYSTEM_SCOPE in scope || "android" in scope)

    /** 从原始作用域里剔除系统框架和自身，得到被注入的普通 App 包名集合。 */
    fun hookedAppsFromScope(scope: Set<String>?, selfPkg: String): Set<String>? =
        scope?.let { it - IGNORED - selfPkg }

    /**
     * Returns the hooked app packages for [context]'s module, or null when the scope cannot be
     * read (no root, no LSPosed database, unexpected schema).
     */
    fun readHookedApps(context: Context): Set<String>? =
        hookedAppsFromScope(readScope(context), context.packageName)

    /**
     * 原样读出本模块的作用域（含 "system" 即系统框架、含自身）。读不到（无 root、没装 LSPosed、表结构不同）返回 null；
     * 模块没登记或作用域为空时返回空集合。
     */
    fun readScope(context: Context): Set<String>? {
        val selfPkg = context.packageName
        val copy = File(context.cacheDir, "lspd_scope_${System.nanoTime()}.db")
        return try {
            if (!copyDatabaseViaRoot(copy)) return null
            val db = SQLiteDatabase.openDatabase(copy.path, null, SQLiteDatabase.OPEN_READONLY)
            db.use {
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
        } catch (_: Exception) {
            null
        } finally {
            copy.delete()
            File(copy.path + "-journal").delete()
            File(copy.path + "-wal").delete()
            File(copy.path + "-shm").delete()
        }
    }

    /** Vector 自带的命令行（LSPosed 部分分支也放在 /data/adb/lspd/cli）。需要 root，找不到返回 null。 */
    fun findCli(): String? {
        val candidates = listOf(CLI_VECTOR, CLI_LSPD)
        val res = RootShell.execRoot(
            candidates.joinToString("; ") { "test -f $it && echo $it" } + "; true",
            timeoutSec = 5
        )
        if (!res.isSuccess) return null
        return res.stdout.lineSequence().map { it.trim() }.firstOrNull { it in candidates }
    }

    /**
     * 推荐作用域：manifest 里 xposedscope 列出的 App 中本机已安装的，加上系统框架和 LocLab 自己。
     * LSPosed 数据库里系统框架记作 "system"，manifest 里写的是 "android"。
     */
    fun recommendedScope(context: Context): List<String> {
        val pm = context.packageManager
        val declared = context.resources.getStringArray(R.array.xposed_scope).toList()
        val apps = declared.filter { it != "android" }.filter { pkg ->
            runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess
        }
        return listOf(SYSTEM_SCOPE, context.packageName) + apps
    }

    /** [needsReboot]：LSPosed 直写数据库的路径守护进程有缓存，连普通 App 的作用域也要重启才生效。 */
    data class SetupResult(val ok: Boolean, val added: List<String>, val viaCli: Boolean, val message: String) {
        val needsReboot: Boolean get() = !viaCli
    }

    /** LSPosed/Vector 的数据库在不在（需要 root）。 */
    fun hasConfigDb(): Boolean =
        RootShell.execRoot("test -f $CONFIG_DB && echo yes || echo no", timeoutSec = 5).stdout.trim() == "yes"

    /**
     * 用 root 启用模块并把推荐作用域追加进去（已有的作用域保留不动）：
     * - Vector 等带命令行的：走官方命令行，守护进程立即生效（系统框架仍需重启）；
     * - 官方 LSPosed 等没有命令行的：以 root 经 app_process 跑 [ScopeDbWriter]，在线数据库上用 SQLite 事务追加，重启后生效。
     */
    fun applyRecommended(context: Context): SetupResult {
        val res = addToScope(context, recommendedScope(context))
        return res.copy(ok = containsSystemScope(readScope(context)))
    }

    /** 把 [scope] 里的包追加进本模块的作用域，已有的保留。 */
    fun addToScope(context: Context, scope: List<String>): SetupResult {
        requirePackageNames(scope)
        val user = Process.myUid() / 100000
        val pkg = context.packageName
        val cli = findCli()
        val res = if (cli != null) {
            val args = scope.joinToString(" ") { "'$it/$user'" }
            RootShell.execRoot("'$cli' modules enable '$pkg' 2>&1; '$cli' scope add '$pkg' $args 2>&1", timeoutSec = 30)
        } else {
            val apk = context.applicationInfo.sourceDir
            val args = scope.joinToString(" ") { "'$it'" }
            RootShell.execRoot(
                "CLASSPATH='$apk' app_process /system/bin ${ScopeDbWriter::class.java.name} " +
                    "'$CONFIG_DB' '$pkg' '$apk' $user $args 2>&1",
                timeoutSec = 30
            )
        }
        val after = readScope(context)
        val ok = after != null && after.containsAll(scope)
        val msg = (res.stdout + "\n" + res.stderr).trim()
        return SetupResult(ok, scope, cli != null, msg)
    }

    /**
     * 用 root 从作用域里移除会因框架注入而闪退的 App（例如工银e生活、建行生活）。
     * Vector 走 `scope rm` 立即生效；官方 LSPosed 等直写 SQLite，需重启后生效。
     */
    fun removeFromScope(context: Context, packages: Collection<String>): SetupResult {
        val targets = packages.filter { it.isNotBlank() }.distinct()
        if (targets.isEmpty()) return SetupResult(true, emptyList(), true, "")
        requirePackageNames(targets)
        val user = Process.myUid() / 100000
        val pkg = context.packageName
        val cli = findCli()
        val res = if (cli != null) {
            val args = targets.joinToString(" ") { "'$it/$user'" }
            RootShell.execRoot("'$cli' scope rm '$pkg' $args 2>&1", timeoutSec = 30)
        } else {
            val apk = context.applicationInfo.sourceDir
            val args = targets.joinToString(" ") { "'$it'" }
            RootShell.execRoot(
                "CLASSPATH='$apk' app_process /system/bin ${ScopeDbWriter::class.java.name} " +
                    "--remove '$CONFIG_DB' '$pkg' $user $args 2>&1",
                timeoutSec = 30
            )
        }
        val after = readScope(context)
        val ok = after != null && targets.none { it in after }
        val msg = (res.stdout + "\n" + res.stderr).trim()
        return SetupResult(ok, targets, cli != null, msg)
    }

    /** 包名会拼进 root 命令，只放行合法的包名字符。 */
    private fun requirePackageNames(names: List<String>) =
        require(names.all { PACKAGE_NAME.matches(it) }) { "包名不合法：$names" }
    /** 重启手机让系统框架作用域生效。 */
    fun rebootViaRoot(): ShellResult = RootShell.execRoot("svc power reboot || reboot", timeoutSec = 10)

    const val SYSTEM_SCOPE = "system"
    const val PHONE_SCOPE = "com.android.phone"
    private val PACKAGE_NAME = Regex("[A-Za-z0-9_.]+")
    private const val CLI_VECTOR = "/data/adb/modules/zygisk_vector/cli"
    private const val CLI_LSPD = "/data/adb/lspd/cli"

    /** Streams the database (and optional WAL/SHM sidecars) through a root `cat` so our process owns the copy. */
    private fun copyDatabaseViaRoot(dest: File): Boolean {
        if (RootShell.findSuBinary() == null) return false
        if (!streamRootFile(CONFIG_DB, dest)) return false
        // Best-effort copy of SQLite WAL sidecars so recent LSPosed/Vector Manager toggles are visible.
        streamRootFile("$CONFIG_DB-wal", File(dest.path + "-wal"))
        streamRootFile("$CONFIG_DB-shm", File(dest.path + "-shm"))
        return true
    }

    private fun streamRootFile(srcPath: String, dest: File): Boolean {
        val process = ProcessBuilder(*RootShell.rootArgv("cat '$srcPath' 2>/dev/null")).start()
        return try {
            process.inputStream.use { input -> dest.outputStream().use { input.copyTo(it) } }
            val ok = ProcessCompat.waitFor(process, 5_000L) && process.exitValue() == 0 && dest.length() > 0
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

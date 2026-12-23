package com.loclab.freelocation.util

import android.content.Context
import com.loclab.freelocation.engine.RootShell
import kotlinx.coroutines.runInterruptible
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * 用 ROOT 抓别的 App 的闪退记录：系统日志里它的闪退堆栈、LSPosed 里 LocLab 在它里面的记录、系统记下的退出原因。
 * 它自己打印的其他日志一律不取，结果会发给 AI，那里面可能有账号、聊天内容。不清空系统日志，只记开始时间。
 */
object AppCrashLog {

    class Result(val verdict: String, val text: String)

    private const val DEFAULT_WINDOW_MS = 10 * 60_000L
    private const val MAX_LINES = 220
    private const val MARK = "=====LOCLAB:"
    private val PACKAGE = Regex("[A-Za-z]\\w*(\\.\\w+)+")

    private val started = ConcurrentHashMap<String, Long>()

    /** 强制停止 App，从现在开始算。之后由用户重新打开、复现。 */
    suspend fun start(pkg: String) {
        root("am force-stop ${checked(pkg)}")
        started[pkg] = System.currentTimeMillis()
    }

    /** 没有先 [start] 就取最近 10 分钟。 */
    suspend fun read(context: Context, pkg: String): Result {
        val uid = context.packageManager.getApplicationInfo(checked(pkg), 0).uid
        val since = started[pkg] ?: (System.currentTimeMillis() - DEFAULT_WINDOW_MS)
        return parse(root(script(pkg, since)), pkg, uid, since)
    }

    private fun checked(pkg: String): String = pkg.also { require(PACKAGE.matches(it)) { "包名不对：$it" } }

    private suspend fun root(command: String): String {
        val r = runInterruptible(AppDispatchers.io) { RootShell.execRoot(command, timeoutSec = 20) }
        if (!r.isSuccess) throw IOException(r.stderr.ifBlank { "ROOT 命令没有执行成功" }.take(200))
        return r.stdout
    }

    fun script(pkg: String, since: Long): String {
        val from = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date(since))
        return "echo ${MARK}log; logcat -b main,system,crash -d -v threadtime -v uid -T '$from' 2>/dev/null; " +
            "echo ${MARK}lsp; grep -h LocLab /data/adb/lspd/log/modules_*.log /data/adb/lspd/log/verbose_*.log 2>/dev/null | tail -n 500; " +
            "echo ${MARK}exit; dumpsys activity exit-info $pkg 2>/dev/null | head -n 60; true"
    }

    /** 12-22 15:24:17.123 10123  1234  1234 E AndroidRuntime: FATAL EXCEPTION: main */
    private val LINE = Regex("""^(\d\d-\d\d \d\d:\d\d:\d\d\.\d{3})\s+(\w+):?\s+\d+\s+\d+\s+[VDIWEF]\s+(.*?)\s*: ?(.*)$""")

    private val EXIT_REASON = Regex("""\breason=(\d+) \(((?:[^()]|\([^()]*\))*)\)""")

    /** native 崩溃记录只留信号、原因和调用栈：寄存器和内存内容没用，还可能带出隐私。 */
    private val NATIVE = Regex(""">>> |^signal |^Abort message|^backtrace|^\s*#\d+ pc |^Cause""")

    /** [ 2026-12-22T15:24:17.123    10123:  1234:  1234 I/LSPosed-Bridge ] LocLab env: … */
    private val LSP = Regex("""^\[ (\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3})\s+(\d+):\s*\d+:\s*\d+ .*?](.*)$""")

    private val SYSTEM_TAGS = setOf("ActivityManager", "ActivityTaskManager")

    fun parse(raw: String, pkg: String, uid: Int, since: Long): Result {
        val part = raw.split(MARK).associate { it.substringBefore('\n').trim() to it.substringAfter('\n', "") }
        val names = Regex("(?<![\\w.])${Regex.escape(pkg)}(?![\\w.]*\\w)")
        val app = ArrayList<String>()
        val system = ArrayList<String>()
        val hook = ArrayList<String>()
        var native = false // 正处在这个 App 的 native 崩溃记录里
        for (line in part["log"].orEmpty().lineSequence()) {
            val m = LINE.find(line) ?: continue
            val (time, who, tag, msg) = m.destructured
            val short = "$time $tag: $msg"
            when {
                tag == "DEBUG" -> {
                    if (msg.startsWith("*** ***")) native = false
                    if (">>> " in msg) native = names.containsMatchIn(msg)
                    if (native && NATIVE.containsMatchIn(msg)) app.add(short)
                }
                !sameApp(who, uid) -> if (tag in SYSTEM_TAGS && names.containsMatchIn(msg) && SYSTEM.containsMatchIn(msg)) system.add(short)
                tag == "AndroidRuntime" || tag == "libc" && "Fatal signal" in msg -> app.add(short)
                "LocLab" in tag || "LSPosed" in tag && "LocLab" in msg -> hook.add(short)
            }
        }
        val from = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).format(Date(since))
        val lsp = part["lsp"].orEmpty().lineSequence().mapNotNull { LSP.find(it) }
            .filter { it.groupValues[1] >= from && sameApp(it.groupValues[2], uid) }
            .map { it.groupValues[1].substringAfter('T') + it.groupValues[3] }.distinct().toList()
        val exits = part["exit"].orEmpty().split("ApplicationExitInfo #").drop(1).mapNotNull { e ->
            val time = Regex("""timestamp=(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d(?:\.\d+)?)""").find(e)?.groupValues?.get(1) ?: return@mapNotNull null
            val reason = EXIT_REASON.find(e) ?: return@mapNotNull null
            if (time.replace(' ', 'T') < from.take(time.length)) return@mapNotNull null
            val why = Regex("description=(.*?)(?= state=|\\s*$)", RegexOption.MULTILINE).find(e)?.groupValues?.get(1)?.takeIf { it.isNotBlank() && it != "null" }
            "$time 原因 ${reason.groupValues[1]}（${reason.groupValues[2]}）" + (why?.let { "：$it" } ?: "")
        }.take(3)

        val verdict = when {
            app.any { "FATAL EXCEPTION" in it } -> "普通闪退，有堆栈"
            app.any { "Fatal signal" in it || ">>> " in it } -> "native 崩溃"
            system.any { "ANR in" in it } -> "卡死（ANR）"
            exits.any { "原因 4（" in it } -> "普通闪退，但系统日志里没有堆栈（可能被 App 自己的崩溃收集拦下了）"
            exits.any { "原因 5（" in it } -> "native 崩溃，但系统日志里没有调用栈"
            exits.any { "原因 6（" in it } -> "卡死（ANR）"
            exits.any { "原因 1（" in it } || app.any { "VM exiting" in it } ->
                "App 自己退出，没有闪退。可能是检测到环境异常后主动退出，也可能是正常关闭；只能推测，不要当成结论"
            exits.isNotEmpty() || system.isNotEmpty() -> "进程结束了，但没有闪退堆栈"
            else -> "这段时间没有它的闪退或退出记录"
        }
        val text = buildString {
            section("系统记录的退出", exits + system.takeLast(20))
            section("闪退堆栈", app.take(MAX_LINES))
            section("LocLab 在它里面的记录", (hook + lsp).takeLast(60))
        }
        return Result(verdict, BugReport.scrub(text))
    }

    private val SYSTEM = Regex("has died|Process .* exited|Killing|crash|ANR in|Force finishing", RegexOption.IGNORE_CASE)

    private fun StringBuilder.section(title: String, lines: List<String>) {
        if (lines.isNotEmpty()) append("## ").append(title).append('\n').append(lines.joinToString("\n")).append("\n\n")
    }

    /** logcat 里短的 uid 会显示成 u0_a9 这样的名字。应用分身的 uid 只有前面的用户号不同，也算。 */
    private fun sameApp(who: String, uid: Int): Boolean {
        val n = who.toIntOrNull() ?: Regex("u\\d+_a(\\d+)").matchEntire(who)?.let { 10_000 + it.groupValues[1].toInt() } ?: return false
        return n % 100_000 == uid % 100_000
    }
}

package com.loclab.freelocation.util

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.xposed.LocLabXposedStatus
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 给 AI 看的问题报告：版本、系统、运行状态、最近一次闪退、日志末尾。
 * 会被发到外部的 AI 或贴到公开的 issue 里，所以坐标、MAC、WiFi 名、密钥一律先抹掉（[scrub]）。
 */
object BugReport {

    private const val CRASH_FILE = "last_crash.txt"
    private const val LOG_BYTES = 64 * 1024L
    private const val MAX_CRASH = 8_000

    /** 闪退时把堆栈写到日志目录，再交给系统原来的处理。 */
    fun recordCrashes(context: Context) {
        val file = File(DiagnosticLogger.logFile(context).parentFile, CRASH_FILE)
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            runCatching {
                file.parentFile?.mkdirs()
                file.writeText("${time(System.currentTimeMillis())} ${BuildConfig.VERSION_NAME} 线程 ${thread.name}\n${e.stackTraceToString().take(MAX_CRASH)}")
            }
            next?.uncaughtException(thread, e)
        }
    }

    suspend fun build(context: Context, logLines: Int = 120): String = withContext(AppDispatchers.io) {
        val app = LocLabApp.from(context)
        val s = app.controller.snapshot.value
        val log = DiagnosticLogger.logFile(context)
        val crash = File(log.parentFile, CRASH_FILE)
        scrub(buildString {
            append("# LocLab 问题报告\n\n")
            append("- 版本：${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}，${BuildConfig.BUILD_TYPE}）\n")
            append("- 系统：Android ${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}），${Build.MANUFACTURER} ${Build.MODEL}，${Build.DISPLAY}\n")
            append("- 运行模式：${app.prefs.runMode?.prefValue ?: "没选"}，LSPosed 模块${if (LocLabXposedStatus.isModuleActive()) "已生效" else "没生效"}\n")
            append("- 模拟：位置 ${s.isMockingLocation}，路线 ${s.isMockingRoute}，WiFi ${s.isMockingWifi}，基站 ${s.cellsMockEnabled}，目标 App ${s.targetedPackagesCount} 个\n")
            exits(context).takeIf { it.isNotEmpty() }?.let { append("\n## 最近几次退出\n\n").append(it.joinToString("\n") { l -> "- $l" }).append('\n') }
            if (crash.isFile) append("\n## 最近一次闪退\n\n```\n").append(crash.readText()).append("\n```\n")
            append("\n## 日志\n\n")
            val lines = tail(log).takeLast(logLines)
            if (lines.isEmpty()) append("没有日志。到 设置 里打开诊断日志，再复现一次问题。\n")
            else append("```\n").append(lines.joinToString("\n")).append("\n```\n")
        })
    }

    private fun exits(context: Context): List<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        return runCatching {
            am.getHistoricalProcessExitReasons(context.packageName, 0, 3).map { "${time(it.timestamp)} 原因 ${it.reason} ${it.description.orEmpty()}" }
        }.getOrDefault(emptyList())
    }

    /** 日志最后一段，按行。 */
    fun tail(file: File): List<String> {
        if (!file.isFile) return emptyList()
        return RandomAccessFile(file, "r").use { raf ->
            raf.seek(maxOf(0L, raf.length() - LOG_BYTES))
            val buf = ByteArray((raf.length() - raf.filePointer).toInt())
            raf.readFully(buf)
            String(buf, Charsets.UTF_8).lines().filter { it.isNotBlank() }
        }
    }

    private fun time(ms: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))

    private val SCRUB = listOf(
        // 坐标：小数点后 3 位以上（日志时间戳只有 3 位毫秒，前面带冒号，不算）
        Regex("""(?<![\d.:])-?\d{1,3}\.\d{3,}(?![\d.])""") to "<坐标>",
        Regex("""\b(?:[0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}\b""") to "<MAC>",
        Regex("""(?i)\b((?:b?ssid)\s*[=:]\s*)("[^"]*"|[^\s,;)]+)""") to "$1<已隐藏>",
        Regex("""(?i)\b(bearer\s+|(?:api[_-]?key|key|token|password|passwd|secret|sk)\s*[=:]\s*"?)[^\s"&,;)]{4,}""") to "$1<已隐藏>",
        Regex("""\b(?:sk-|ghp_|gho_|github_pat_)[A-Za-z0-9_-]{8,}""") to "<密钥>",
        Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""") to "<邮箱>",
        // 网址里的参数；手机号、卡号、证件号。native 调用栈里的地址前面有 pc，不算
        Regex("""(https?://[^\s?]+)\?[^\s"')]+""") to "$1?<参数>",
        Regex("""(?<![\w.])(?<!pc )[1-9]\d{10,18}[Xx]?(?![\w.])""") to "<号码>",
    )

    fun scrub(text: String): String = SCRUB.fold(text) { s, (re, with) -> re.replace(s, with) }
}

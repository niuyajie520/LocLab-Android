package com.loclab.freelocation

import com.loclab.freelocation.util.AppCrashLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Locale

/** 日志行取自 Android 11 的真实输出。 */
class AppCrashLogTest {

    private val pkg = "com.bank.app"
    private val since = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).parse("2026-12-22 15:36:00")!!.time

    private fun parse(log: String = "", lsp: String = "", exit: String = "") =
        AppCrashLog.parse("=====LOCLAB:log\n$log\n=====LOCLAB:lsp\n$lsp\n=====LOCLAB:exit\n$exit\n", pkg, 10144, since)

    private fun exit(reason: String, time: String = "2026-12-22 15:36:13.858") = """
        ApplicationExitInfo #0:
          timestamp=$time
          pid=4059
          process=$pkg
          reason=$reason
          status=0
          description=crash
          state=empty"""

    @Test
    fun javaCrashKeepsOnlyThisAppsStack() {
        val r = parse(
            """
12-22 15:36:01.000 10144  3899  3899 D BankLogin: user=13812345678 token=abcdef
12-22 15:36:01.100 10144  3899  3899 E AndroidRuntime: FATAL EXCEPTION: main
12-22 15:36:01.100 10144  3899  3899 E AndroidRuntime: java.lang.IllegalStateException: card 6217001234567890123
12-22 15:36:01.100 10144  3899  3899 E AndroidRuntime: 	at com.loclab.freelocation.xposed.LocationHooks.x(LocationHooks.kt:42)
12-22 15:36:01.200 10150  4000  4000 E AndroidRuntime: java.lang.RuntimeException: other app
12-22 15:36:01.300  1000   504  1817 I ActivityManager: Process com.bank.app (pid 3899) has died: prcp TOP 
12-22 15:36:01.400  1000   504  1817 I ActivityManager: Process com.bank.app2 (pid 3900) has died: prcp TOP 
""",
        )
        assertEquals("普通闪退，有堆栈", r.verdict)
        assertTrue(r.text, "LocationHooks.kt:42" in r.text && "(pid 3899) has died" in r.text)
        for (s in listOf("BankLogin", "13812345678", "6217001234567890123", "other app", "app2")) assertFalse("$s：${r.text}", s in r.text)
    }

    @Test
    fun nativeCrashDropsRegistersAndOtherApps() {
        val r = parse(
            """
12-22 15:36:05.000 10150  4020  4020 F DEBUG   : *** *** *** ***
12-22 15:36:05.000 10150  4020  4020 F DEBUG   : pid: 1, tid: 1, name: other  >>> com.other <<<
12-22 15:36:05.000 10150  4020  4020 F DEBUG   :     #00 pc 0000000000011111  /system/lib64/libother.so
12-22 15:36:06.723 10144  3969  3969 F libc    : Fatal signal 11 (SIGSEGV), code 0 (SI_USER from pid 4022, uid 0) in tid 3969
12-22 15:36:06.761 10144  4026  4026 F DEBUG   : *** *** *** ***
12-22 15:36:06.762 10144  4026  4026 F DEBUG   : pid: 3969, tid: 3969, name: app  >>> com.bank.app <<<
12-22 15:36:06.762 10144  4026  4026 F DEBUG   :     x0  fffffffffffffffc  x1  0000007ff8e99d70
12-22 15:36:06.762 10144  4026  4026 F DEBUG   :       #00 pc 0000000000022222  /apex/com.android.runtime/lib64/bionic/libc.so
""",
            exit = exit("5 (APP CRASH(NATIVE))"),
        )
        assertEquals("native 崩溃", r.verdict)
        assertTrue(r.text, "0000000000022222" in r.text && "原因 5（APP CRASH(NATIVE)）：crash" in r.text)
        assertFalse(r.text, "x0" in r.text || "libother" in r.text)
    }

    @Test
    fun selfExitIsOnlyAGuess() {
        assertTrue(parse(exit = exit("1 (EXIT_SELF)")).verdict.contains("只能推测"))
        // 新系统写在同一行
        assertTrue(parse(exit = " ApplicationExitInfo #0:\n timestamp=2026-12-22 15:36:13.858 pid=1\n process=$pkg reason=1 (EXIT_SELF) subreason=0 (UNKNOWN) status=0")
            .verdict.contains("只能推测"))
        assertEquals("这段时间没有它的闪退或退出记录", parse(exit = exit("4 (APP CRASH(EXCEPTION))", "2026-12-22 15:35:00.000")).verdict)
    }

    @Test
    fun readsLocLabLinesFromLsposed() {
        val r = parse(lsp = """
[ 2026-12-22T15:36:20.000    10144:  3969:  3969 I/LSPosed-Bridge ] LocLab late attach: boom
[ 2026-12-22T15:36:20.000    10150:  3970:  3970 I/LSPosed-Bridge ] LocLab other app
[ 2026-12-22T15:30:00.000    10144:  3969:  3969 I/LSPosed-Bridge ] LocLab too old""")
        assertTrue(r.text, "late attach: boom" in r.text)
        assertFalse(r.text, "other app" in r.text || "too old" in r.text)
    }
}

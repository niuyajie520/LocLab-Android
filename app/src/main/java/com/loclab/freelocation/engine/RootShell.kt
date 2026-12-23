package com.loclab.freelocation.engine

import android.util.Base64
import com.loclab.freelocation.util.ProcessCompat
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
) {
    val isSuccess: Boolean get() = exitCode == 0
}

/** su 的两种调用写法。 */
enum class SuStyle {
    /** Magisk / KernelSU / SuperSU：`su -c CMD` */
    DASH_C,

    /** toybox su（AOSP userdebug、模拟器）：`su 0 sh -c CMD` */
    UID_SHELL;

    fun argv(su: String, command: String): Array<String> = when (this) {
        DASH_C -> arrayOf(su, "-c", command)
        UID_SHELL -> arrayOf(su, "0", "sh", "-c", command)
    }
}

data class RootEnvironment(
    val suBinary: String?,
    val hasRootAccess: Boolean,
    val uidOutput: String,
    val selinuxMode: String,
    val magiskVersion: String,
    val kernelSuDetected: Boolean,
    val lsposedDetected: Boolean,
    val rootConfigExists: Boolean,
    val rootConfigPath: String = RootShell.ROOT_CONFIG_PATH
) {
    fun summaryLine(): String = when {
        hasRootAccess -> "ROOT Ready ($selinuxMode)"
        suBinary != null -> "su found ($suBinary), denied"
        else -> "No root detected"
    }

    fun formatReport(packageName: String): String = buildString {
        appendLine("Package: $packageName")
        appendLine("Root: ${if (hasRootAccess) "Granted ($suBinary)" else "Unavailable"}")
        appendLine("SELinux: $selinuxMode")
        appendLine("Magisk: ${magiskVersion.ifBlank { "-" }}")
        appendLine("KernelSU: ${if (kernelSuDetected) "Yes" else "No"}")
        appendLine("LSPosed/Xposed: ${if (lsposedDetected) "Installed" else "Not found"}")
    }
}

/**
 * Clean su / suu command executor and environment inspector for ROOT mode.
 * Kept intentionally transparent and readable so the Windows ROOT validation phase
 * can debug Magisk, KernelSU, SELinux, and LSPosed hook bridging directly.
 */
object RootShell {

    const val ROOT_CONFIG_PATH = "/data/local/tmp/loclab_root_config.json"

    @Volatile
    private var cachedSuBinary: String? = null

    fun findSuBinary(): String? {
        cachedSuBinary?.let { if (File(it).exists()) return it }
        val candidates = listOf(
            "/product/bin/su",
            "/apex/com.android.runtime/bin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/vendor/bin/su",
            "/debug_ramdisk/su",
            "/system/bin/suu",
            "/system/xbin/suu"
        )
        for (path in candidates) {
            val f = File(path)
            if (f.exists()) {
                cachedSuBinary = path
                return path
            }
        }
        val whichSu = exec(arrayOf("sh", "-c", "command -v su || command -v suu"), timeoutSec = 3)
        val found = whichSu.stdout.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
        if (found != null) cachedSuBinary = found
        return found
    }

    @Volatile
    private var suStyle: SuStyle? = null

    /**
     * 以 root 执行一条 shell 命令。Magisk / KernelSU / SuperSU 用 `su -c CMD`；
     * AOSP / 模拟器自带的 toybox su 不认 `-c`，要写成 `su 0 sh -c CMD`。
     * 第一次调用时各试一次 `id`，记住能拿到 uid=0 的写法，之后都用它。
     */
    fun execRoot(command: String, timeoutSec: Long = 8): ShellResult = exec(rootArgv(command), timeoutSec)

    /** 给需要自己管理进程（喂 stdin、流式读输出）的调用方：以 root 执行 [command] 的完整命令行。 */
    fun rootArgv(command: String): Array<String> {
        val su = findSuBinary() ?: "su"
        val style = suStyle ?: probeSuStyle(su)
        return style.argv(su, command)
    }

    @Synchronized
    private fun probeSuStyle(su: String): SuStyle {
        suStyle?.let { return it }
        val detected = SuStyle.entries.firstOrNull { style ->
            exec(style.argv(su, "id"), timeoutSec = 5).let { it.isSuccess && it.stdout.contains("uid=0") }
        }
        // 都不行（没 root 或被拒绝）时不缓存，下次授权后还能重新探测
        if (detected != null) suStyle = detected
        return detected ?: SuStyle.DASH_C
    }

    fun execShell(command: String, timeoutSec: Long = 6): ShellResult {
        return exec(arrayOf("sh", "-c", command), timeoutSec)
    }

    private fun exec(argv: Array<String>, timeoutSec: Long): ShellResult {
        var process: Process? = null
        return try {
            process = ProcessBuilder(*argv).start()
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            val outThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream)).useLines { lines ->
                        lines.forEach { outBuf.append(it).append('\n') }
                    }
                }
            }
            val errThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(process.errorStream)).useLines { lines ->
                        lines.forEach { errBuf.append(it).append('\n') }
                    }
                }
            }
            outThread.start()
            errThread.start()
            val finished = ProcessCompat.waitFor(process, timeoutSec * 1000L)
            if (!finished) {
                ProcessCompat.kill(process)
                return ShellResult(-1, outBuf.toString().trim(), "Timeout after ${timeoutSec}s")
            }
            outThread.join(1000)
            errThread.join(1000)
            ShellResult(process.exitValue(), outBuf.toString().trim(), errBuf.toString().trim())
        } catch (t: Throwable) {
            process?.let { ProcessCompat.kill(it) }
            ShellResult(-1, "", t.message ?: t.javaClass.simpleName)
        }
    }

    fun detectEnvironment(): RootEnvironment {
        val su = findSuBinary()
        val idRes = if (su != null) execRoot("id", timeoutSec = 5) else ShellResult(-1, "", "no su")
        val hasRoot = idRes.isSuccess && idRes.stdout.contains("uid=0")
        val selinuxRes = if (hasRoot) execRoot("getenforce", timeoutSec = 4) else execShell("getenforce", timeoutSec = 4)
        val selinux = selinuxRes.stdout.ifBlank { "Unknown" }

        val magiskRes = if (hasRoot) execRoot("magisk -v 2>/dev/null || true", timeoutSec = 4) else ShellResult(0, "", "")
        val ksuRes = if (hasRoot) execRoot("test -d /data/adb/ksu && echo yes || echo no", timeoutSec = 4) else ShellResult(0, "no", "")
        val lsposedRes = if (hasRoot) {
            execRoot("test -d /data/adb/lspd -o -d /data/adb/modules/zygisk_lsposed -o -d /data/adb/modules/riru_lsposed -o -d /data/adb/modules/zygisk_vector -o -f /data/adb/lspd/cli && echo yes || echo no", timeoutSec = 4)
        } else ShellResult(0, "no", "")
        val cfgRes = execShell("test -f $ROOT_CONFIG_PATH && echo yes || echo no", timeoutSec = 3)

        return RootEnvironment(
            suBinary = su,
            hasRootAccess = hasRoot,
            uidOutput = idRes.stdout,
            selinuxMode = selinux,
            magiskVersion = magiskRes.stdout,
            kernelSuDetected = ksuRes.stdout.trim() == "yes",
            lsposedDetected = lsposedRes.stdout.trim() == "yes",
            rootConfigExists = cfgRes.stdout.trim() == "yes"
        )
    }

    fun getSelinuxMode(): String {
        val r = execRoot("getenforce", timeoutSec = 3)
        return if (r.isSuccess && r.stdout.isNotBlank()) r.stdout else execShell("getenforce", 3).stdout.ifBlank { "Unknown" }
    }

    fun setSelinuxPermissive(): ShellResult = execRoot("setenforce 0", timeoutSec = 5)

    fun restoreSelinuxEnforcing(): ShellResult = execRoot("setenforce 1", timeoutSec = 5)

    fun grantAllAppOpsViaRoot(packageName: String): ShellResult {
        val cmds = listOf(
            "appops set $packageName GET_USAGE_STATS allow 2>/dev/null || true",
            "appops set $packageName SYSTEM_ALERT_WINDOW allow 2>/dev/null || true",
            "pm grant $packageName android.permission.ACCESS_FINE_LOCATION 2>/dev/null || true",
            "pm grant $packageName android.permission.ACCESS_COARSE_LOCATION 2>/dev/null || true",
            "pm grant $packageName android.permission.POST_NOTIFICATIONS 2>/dev/null || true",
            "appops set --uid $packageName android:mock_location allow 2>/dev/null || true",
            "appops set $packageName android:mock_location allow"
        ).joinToString("; ")
        return execRoot(cmds, timeoutSec = 10)
    }

    /**
     * Atomically writes the root bridge config to /data/local/tmp/loclab_root_config.json
     * using base64 encoding so quoting/special characters in SSIDs or addresses never break shell.
     * Labels it `system_data_file` so `system_server` (SystemServerHooks / LocLabGpsPump) can read
     * it even while SELinux is Enforcing (default `shell_data_file` is denied to system_server).
     */
    fun writeRootConfig(json: String): ShellResult {
        val b64 = Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val tmpPath = "$ROOT_CONFIG_PATH.tmp"
        val cmd = "echo '$b64' | base64 -d > $tmpPath && chmod 644 $tmpPath && " +
            "(chcon u:object_r:system_data_file:s0 $tmpPath 2>/dev/null || true) && " +
            "mv $tmpPath $ROOT_CONFIG_PATH"
        return execRoot(cmd, timeoutSec = 6)
    }

    fun clearRootConfig(): ShellResult {
        return execRoot("rm -f $ROOT_CONFIG_PATH $ROOT_CONFIG_PATH.tmp", timeoutSec = 4)
    }
}

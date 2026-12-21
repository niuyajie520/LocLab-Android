package com.loclab.freelocation.util

import android.content.Context
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight rolling log writer (capped at 1 MB) controlled by the Logcat setting.
 */
object DiagnosticLogger {
    private const val MAX_BYTES = 1024L * 1024L
    private const val LOG_DIR = "logs"
    private const val LOG_FILE = "loclab.log"

    @Volatile
    private var logJob: Job? = null

    @Volatile
    private var process: Process? = null

    fun logFile(context: Context): File = File(File(context.filesDir, LOG_DIR), LOG_FILE)

    fun start(context: Context) {
        if (logJob?.isActive == true) return
        val appCtx = context.applicationContext
        val dir = File(appCtx.filesDir, LOG_DIR).apply { mkdirs() }
        val file = File(dir, LOG_FILE)
        val pid = android.os.Process.myPid()

        logJob = AppDispatchers.appScope.launch {
            runCatching {
                val proc = ProcessBuilder("logcat", "-v", "time", "--pid=$pid").start()
                process = proc
                val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                file.appendText("--- Log started ${fmt.format(Date())} ---\n")
                BufferedReader(InputStreamReader(proc.inputStream)).useLines { lines ->
                    lines.forEach { line ->
                        if (file.length() > MAX_BYTES) {
                            val tail = runCatching {
                                file.readBytes().let { bytes ->
                                    val keep = (MAX_BYTES / 2).toInt().coerceAtMost(bytes.size)
                                    bytes.copyOfRange(bytes.size - keep, bytes.size)
                                }
                            }.getOrNull()
                            if (tail != null) file.writeBytes(tail) else file.writeText("")
                        }
                        file.appendText(line)
                        file.appendText("\n")
                    }
                }
            }
        }
    }

    fun stop() {
        runCatching { process?.destroy() }
        process = null
        logJob?.cancel()
        logJob = null
    }

    fun clear(context: Context) {
        stop()
        runCatching {
            val dir = File(context.applicationContext.filesDir, LOG_DIR)
            if (dir.exists()) dir.deleteRecursively()
        }
    }

    fun log(tag: String, message: String) {
        runCatching { android.util.Log.i("LocLab/$tag", message) }
    }
}

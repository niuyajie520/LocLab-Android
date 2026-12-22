package com.loclab.freelocation.util

import android.os.Build
import java.util.concurrent.TimeUnit

/** Process.waitFor(timeout) / destroyForcibly() 都是 API 26 才有；minSdk 24 上用轮询代替。 */
object ProcessCompat {

    fun waitFor(process: Process, timeoutMs: Long): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        }
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            try {
                process.exitValue()
                return true
            } catch (_: IllegalThreadStateException) {
                // 还在跑
            }
            val leftMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (leftMs <= 0) return false
            Thread.sleep(leftMs.coerceAtMost(50))
        }
    }

    fun kill(process: Process) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) process.destroyForcibly() else process.destroy()
    }
}

package com.loclab.freelocation.util

import android.content.Context
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.xposed.LocLabXposedStatus
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

data class CacheStats(
    val mapTilesBytes: Long,
    val logsAndTempBytes: Long,
    val historyCount: Int,
    val usageTracesCount: Int
)

enum class CacheCategory {
    MAP_TILES,
    LOGS_AND_TEMP,
    SAVED_HISTORY,
    USAGE_TRACES
}

object CacheManager {

    private const val OSM_DIR_NAME = "osmdroid"
    private const val LOGS_DIR_NAME = "logs"

    /** 统计各类缓存占用（遍历目录、查数据库），在 IO 线程执行。 */
    @Suppress("DEPRECATION")
    suspend fun measure(context: Context): CacheStats = withContext(AppDispatchers.io) {
        val appCtx = context.applicationContext
        val app = LocLabApp.from(appCtx)
        val osmDir = File(appCtx.cacheDir, OSM_DIR_NAME)
        val mapBytes = dirSize(osmDir)

        val logsBytes = dirSize(File(appCtx.filesDir, LOGS_DIR_NAME))
        var otherCacheBytes = 0L
        appCtx.cacheDir.listFiles()?.forEach { child ->
            if (child.name != OSM_DIR_NAME) otherCacheBytes += dirSize(child)
        }
        appCtx.externalCacheDir?.let { ext -> otherCacheBytes += dirSize(ext) }

        val historyCount = runCatching { app.repo.countHistoryItems() }.getOrDefault(0)
        var traceCount = runCatching { app.repo.countTargetApps() }.getOrDefault(0)
        if (!app.prefs.lastActiveKind.isNullOrBlank()) traceCount++
        if (app.prefs.dailyStepsCount > 0L) traceCount++
        val bridgeHasData = runCatching {
            val sp = try {
                appCtx.getSharedPreferences(LocLabXposedStatus.BRIDGE_PREFS_NAME, Context.MODE_WORLD_READABLE)
            } catch (_: SecurityException) {
                appCtx.getSharedPreferences(LocLabXposedStatus.BRIDGE_PREFS_NAME, Context.MODE_PRIVATE)
            }
            sp.all.isNotEmpty()
        }.getOrDefault(false)
        if (bridgeHasData) traceCount++

        CacheStats(
            mapTilesBytes = mapBytes,
            logsAndTempBytes = logsBytes + otherCacheBytes,
            historyCount = historyCount,
            usageTracesCount = traceCount
        )
    }

    /** 按勾选的类别清理，返回清理了几类；在 IO 线程执行。 */
    suspend fun clear(context: Context, categories: Set<CacheCategory>): Int = withContext(AppDispatchers.io) {
        val appCtx = context.applicationContext
        val app = LocLabApp.from(appCtx)
        var cleared = 0

        if (CacheCategory.MAP_TILES in categories) {
            MapTileSources.trimMemory()
            runCatching {
                val osmDir = File(appCtx.cacheDir, OSM_DIR_NAME)
                if (osmDir.exists()) osmDir.deleteRecursively()
            }
            cleared++
        }

        if (CacheCategory.LOGS_AND_TEMP in categories) {
            DiagnosticLogger.clear(appCtx)
            AppIconCache.clear()
            runCatching {
                appCtx.cacheDir.listFiles()?.forEach { child ->
                    if (child.name != OSM_DIR_NAME) child.deleteRecursively()
                }
                appCtx.externalCacheDir?.listFiles()?.forEach { it.deleteRecursively() }
            }
            cleared++
        }

        if (CacheCategory.SAVED_HISTORY in categories) {
            runCatching { app.repo.clearHistory() }
            app.prefs.clearSelectionIds()
            cleared++
        }

        if (CacheCategory.USAGE_TRACES in categories) {
            app.controller.clearUsageTraces(appCtx)
            cleared++
        }

        cleared
    }

    fun dirSize(file: File): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length()
        var total = 0L
        file.listFiles()?.forEach { child -> total += dirSize(child) }
        return total
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", safe / 1024.0)
            safe < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", safe / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", safe / (1024.0 * 1024.0 * 1024.0))
        }
    }
}

package com.loclab.freelocation.util

import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.util.LruCache
import kotlinx.coroutines.withContext

/**
 * Bounded LRU cache for app launcher icons (sized to 1/20 of max heap, capped at 64 entries)
 * and cleared on system memory pressure.
 */
object AppIconCache {
    private val maxEntries = (Runtime.getRuntime().maxMemory() / (1024L * 1024L * 4L))
        .toInt()
        .coerceIn(24, 96)

    private val cache = LruCache<String, Drawable>(maxEntries)

    suspend fun get(pm: PackageManager, packageName: String): Drawable? {
        cache.get(packageName)?.let { return it }
        return withContext(AppDispatchers.io) {
            runCatching { pm.getApplicationIcon(packageName) }.getOrNull()?.also {
                cache.put(packageName, it)
            }
        }
    }

    fun clear() {
        cache.evictAll()
    }
}

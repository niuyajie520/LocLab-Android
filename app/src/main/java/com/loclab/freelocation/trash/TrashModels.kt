package com.loclab.freelocation.trash

import com.loclab.freelocation.data.store.LocLabDatabase
import kotlin.math.ceil

/** 支持回收站的表，以及列表里显示的标题/副标题列。 */
enum class TrashTable(val tableName: String, val titleCol: String, val subtitleCol: String) {
    LOCATIONS(LocLabDatabase.TBL_LOCATIONS, "name", "address"),
    ROUTES(LocLabDatabase.TBL_ROUTES, "name", "start_name"),
    WIFIS(LocLabDatabase.TBL_WIFIS, "ssid", "bssid"),
    SNAPSHOTS(LocLabDatabase.TBL_SNAPSHOTS, "label", "label")
}

data class TrashEntry(
    val table: TrashTable,
    val id: Long,
    val title: String,
    val subtitle: String,
    val deletedAt: Long
)

/** 回收站保留策略，纯 JVM。 */
object TrashPolicy {
    const val RETENTION_DAYS = 7
    const val RETENTION_MS = RETENTION_DAYS * 24L * 60L * 60L * 1000L
    private const val DAY_MS = 24.0 * 60.0 * 60.0 * 1000.0

    fun isExpired(deletedAt: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        deletedAt > 0L && nowMs - deletedAt >= RETENTION_MS

    /** 删除时间早于它的都过期了，传给 [LocLabDatabase.purgeTrash]。 */
    fun expiryCutoff(nowMs: Long = System.currentTimeMillis()): Long = nowMs - RETENTION_MS

    fun expiresAt(deletedAt: Long): Long = if (deletedAt <= 0L) 0L else deletedAt + RETENTION_MS

    /** 还剩几天（向上取整），过期为 0。 */
    fun remainingDays(deletedAt: Long, nowMs: Long = System.currentTimeMillis()): Int {
        if (deletedAt <= 0L) return 0
        val left = expiresAt(deletedAt) - nowMs
        return if (left <= 0L) 0 else ceil(left / DAY_MS).toInt()
    }
}

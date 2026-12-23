package com.loclab.freelocation.data.store

import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.TargetAppItem
import com.loclab.freelocation.sync.MergeOutcome
import com.loclab.freelocation.sync.BackupMerger
import com.loclab.freelocation.trash.TrashEntry
import com.loclab.freelocation.trash.TrashPolicy
import com.loclab.freelocation.trash.TrashTable
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.withContext

/**
 * 界面和 AI 工具访问用户数据的统一入口：全部是 suspend 函数，内部切到 [AppDispatchers.io]，
 * 调用方不用再自己包 withContext，也就不会在主线程碰数据库。
 * 引擎内部已经在后台线程运行的少量代码仍直接用 [LocLabDatabase]。
 */
class LocLabRepository(
    private val db: LocLabDatabase,
    private val extras: BackupExtrasStore? = null,
    private val historySize: () -> Int
) {

    /** 数据库条目 + 设置项，导出 / 同步都用这一份 */
    private fun fullBundle(includeTrashed: Boolean = false): BackupBundle =
        db.readBackupBundle(includeTrashed).copy(extras = extras?.read() ?: BackupExtras())

    private suspend inline fun <T> io(crossinline block: () -> T): T = withContext(AppDispatchers.io) { block() }

    // ---- 位置 ----
    suspend fun locations(query: String = ""): List<MockLocationItem> = io { db.getAllLocations(query) }
    suspend fun location(id: Long): MockLocationItem? = io { db.getLocationById(id) }
    suspend fun addLocation(item: MockLocationItem): Long = io { db.insertLocation(item, historySize()) }
    suspend fun updateLocation(item: MockLocationItem) = io { db.updateLocation(item) }
    suspend fun setLocationPinned(id: Long, pinned: Boolean) = io { db.setLocationPinned(id, pinned) }
    suspend fun deleteLocation(id: Long) = io { db.deleteLocation(id) }

    // ---- 路线 ----
    suspend fun routes(query: String = ""): List<MockRouteItem> = io { db.getAllRoutes(query) }
    suspend fun route(id: Long): MockRouteItem? = io { db.getRouteById(id) }
    suspend fun addRoute(item: MockRouteItem): Long = io { db.insertRoute(item) }
    suspend fun updateRoute(item: MockRouteItem) = io { db.updateRoute(item) }
    suspend fun setRoutePinned(id: Long, pinned: Boolean) = io { db.setRoutePinned(id, pinned) }
    suspend fun deleteRoute(id: Long) = io { db.deleteRoute(id) }

    // ---- Wi‑Fi ----
    suspend fun wifis(): List<MockWifiItem> = io { db.getAllWifis() }
    suspend fun wifi(id: Long): MockWifiItem? = io { db.getWifiById(id) }
    suspend fun addWifi(item: MockWifiItem): Long = io { db.insertWifi(item) }
    suspend fun updateWifi(item: MockWifiItem) = io { db.updateWifi(item) }
    suspend fun setWifiPinned(id: Long, pinned: Boolean) = io { db.setWifiPinned(id, pinned) }
    suspend fun deleteWifi(id: Long) = io { db.deleteWifi(id) }

    // ---- 目标 App ----
    suspend fun targetApps(): List<TargetAppItem> = io { db.getTargetApps() }
    suspend fun replaceTargetApps(apps: List<TargetAppItem>) = io { db.replaceTargetApps(apps) }
    suspend fun removeTargetApp(packageName: String) = io { db.removeTargetApp(packageName) }
    suspend fun clearTargetApps() = io { db.clearTargetApps() }

    // ---- 环境快照 ----
    suspend fun snapshots(): List<EnvironmentSnapshot> = io { db.getAllSnapshots() }
    suspend fun snapshot(id: Long): EnvironmentSnapshot? = io { db.getSnapshotById(id) }
    suspend fun addSnapshot(s: EnvironmentSnapshot): Long = io { db.insertSnapshot(s) }
    suspend fun renameSnapshot(id: Long, label: String) = io { db.renameSnapshot(id, label) }
    suspend fun deleteSnapshot(id: Long) = io { db.deleteSnapshot(id) }

    // ---- 统计与清理 ----
    suspend fun countHistoryItems(): Int = io { db.countHistoryItems() }
    suspend fun countTargetApps(): Int = io { db.countTargetApps() }
    suspend fun clearHistory() = io { db.clearHistoryAll() }

    // ---- 回收站 ----
    suspend fun trashEntries(): List<TrashEntry> = io { db.listTrash() }
    suspend fun countTrash(): Int = io { db.countTrash() }
    suspend fun restoreFromTrash(table: TrashTable, id: Long): Boolean = io { db.restoreFromTrash(table, id) }
    suspend fun deleteFromTrash(table: TrashTable, id: Long): Boolean = io { db.deleteFromTrash(table, id) }
    suspend fun emptyTrash(): Int = io { db.purgeTrash() }

    /** 启动时调用：彻底删除在回收站里超过 7 天的条目。 */
    suspend fun purgeExpiredTrash(nowMs: Long = System.currentTimeMillis()): Int =
        io { db.purgeTrash(TrashPolicy.expiryCutoff(nowMs)) }

    // ---- 清空前留底，撤销时放回 ----
    suspend fun backupRows(trashedOnly: Boolean = false): LocLabDatabase.RowBackup = io { db.backupRows(trashedOnly) }
    suspend fun putBackRows(backup: LocLabDatabase.RowBackup): Int = io { db.putBackRows(backup) }

    // ---- 备份 ----

    suspend fun exportJson(): String = io { BackupJsonCodec.encode(fullBundle()) }

    /**
     * 合并导入：已存在的记录（判重规则见 [BackupJsonCodec.newItemsOnly]）跳过，不覆盖也不删除现有数据。
     * 返回实际新增的条数；JSON 格式不对时抛异常，由界面提示。
     */
    suspend fun importJson(json: String): ImportResult = io {
        val incoming = BackupJsonCodec.decode(json)
        val fresh = BackupJsonCodec.newItemsOnly(fullBundle(), incoming)
        val added = db.insertBundle(fresh, historySize())
        extras?.fillMissing(fresh.extras)
        ImportResult(total = incoming.size, added = added)
    }

    /**
     * 云同步的“合并”一步：[remoteJson] 里本机没有的条目写进数据库（回收站里的也算“有”，删掉的不会被加回来），
     * 返回写入后的完整备份 JSON（只含正常条目），用来推回云端。远端为空时 [remoteJson] 传 null。
     */
    suspend fun mergeRemote(remoteJson: String?): MergeOutcome = io {
        val plan = BackupMerger.plan(fullBundle(includeTrashed = true), remoteJson)
        val added = if (plan.toInsert.size > 0) db.insertBundle(plan.toInsert, historySize()) else 0
        extras?.fillMissing(plan.toInsert.extras)
        val merged = fullBundle()
        MergeOutcome(
            remoteTotal = plan.remoteTotal,
            addedLocally = added,
            mergedTotal = merged.size,
            mergedJson = BackupJsonCodec.encode(merged)
        )
    }

    data class ImportResult(val total: Int, val added: Int) {
        val skipped: Int get() = total - added
    }
}

package com.loclab.freelocation.data.store

import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.TargetAppItem
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.withContext

/**
 * 界面和 AI 工具访问用户数据的统一入口：全部是 suspend 函数，内部切到 [AppDispatchers.io]，
 * 调用方不用再自己包 withContext，也就不会在主线程碰数据库。
 * 引擎内部已经在后台线程运行的少量代码仍直接用 [LocLabDatabase]。
 */
class LocLabRepository(
    private val db: LocLabDatabase,
    private val historySize: () -> Int
) {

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

    // ---- 备份 ----

    suspend fun exportJson(): String = io { BackupJsonCodec.encode(db.readBackupBundle()) }

    /**
     * 合并导入：已存在的记录（判重规则见 [BackupJsonCodec.newItemsOnly]）跳过，不覆盖也不删除现有数据。
     * 返回实际新增的条数；JSON 格式不对时抛异常，由界面提示。
     */
    suspend fun importJson(json: String): ImportResult = io {
        val incoming = BackupJsonCodec.decode(json)
        val fresh = BackupJsonCodec.newItemsOnly(db.readBackupBundle(), incoming)
        val added = db.insertBundle(fresh, historySize())
        ImportResult(total = incoming.size, added = added)
    }

    data class ImportResult(val total: Int, val added: Int) {
        val skipped: Int get() = total - added
    }
}

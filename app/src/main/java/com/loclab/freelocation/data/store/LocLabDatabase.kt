package com.loclab.freelocation.data.store

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.TargetAppItem
import com.loclab.freelocation.trash.TrashEntry
import com.loclab.freelocation.trash.TrashTable

class LocLabDatabase(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        LocLabSchema.create().forEach(db::execSQL)
    }

    /** 迁移语句见 [LocLabSchema.upgrade]：只加表/列，不动已有数据。 */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        LocLabSchema.upgrade(oldVersion) { table -> columnsOf(db, table) }.forEach(db::execSQL)
    }

    private fun columnsOf(db: SQLiteDatabase, table: String): Set<String> =
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            val idx = c.getColumnIndex("name")
            buildSet { while (c.moveToNext()) add(c.getString(idx)) }
        }

    // ---- Locations ----

    fun insertLocation(item: MockLocationItem, maxHistory: Int = 100): Long {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("name", item.name)
            put("address", item.address)
            put("city", item.city)
            put("country", item.country)
            put("latitude", item.latitude)
            put("longitude", item.longitude)
            put("altitude", item.altitude)
            put("accuracy", item.accuracy)
            put("pinned", if (item.pinned) 1 else 0)
            put("created_at", now)
            put("updated_at", now)
        }
        val id = writableDatabase.insert(TBL_LOCATIONS, null, cv)
        trimLocations(maxHistory)
        return id
    }

    fun updateLocation(item: MockLocationItem) {
        val cv = ContentValues().apply {
            put("name", item.name)
            put("address", item.address)
            put("city", item.city)
            put("country", item.country)
            put("latitude", item.latitude)
            put("longitude", item.longitude)
            put("altitude", item.altitude)
            put("accuracy", item.accuracy)
            put("pinned", if (item.pinned) 1 else 0)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update(TBL_LOCATIONS, cv, "id=?", arrayOf(item.id.toString()))
    }

    fun setLocationPinned(id: Long, pinned: Boolean) {
        val cv = ContentValues().apply {
            put("pinned", if (pinned) 1 else 0)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update(TBL_LOCATIONS, cv, "id=?", arrayOf(id.toString()))
    }

    /** 移到回收站（软删除），7 天内可恢复。 */
    fun deleteLocation(id: Long) {
        softDelete(TBL_LOCATIONS, id)
    }

    fun getLocationById(id: Long): MockLocationItem? {
        if (id <= 0L) return null
        readableDatabase.rawQuery(
            "SELECT * FROM $TBL_LOCATIONS WHERE id=? AND ${LocLabSchema.ACTIVE} LIMIT 1",
            arrayOf(id.toString())
        ).use { c ->
            return if (c.moveToFirst()) readLocation(c) else null
        }
    }

    fun getAllLocations(query: String = "", includeTrashed: Boolean = false): List<MockLocationItem> {
        val q = query.trim()
        val alive = if (includeTrashed) "1" else LocLabSchema.ACTIVE
        val sql = if (q.isEmpty()) {
            "SELECT * FROM $TBL_LOCATIONS WHERE $alive ORDER BY pinned DESC, updated_at DESC"
        } else {
            "SELECT * FROM $TBL_LOCATIONS WHERE $alive AND (name LIKE ? OR address LIKE ? OR CAST(latitude AS TEXT) LIKE ? OR CAST(longitude AS TEXT) LIKE ?) ORDER BY pinned DESC, updated_at DESC"
        }
        val args = if (q.isEmpty()) null else arrayOf("%$q%", "%$q%", "%$q%", "%$q%")
        val out = mutableListOf<MockLocationItem>()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) out += readLocation(c)
        }
        return out
    }

    private fun trimLocations(maxHistory: Int) {
        val limit = maxHistory.coerceIn(1, 300)
        writableDatabase.execSQL(
            """
            DELETE FROM $TBL_LOCATIONS
            WHERE pinned = 0 AND ${LocLabSchema.ACTIVE} AND id NOT IN (
                SELECT id FROM $TBL_LOCATIONS WHERE ${LocLabSchema.ACTIVE} ORDER BY pinned DESC, updated_at DESC LIMIT $limit
            )
            """.trimIndent()
        )
    }

    private fun readLocation(c: android.database.Cursor): MockLocationItem = MockLocationItem(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        address = c.getString(c.getColumnIndexOrThrow("address")),
        city = c.getString(c.getColumnIndexOrThrow("city")),
        country = c.getString(c.getColumnIndexOrThrow("country")),
        latitude = c.getDouble(c.getColumnIndexOrThrow("latitude")),
        longitude = c.getDouble(c.getColumnIndexOrThrow("longitude")),
        altitude = c.getDouble(c.getColumnIndexOrThrow("altitude")),
        accuracy = c.getFloat(c.getColumnIndexOrThrow("accuracy")),
        pinned = c.getInt(c.getColumnIndexOrThrow("pinned")) == 1,
        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at")),
        updatedAt = c.getLong(c.getColumnIndexOrThrow("updated_at"))
    )

    // ---- Routes ----

    fun insertRoute(item: MockRouteItem): Long {
        val cv = ContentValues().apply {
            put("name", item.name)
            put("start_name", item.startName)
            put("start_lat", item.startLat)
            put("start_lng", item.startLng)
            put("end_name", item.endName)
            put("end_lat", item.endLat)
            put("end_lng", item.endLng)
            put("waypoints_json", BackupJsonCodec.encodeWaypoints(item.waypoints))
            put("speed_mps", item.speedMps)
            put("repeat_flag", if (item.repeat) 1 else 0)
            put("pinned", if (item.pinned) 1 else 0)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert(TBL_ROUTES, null, cv)
    }

    fun updateRoute(item: MockRouteItem) {
        val cv = ContentValues().apply {
            put("name", item.name)
            put("start_name", item.startName)
            put("start_lat", item.startLat)
            put("start_lng", item.startLng)
            put("end_name", item.endName)
            put("end_lat", item.endLat)
            put("end_lng", item.endLng)
            put("waypoints_json", BackupJsonCodec.encodeWaypoints(item.waypoints))
            put("speed_mps", item.speedMps)
            put("repeat_flag", if (item.repeat) 1 else 0)
            put("pinned", if (item.pinned) 1 else 0)
        }
        writableDatabase.update(TBL_ROUTES, cv, "id=?", arrayOf(item.id.toString()))
    }

    fun setRoutePinned(id: Long, pinned: Boolean) {
        val cv = ContentValues().apply { put("pinned", if (pinned) 1 else 0) }
        writableDatabase.update(TBL_ROUTES, cv, "id=?", arrayOf(id.toString()))
    }

    /** 移到回收站（软删除），7 天内可恢复。 */
    fun deleteRoute(id: Long) {
        softDelete(TBL_ROUTES, id)
    }

    fun getRouteById(id: Long): MockRouteItem? {
        if (id <= 0L) return null
        readableDatabase.rawQuery(
            "SELECT * FROM $TBL_ROUTES WHERE id=? AND ${LocLabSchema.ACTIVE} LIMIT 1",
            arrayOf(id.toString())
        ).use { c ->
            return if (c.moveToFirst()) readRoute(c) else null
        }
    }

    fun getAllRoutes(query: String = "", includeTrashed: Boolean = false): List<MockRouteItem> {
        val q = query.trim()
        val alive = if (includeTrashed) "1" else LocLabSchema.ACTIVE
        val sql = if (q.isEmpty()) {
            "SELECT * FROM $TBL_ROUTES WHERE $alive ORDER BY pinned DESC, created_at DESC"
        } else {
            "SELECT * FROM $TBL_ROUTES WHERE $alive AND (name LIKE ? OR start_name LIKE ? OR end_name LIKE ?) ORDER BY pinned DESC, created_at DESC"
        }
        val args = if (q.isEmpty()) null else arrayOf("%$q%", "%$q%", "%$q%")
        val out = mutableListOf<MockRouteItem>()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) out += readRoute(c)
        }
        return out
    }

    private fun readRoute(c: android.database.Cursor): MockRouteItem = MockRouteItem(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        name = c.getString(c.getColumnIndexOrThrow("name")),
        startName = c.getString(c.getColumnIndexOrThrow("start_name")),
        startLat = c.getDouble(c.getColumnIndexOrThrow("start_lat")),
        startLng = c.getDouble(c.getColumnIndexOrThrow("start_lng")),
        endName = c.getString(c.getColumnIndexOrThrow("end_name")),
        endLat = c.getDouble(c.getColumnIndexOrThrow("end_lat")),
        endLng = c.getDouble(c.getColumnIndexOrThrow("end_lng")),
        waypoints = BackupJsonCodec.decodeWaypoints(c.getString(c.getColumnIndexOrThrow("waypoints_json"))),
        speedMps = c.getFloat(c.getColumnIndexOrThrow("speed_mps")),
        repeat = c.getInt(c.getColumnIndexOrThrow("repeat_flag")) == 1,
        pinned = c.getInt(c.getColumnIndexOrThrow("pinned")) == 1,
        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at"))
    )

    // ---- WiFi ----

    fun insertWifi(item: MockWifiItem): Long {
        val cv = ContentValues().apply {
            put("ssid", item.ssid)
            put("bssid", item.bssid)
            put("frequency", item.frequency)
            put("level", item.level)
            put("capabilities", item.capabilities)
            put("pinned", if (item.pinned) 1 else 0)
            put("created_at", System.currentTimeMillis())
        }
        return writableDatabase.insert(TBL_WIFIS, null, cv)
    }

    fun updateWifi(item: MockWifiItem) {
        val cv = ContentValues().apply {
            put("ssid", item.ssid)
            put("bssid", item.bssid)
            put("frequency", item.frequency)
            put("level", item.level)
            put("capabilities", item.capabilities)
            put("pinned", if (item.pinned) 1 else 0)
        }
        writableDatabase.update(TBL_WIFIS, cv, "id=?", arrayOf(item.id.toString()))
    }

    fun setWifiPinned(id: Long, pinned: Boolean) {
        val cv = ContentValues().apply { put("pinned", if (pinned) 1 else 0) }
        writableDatabase.update(TBL_WIFIS, cv, "id=?", arrayOf(id.toString()))
    }

    /** 移到回收站（软删除），7 天内可恢复。 */
    fun deleteWifi(id: Long) {
        softDelete(TBL_WIFIS, id)
    }

    fun getWifiById(id: Long): MockWifiItem? {
        if (id <= 0L) return null
        readableDatabase.rawQuery(
            "SELECT * FROM $TBL_WIFIS WHERE id=? AND ${LocLabSchema.ACTIVE} LIMIT 1",
            arrayOf(id.toString())
        ).use { c ->
            return if (c.moveToFirst()) readWifi(c) else null
        }
    }

    fun getAllWifis(includeTrashed: Boolean = false): List<MockWifiItem> {
        val out = mutableListOf<MockWifiItem>()
        val alive = if (includeTrashed) "1" else LocLabSchema.ACTIVE
        readableDatabase.rawQuery(
            "SELECT * FROM $TBL_WIFIS WHERE $alive ORDER BY pinned DESC, created_at DESC",
            null
        ).use { c ->
            while (c.moveToNext()) out += readWifi(c)
        }
        return out
    }

    private fun readWifi(c: android.database.Cursor): MockWifiItem = MockWifiItem(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        ssid = c.getString(c.getColumnIndexOrThrow("ssid")),
        bssid = c.getString(c.getColumnIndexOrThrow("bssid")),
        frequency = c.getInt(c.getColumnIndexOrThrow("frequency")),
        level = c.getInt(c.getColumnIndexOrThrow("level")),
        capabilities = c.getString(c.getColumnIndexOrThrow("capabilities")),
        pinned = c.getInt(c.getColumnIndexOrThrow("pinned")) == 1,
        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at"))
    )

    // ---- Targeted Apps ----

    fun replaceTargetApps(apps: List<TargetAppItem>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(TBL_TARGET_APPS, null, null)
            for (app in apps) {
                val cv = ContentValues().apply {
                    put("package_name", app.packageName)
                    put("app_name", app.appName)
                }
                db.insertWithOnConflict(TBL_TARGET_APPS, null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun removeTargetApp(packageName: String) {
        writableDatabase.delete(TBL_TARGET_APPS, "package_name=?", arrayOf(packageName))
    }

    fun clearTargetApps() {
        writableDatabase.delete(TBL_TARGET_APPS, null, null)
    }

    fun getTargetApps(): List<TargetAppItem> {
        val out = mutableListOf<TargetAppItem>()
        readableDatabase.rawQuery(
            "SELECT package_name, app_name FROM $TBL_TARGET_APPS ORDER BY app_name ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                out += TargetAppItem(
                    packageName = c.getString(0),
                    appName = c.getString(1),
                    selected = true
                )
            }
        }
        return out
    }

    // ---- Environment snapshots ----

    fun insertSnapshot(s: EnvironmentSnapshot): Long {
        val cv = ContentValues().apply {
            put("label", s.label)
            put("latitude", s.latitude)
            put("longitude", s.longitude)
            put("wifi_json", SnapshotCodec.encodeWifi(s.wifi))
            put("cell_json", SnapshotCodec.encodeCells(s.cells))
            put("bt_json", SnapshotCodec.encodeBluetooth(s.bluetooth))
            put("created_at", s.createdAt)
        }
        return writableDatabase.insert(TBL_SNAPSHOTS, null, cv)
    }

    fun renameSnapshot(id: Long, label: String) {
        val cv = ContentValues().apply { put("label", label) }
        writableDatabase.update(TBL_SNAPSHOTS, cv, "id=?", arrayOf(id.toString()))
    }

    /** 移到回收站（软删除），7 天内可恢复。 */
    fun deleteSnapshot(id: Long) {
        softDelete(TBL_SNAPSHOTS, id)
    }

    fun getSnapshotById(id: Long): EnvironmentSnapshot? {
        if (id <= 0L) return null
        readableDatabase.rawQuery("SELECT * FROM $TBL_SNAPSHOTS WHERE id=? AND ${LocLabSchema.ACTIVE} LIMIT 1", arrayOf(id.toString())).use { c ->
            return if (c.moveToFirst()) readSnapshot(c) else null
        }
    }

    fun getAllSnapshots(includeTrashed: Boolean = false): List<EnvironmentSnapshot> {
        val out = mutableListOf<EnvironmentSnapshot>()
        val alive = if (includeTrashed) "1" else LocLabSchema.ACTIVE
        readableDatabase.rawQuery("SELECT * FROM $TBL_SNAPSHOTS WHERE $alive ORDER BY created_at DESC", null).use { c ->
            while (c.moveToNext()) out += readSnapshot(c)
        }
        return out
    }

    private fun readSnapshot(c: android.database.Cursor): EnvironmentSnapshot = EnvironmentSnapshot(
        id = c.getLong(c.getColumnIndexOrThrow("id")),
        label = c.getString(c.getColumnIndexOrThrow("label")),
        latitude = c.getDouble(c.getColumnIndexOrThrow("latitude")),
        longitude = c.getDouble(c.getColumnIndexOrThrow("longitude")),
        wifi = SnapshotCodec.decodeWifi(c.getString(c.getColumnIndexOrThrow("wifi_json"))),
        cells = SnapshotCodec.decodeCells(c.getString(c.getColumnIndexOrThrow("cell_json"))),
        bluetooth = SnapshotCodec.decodeBluetooth(c.getString(c.getColumnIndexOrThrow("bt_json"))),
        createdAt = c.getLong(c.getColumnIndexOrThrow("created_at"))
    )

    // ---- Counts & Cleanup ----

    /** 正常（未在回收站的）历史条数。 */
    fun countHistoryItems(): Int =
        LocLabSchema.SOFT_DELETE_TABLES.sumOf { countTable(it, LocLabSchema.ACTIVE) }

    fun countTargetApps(): Int = countTable(TBL_TARGET_APPS)

    fun clearHistoryAll() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete(TBL_LOCATIONS, null, null)
            db.delete(TBL_ROUTES, null, null)
            db.delete(TBL_WIFIS, null, null)
            db.delete(TBL_SNAPSHOTS, null, null)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun countTable(table: String, where: String = "1"): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $table WHERE $where", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    // ---- 留底与还原（AI 的撤销用） ----

    /** 几张表的整行内容，还原时原样放回，id 不变。 */
    class RowBackup internal constructor(internal val rows: Map<String, List<ContentValues>>) {
        val size: Int get() = rows.values.sumOf { it.size }
    }

    /** 留底已保存的内容；[trashedOnly] 只留回收站里的。 */
    fun backupRows(trashedOnly: Boolean = false): RowBackup {
        val where = if (trashedOnly) " WHERE ${LocLabSchema.COL_DELETED_AT} > 0" else ""
        return RowBackup(LocLabSchema.SOFT_DELETE_TABLES.associateWith { table ->
            readableDatabase.rawQuery("SELECT * FROM $table$where", null).use { c ->
                buildList {
                    while (c.moveToNext()) add(ContentValues().also { android.database.DatabaseUtils.cursorRowToContentValues(c, it) })
                }
            }
        })
    }

    /** 把留底里现在缺的行放回去，已经在的不动。返回放回了几行。 */
    fun putBackRows(backup: RowBackup): Int {
        val db = writableDatabase
        var n = 0
        db.beginTransaction()
        try {
            backup.rows.forEach { (table, rows) ->
                rows.forEach { if (db.insertWithOnConflict(table, null, it, SQLiteDatabase.CONFLICT_IGNORE) >= 0) n++ }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return n
    }

    // ---- Trash (soft delete) ----

    private fun softDelete(table: String, id: Long, nowMs: Long = System.currentTimeMillis()) {
        val cv = ContentValues().apply { put(LocLabSchema.COL_DELETED_AT, nowMs) }
        writableDatabase.update(table, cv, "id=? AND ${LocLabSchema.ACTIVE}", arrayOf(id.toString()))
    }

    /** 回收站列表，按删除时间倒序。 */
    fun listTrash(): List<TrashEntry> {
        val out = mutableListOf<TrashEntry>()
        TrashTable.entries.forEach { t ->
            readableDatabase.rawQuery(
                "SELECT id, ${t.titleCol}, ${t.subtitleCol}, ${LocLabSchema.COL_DELETED_AT} FROM ${t.tableName} " +
                    "WHERE ${LocLabSchema.COL_DELETED_AT} > 0",
                null
            ).use { c ->
                while (c.moveToNext()) {
                    out += TrashEntry(
                        table = t,
                        id = c.getLong(0),
                        title = c.getString(1).orEmpty(),
                        subtitle = c.getString(2).orEmpty(),
                        deletedAt = c.getLong(3)
                    )
                }
            }
        }
        return out.sortedByDescending { it.deletedAt }
    }

    fun countTrash(): Int =
        LocLabSchema.SOFT_DELETE_TABLES.sumOf { countTable(it, "${LocLabSchema.COL_DELETED_AT} > 0") }

    fun restoreFromTrash(table: TrashTable, id: Long): Boolean {
        val cv = ContentValues().apply { put(LocLabSchema.COL_DELETED_AT, 0L) }
        return writableDatabase.update(table.tableName, cv, "id=? AND ${LocLabSchema.COL_DELETED_AT} > 0", arrayOf(id.toString())) > 0
    }

    fun deleteFromTrash(table: TrashTable, id: Long): Boolean =
        writableDatabase.delete(table.tableName, "id=? AND ${LocLabSchema.COL_DELETED_AT} > 0", arrayOf(id.toString())) > 0

    /** 清空回收站；[olderThanMs] > 0 时只删删除时间早于它的（过期清理）。 */
    fun purgeTrash(olderThanMs: Long = 0L): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            var total = 0
            LocLabSchema.SOFT_DELETE_TABLES.forEach { table ->
                total += if (olderThanMs > 0L) {
                    db.delete(table, "${LocLabSchema.COL_DELETED_AT} > 0 AND ${LocLabSchema.COL_DELETED_AT} <= ?", arrayOf(olderThanMs.toString()))
                } else {
                    db.delete(table, "${LocLabSchema.COL_DELETED_AT} > 0", null)
                }
            }
            db.setTransactionSuccessful()
            return total
        } finally {
            db.endTransaction()
        }
    }

    // ---- Backup ----

    /**
     * 备份用：一次读出全部用户数据（同一个读事务里，保证前后一致）。
     * 导出/上传只要正常条目；[includeTrashed] 给云同步判重用，回收站里的不会被云端副本加回来。
     */
    fun readBackupBundle(includeTrashed: Boolean = false): BackupBundle {
        val db = readableDatabase
        db.beginTransactionNonExclusive()
        try {
            return BackupBundle(
                locations = getAllLocations(includeTrashed = includeTrashed),
                routes = getAllRoutes(includeTrashed = includeTrashed),
                wifis = getAllWifis(includeTrashed),
                targetApps = getTargetApps(),
                snapshots = getAllSnapshots(includeTrashed)
            ).also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    /** 把（已去重的）备份写进数据库，单个事务，返回写入条数。目标 App 是追加，不会清掉已有的。 */
    fun insertBundle(bundle: BackupBundle, maxHistory: Int): Int {
        val db = writableDatabase
        db.beginTransaction()
        try {
            bundle.locations.forEach { insertLocation(it, maxHistory) }
            bundle.routes.forEach { insertRoute(it) }
            bundle.wifis.forEach { insertWifi(it) }
            bundle.snapshots.forEach { insertSnapshot(it) }
            bundle.targetApps.forEach { app ->
                val cv = ContentValues().apply {
                    put("package_name", app.packageName)
                    put("app_name", app.appName)
                }
                db.insertWithOnConflict(TBL_TARGET_APPS, null, cv, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
            return bundle.size
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        const val DB_NAME = "loclab.db"
        const val DB_VERSION = 3
        const val TBL_LOCATIONS = "history_locations"
        const val TBL_ROUTES = "history_routes"
        const val TBL_WIFIS = "history_wifis"
        const val TBL_TARGET_APPS = "targeted_apps"
        const val TBL_SNAPSHOTS = "environment_snapshots"
    }
}

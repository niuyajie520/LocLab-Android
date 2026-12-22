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
        LocLabSchema.upgrade(oldVersion).forEach(db::execSQL)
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

    fun deleteLocation(id: Long) {
        writableDatabase.delete(TBL_LOCATIONS, "id=?", arrayOf(id.toString()))
    }

    fun getLocationById(id: Long): MockLocationItem? {
        if (id <= 0L) return null
        readableDatabase.rawQuery(
            "SELECT * FROM $TBL_LOCATIONS WHERE id=? LIMIT 1",
            arrayOf(id.toString())
        ).use { c ->
            return if (c.moveToFirst()) readLocation(c) else null
        }
    }

    fun getAllLocations(query: String = ""): List<MockLocationItem> {
        val q = query.trim()
        val sql = if (q.isEmpty()) {
            "SELECT * FROM $TBL_LOCATIONS ORDER BY pinned DESC, updated_at DESC"
        } else {
            "SELECT * FROM $TBL_LOCATIONS WHERE name LIKE ? OR address LIKE ? OR CAST(latitude AS TEXT) LIKE ? OR CAST(longitude AS TEXT) LIKE ? ORDER BY pinned DESC, updated_at DESC"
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
            WHERE pinned = 0 AND id NOT IN (
                SELECT id FROM $TBL_LOCATIONS ORDER BY pinned DESC, updated_at DESC LIMIT $limit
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

    fun deleteRoute(id: Long) {
        writableDatabase.delete(TBL_ROUTES, "id=?", arrayOf(id.toString()))
    }

    fun getRouteById(id: Long): MockRouteItem? {
        if (id <= 0L) return null
        readableDatabase.rawQuery(
            "SELECT * FROM $TBL_ROUTES WHERE id=? LIMIT 1",
            arrayOf(id.toString())
        ).use { c ->
            return if (c.moveToFirst()) readRoute(c) else null
        }
    }

    fun getAllRoutes(query: String = ""): List<MockRouteItem> {
        val q = query.trim()
        val sql = if (q.isEmpty()) {
            "SELECT * FROM $TBL_ROUTES ORDER BY pinned DESC, created_at DESC"
        } else {
            "SELECT * FROM $TBL_ROUTES WHERE name LIKE ? OR start_name LIKE ? OR end_name LIKE ? ORDER BY pinned DESC, created_at DESC"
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

    fun deleteWifi(id: Long) {
        writableDatabase.delete(TBL_WIFIS, "id=?", arrayOf(id.toString()))
    }

    fun getWifiById(id: Long): MockWifiItem? {
        if (id <= 0L) return null
        readableDatabase.rawQuery(
            "SELECT * FROM $TBL_WIFIS WHERE id=? LIMIT 1",
            arrayOf(id.toString())
        ).use { c ->
            return if (c.moveToFirst()) readWifi(c) else null
        }
    }

    fun getAllWifis(): List<MockWifiItem> {
        val out = mutableListOf<MockWifiItem>()
        readableDatabase.rawQuery(
            "SELECT * FROM $TBL_WIFIS ORDER BY pinned DESC, created_at DESC",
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

    fun deleteSnapshot(id: Long) {
        writableDatabase.delete(TBL_SNAPSHOTS, "id=?", arrayOf(id.toString()))
    }

    fun getSnapshotById(id: Long): EnvironmentSnapshot? {
        if (id <= 0L) return null
        readableDatabase.rawQuery("SELECT * FROM $TBL_SNAPSHOTS WHERE id=? LIMIT 1", arrayOf(id.toString())).use { c ->
            return if (c.moveToFirst()) readSnapshot(c) else null
        }
    }

    fun getAllSnapshots(): List<EnvironmentSnapshot> {
        val out = mutableListOf<EnvironmentSnapshot>()
        readableDatabase.rawQuery("SELECT * FROM $TBL_SNAPSHOTS ORDER BY created_at DESC", null).use { c ->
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

    fun countHistoryItems(): Int =
        countTable(TBL_LOCATIONS) + countTable(TBL_ROUTES) + countTable(TBL_WIFIS) + countTable(TBL_SNAPSHOTS)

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

    private fun countTable(table: String): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM $table", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    // ---- Backup ----

    /** 备份用：一次读出全部用户数据（同一个读事务里，保证前后一致）。 */
    fun readBackupBundle(): BackupBundle {
        val db = readableDatabase
        db.beginTransactionNonExclusive()
        try {
            return BackupBundle(
                locations = getAllLocations(),
                routes = getAllRoutes(),
                wifis = getAllWifis(),
                targetApps = getTargetApps(),
                snapshots = getAllSnapshots()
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
        const val DB_VERSION = 2
        const val TBL_LOCATIONS = "history_locations"
        const val TBL_ROUTES = "history_routes"
        const val TBL_WIFIS = "history_wifis"
        const val TBL_TARGET_APPS = "targeted_apps"
        const val TBL_SNAPSHOTS = "environment_snapshots"
    }
}

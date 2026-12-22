package com.loclab.freelocation.data.store

/**
 * 数据库表结构与迁移语句。纯 Kotlin 字符串，不依赖 Android，JVM 单测里能用真 SQLite 跑一遍迁移。
 * 规则：只做加法，每个版本只新增表/列，从不删改已有数据。
 */
object LocLabSchema {

    /** 1.x（数据库 v1）的全部表。 */
    val V1: List<String> = listOf(
        """
            CREATE TABLE ${LocLabDatabase.TBL_LOCATIONS} (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                address TEXT NOT NULL DEFAULT '',
                city TEXT NOT NULL DEFAULT '',
                country TEXT NOT NULL DEFAULT '',
                latitude REAL NOT NULL,
                longitude REAL NOT NULL,
                altitude REAL NOT NULL DEFAULT 0.0,
                accuracy REAL NOT NULL DEFAULT 1.2,
                pinned INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """.trimIndent(),
        """
            CREATE TABLE ${LocLabDatabase.TBL_ROUTES} (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                start_name TEXT NOT NULL,
                start_lat REAL NOT NULL,
                start_lng REAL NOT NULL,
                end_name TEXT NOT NULL,
                end_lat REAL NOT NULL,
                end_lng REAL NOT NULL,
                waypoints_json TEXT NOT NULL DEFAULT '[]',
                speed_mps REAL NOT NULL DEFAULT 5.0,
                repeat_flag INTEGER NOT NULL DEFAULT 0,
                pinned INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
        """.trimIndent(),
        """
            CREATE TABLE ${LocLabDatabase.TBL_WIFIS} (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                ssid TEXT NOT NULL,
                bssid TEXT NOT NULL,
                frequency INTEGER NOT NULL DEFAULT 2437,
                level INTEGER NOT NULL DEFAULT -55,
                capabilities TEXT NOT NULL DEFAULT '[WPA2-PSK-CCMP][ESS]',
                pinned INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
        """.trimIndent(),
        """
            CREATE TABLE ${LocLabDatabase.TBL_TARGET_APPS} (
                package_name TEXT PRIMARY KEY,
                app_name TEXT NOT NULL
            )
        """.trimIndent(),
        "CREATE INDEX idx_locations_order ON ${LocLabDatabase.TBL_LOCATIONS}(pinned DESC, updated_at DESC)",
        "CREATE INDEX idx_routes_order ON ${LocLabDatabase.TBL_ROUTES}(pinned DESC, created_at DESC)",
        "CREATE INDEX idx_wifis_order ON ${LocLabDatabase.TBL_WIFIS}(pinned DESC, created_at DESC)"
    )

    /** v2（2.0.0）：环境快照表。 */
    val V2_SNAPSHOTS: List<String> = listOf(
        """
        CREATE TABLE IF NOT EXISTS ${LocLabDatabase.TBL_SNAPSHOTS} (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            label TEXT NOT NULL,
            latitude REAL NOT NULL,
            longitude REAL NOT NULL,
            wifi_json TEXT NOT NULL DEFAULT '[]',
            cell_json TEXT NOT NULL DEFAULT '[]',
            bt_json TEXT NOT NULL DEFAULT '[]',
            created_at INTEGER NOT NULL
        )
        """.trimIndent(),
        "CREATE INDEX IF NOT EXISTS idx_snapshots_order ON ${LocLabDatabase.TBL_SNAPSHOTS}(created_at DESC)"
    )

    /** 全新安装建库。 */
    fun create(): List<String> = V1 + V2_SNAPSHOTS

    /** 从 [oldVersion] 升到当前版本要执行的语句。 */
    fun upgrade(oldVersion: Int): List<String> = buildList {
        if (oldVersion < 2) addAll(V2_SNAPSHOTS)
    }
}

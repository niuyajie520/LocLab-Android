package com.loclab.freelocation

import com.loclab.freelocation.data.store.LocLabSchema
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.sql.Connection
import java.sql.DriverManager

/** 用真 SQLite 验证：1.x 的库升级到 2.0 后旧数据一条不少，新表可用；全新安装和升级得到同样的表。 */
class DatabaseMigrationTest {

    private fun open(): Connection = DriverManager.getConnection("jdbc:sqlite::memory:")

    private fun Connection.exec(sql: String) = createStatement().use { it.execute(sql) }

    private fun Connection.count(table: String): Int =
        createStatement().use { st -> st.executeQuery("SELECT COUNT(*) FROM $table").use { it.next(); it.getInt(1) } }

    private fun Connection.tables(): Set<String> = createStatement().use { st ->
        st.executeQuery("SELECT name FROM sqlite_master WHERE type IN ('table','index') AND name NOT LIKE 'sqlite_%'").use { rs ->
            buildSet { while (rs.next()) add(rs.getString(1)) }
        }
    }

    @Test
    fun upgradeFromV1KeepsDataAndAddsSnapshots() = open().use { db ->
        LocLabSchema.V1.forEach { db.exec(it) }
        db.exec("INSERT INTO history_locations(name, latitude, longitude, created_at, updated_at) VALUES ('West Lake', 30.25, 120.15, 1, 1)")
        db.exec("INSERT INTO history_routes(name, start_name, start_lat, start_lng, end_name, end_lat, end_lng, created_at) VALUES ('r', 'a', 1, 2, 'b', 3, 4, 1)")
        db.exec("INSERT INTO history_wifis(ssid, bssid, created_at) VALUES ('Cafe', 'aa:bb:cc:dd:ee:ff', 1)")
        db.exec("INSERT INTO targeted_apps(package_name, app_name) VALUES ('com.example.maps', 'Maps')")

        LocLabSchema.upgrade(1).forEach { db.exec(it) }

        assertEquals(1, db.count("history_locations"))
        assertEquals(1, db.count("history_routes"))
        assertEquals(1, db.count("history_wifis"))
        assertEquals(1, db.count("targeted_apps"))
        db.exec("INSERT INTO environment_snapshots(label, latitude, longitude, created_at) VALUES ('s', 30.25, 120.15, 2)")
        db.createStatement().use { st ->
            st.executeQuery("SELECT wifi_json, cell_json, bt_json FROM environment_snapshots").use { rs ->
                assertTrue(rs.next())
                assertEquals("[]", rs.getString(1))
                assertEquals("[]", rs.getString(2))
                assertEquals("[]", rs.getString(3))
            }
        }
    }

    @Test
    fun freshInstallMatchesUpgradedSchema() {
        val fresh = open().use { db -> LocLabSchema.create().forEach { db.exec(it) }; db.tables() }
        val upgraded = open().use { db ->
            LocLabSchema.V1.forEach { db.exec(it) }
            LocLabSchema.upgrade(1).forEach { db.exec(it) }
            db.tables()
        }
        assertEquals(fresh, upgraded)
        assertTrue("environment_snapshots" in fresh)
    }

    @Test
    fun upgradeIsIdempotentAndNoOpWhenCurrent() = open().use { db ->
        LocLabSchema.create().forEach { db.exec(it) }
        LocLabSchema.upgrade(1).forEach { db.exec(it) } // IF NOT EXISTS：重复执行不报错
        assertTrue(LocLabSchema.upgrade(2).isEmpty())
    }
}

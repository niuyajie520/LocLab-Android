package com.loclab.freelocation

import com.loclab.freelocation.data.model.CellSample
import com.loclab.freelocation.data.model.CellType
import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.data.model.TargetAppItem
import com.loclab.freelocation.data.model.WifiSample
import com.loclab.freelocation.data.store.BackupBundle
import com.loclab.freelocation.data.store.BackupJsonCodec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackupJsonCodecTest {

    private val sample = BackupBundle(
        locations = listOf(
            MockLocationItem(name = "West Lake", address = "Hangzhou", latitude = 30.2431, longitude = 120.1495, altitude = 8.0, pinned = true),
            MockLocationItem(name = "The Bund", latitude = 31.2400, longitude = 121.4900, accuracy = 3.5f)
        ),
        routes = listOf(
            MockRouteItem(
                name = "Lake loop",
                startName = "A", startLat = 30.24, startLng = 120.14,
                endName = "B", endLat = 30.26, endLng = 120.16,
                waypoints = listOf(RoutePoint(30.24, 120.14), RoutePoint(30.25, 120.15, 12.0, 1.5f), RoutePoint(30.26, 120.16)),
                speedMps = 4.2f, repeat = true
            )
        ),
        wifis = listOf(MockWifiItem(ssid = "Cafe", bssid = "AA:BB:CC:DD:EE:FF", frequency = 5180, level = -48)),
        targetApps = listOf(TargetAppItem("com.example.maps", "Maps")),
        snapshots = listOf(
            EnvironmentSnapshot(
                label = "Office", latitude = 31.23, longitude = 121.47, createdAt = 1234L,
                wifi = listOf(WifiSample("Office", "aa:bb:cc:dd:ee:10", -55, 5745)),
                cells = listOf(CellSample(CellType.LTE, "460", "00", 1, 2L, 3, 1850, -90, registered = true))
            )
        )
    )

    @Test
    fun roundTripKeepsEveryField() {
        val json = BackupJsonCodec.encode(sample, exportedAt = 1L)
        assertEquals(BackupJsonCodec.FORMAT_V2, JSONObject(json).getString("format"))
        val back = BackupJsonCodec.decode(json)
        assertEquals(sample.locations.map { it.copy(createdAt = 0, updatedAt = 0) }, back.locations.map { it.copy(createdAt = 0, updatedAt = 0) })
        assertEquals(sample.routes.map { it.copy(createdAt = 0) }, back.routes.map { it.copy(createdAt = 0) })
        assertEquals(sample.wifis.map { it.copy(createdAt = 0) }, back.wifis.map { it.copy(createdAt = 0) })
        assertEquals(sample.targetApps, back.targetApps)
        assertEquals(sample.snapshots, back.snapshots)
    }

    @Test
    fun v1BackupHasNoSnapshotsAndStillDecodes() {
        val v1 = JSONObject(BackupJsonCodec.encode(sample, exportedAt = 1L)).apply {
            put("format", BackupJsonCodec.FORMAT_V1)
            remove("snapshots")
        }.toString()
        val b = BackupJsonCodec.decode(v1)
        assertEquals(sample.locations.size, b.locations.size)
        assertTrue(b.snapshots.isEmpty())
    }

    @Test
    fun mergeSkipsSnapshotsAlreadyPresent() {
        val dup = sample.snapshots.single().copy(id = 99)
        val other = dup.copy(createdAt = 5678L)
        val fresh = BackupJsonCodec.newItemsOnly(sample, BackupBundle(snapshots = listOf(dup, other, other)))
        assertEquals(listOf(5678L), fresh.snapshots.map { it.createdAt })
    }

    @Test
    fun decodeSkipsBrokenEntriesInsteadOfFailing() {
        val json = """
            {"locations":[{"name":"ok","lat":30.1,"lng":120.1},{"name":"no lng","lat":30.1},
                          {"name":"bad","lat":"x","lng":1},{"name":"out","lat":95,"lng":1}, 7],
             "routes":[{"name":"r","startLat":1,"startLng":2,"endLat":3}],
             "wifis":[{"ssid":"","bssid":""},{"ssid":"Home","bssid":"11:22:33:44:55:66"}],
             "targetApps":[{"packageName":"  "},{"packageName":"com.example.chat"}]}
        """.trimIndent()
        val b = BackupJsonCodec.decode(json)
        assertEquals(listOf("ok"), b.locations.map { it.name })
        assertTrue(b.routes.isEmpty())
        assertEquals(listOf("Home"), b.wifis.map { it.ssid })
        assertEquals(listOf("com.example.chat"), b.targetApps.map { it.packageName })
        assertEquals("com.example.chat", b.targetApps.single().appName)
    }

    @Test
    fun oldBackupWithoutOptionalFieldsStillImports() {
        val b = BackupJsonCodec.decode("""{"format":"loclab-backup-v1","locations":[{"lat":1.5,"lng":2.5}]}""")
        val l = b.locations.single()
        assertEquals("Imported", l.name)
        assertEquals(1.2f, l.accuracy)
        assertEquals(0.0, l.altitude, 0.0)
    }

    @Test
    fun mergeKeepsOnlyNewItems() {
        val incoming = BackupBundle(
            locations = sample.locations + MockLocationItem(name = "West Lake", latitude = 30.243104, longitude = 120.149502) +
                MockLocationItem(name = "New place", latitude = 22.5, longitude = 114.0) +
                MockLocationItem(name = "New place", latitude = 22.5, longitude = 114.0),
            routes = sample.routes,
            wifis = sample.wifis.map { it.copy(bssid = it.bssid.lowercase()) } + MockWifiItem(ssid = "Other", bssid = "01:02:03:04:05:06"),
            targetApps = sample.targetApps + TargetAppItem("com.example.chat", "Chat")
        )
        val fresh = BackupJsonCodec.newItemsOnly(sample, incoming)
        assertEquals(listOf("New place"), fresh.locations.map { it.name })
        assertTrue(fresh.routes.isEmpty())
        assertEquals(listOf("Other"), fresh.wifis.map { it.ssid })
        assertEquals(listOf("com.example.chat"), fresh.targetApps.map { it.packageName })
    }

    @Test
    fun waypointColumnCodecIsStable() {
        val pts = sample.routes.single().waypoints
        val text = BackupJsonCodec.encodeWaypoints(pts)
        assertEquals(pts, BackupJsonCodec.decodeWaypoints(text))
        assertTrue(BackupJsonCodec.decodeWaypoints("not json").isEmpty())
        assertTrue(BackupJsonCodec.decodeWaypoints(null).isEmpty())
    }
}

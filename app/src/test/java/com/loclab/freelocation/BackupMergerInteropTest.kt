package com.loclab.freelocation

import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.data.model.TargetAppItem
import com.loclab.freelocation.data.store.BackupBundle
import com.loclab.freelocation.data.store.BackupJsonCodec
import com.loclab.freelocation.sync.BackupMerger
import com.loclab.freelocation.sync.NotABackupException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 云同步合并 ↔ BackupJsonCodec 互通：合并结果能被导入/导出原样读回，判重和“导入备份”一致。 */
class BackupMergerInteropTest {

    private fun loc(name: String, lat: Double, lng: Double, pinned: Boolean = false) =
        MockLocationItem(name = name, latitude = lat, longitude = lng, pinned = pinned)

    private fun route(name: String, wps: List<RoutePoint>) = MockRouteItem(
        name = name, startName = "A", startLat = 30.24, startLng = 120.14,
        endName = "B", endLat = 30.26, endLng = 120.16, waypoints = wps
    )

    /** 模拟 repo.mergeRemote：插入 toInsert 后再导出。 */
    private fun mergeAndExport(local: BackupBundle, remoteJson: String?): Pair<BackupMerger.Plan, BackupBundle> {
        val plan = BackupMerger.plan(local, remoteJson)
        val merged = BackupBundle(
            locations = local.locations + plan.toInsert.locations,
            routes = local.routes + plan.toInsert.routes,
            wifis = local.wifis + plan.toInsert.wifis,
            targetApps = local.targetApps + plan.toInsert.targetApps,
            snapshots = local.snapshots + plan.toInsert.snapshots
        )
        return plan to BackupJsonCodec.decode(BackupJsonCodec.encode(merged))
    }

    @Test
    fun mergedBundleRoundTripsThroughCodecLosslessly() {
        val local = BackupBundle(
            locations = listOf(loc("West Lake", 30.2431, 120.1495, pinned = true)),
            wifis = listOf(MockWifiItem(ssid = "Cafe", bssid = "aa:bb:cc:dd:ee:ff", frequency = 5180, level = -48)),
            targetApps = listOf(TargetAppItem("com.example.maps", "Maps"))
        )
        val remote = BackupBundle(
            locations = listOf(loc("West Lake", 30.2431, 120.1495), loc("The Bund", 31.24, 121.49)),
            routes = listOf(route("Loop", listOf(RoutePoint(30.24, 120.14), RoutePoint(30.25, 120.15, 12.0, 1.5f), RoutePoint(30.26, 120.16)))),
            snapshots = listOf(EnvironmentSnapshot(label = "Office", latitude = 31.23, longitude = 121.47, createdAt = 99L)),
            targetApps = listOf(TargetAppItem("com.example.maps", "Maps"), TargetAppItem("com.example.nav", "Nav"))
        )
        val (plan, back) = mergeAndExport(local, BackupJsonCodec.encode(remote))

        assertEquals(remote.size, plan.remoteTotal)
        assertEquals(listOf("The Bund"), plan.toInsert.locations.map { it.name })
        assertEquals(1, plan.toInsert.routes.size)
        assertEquals(1, plan.toInsert.snapshots.size)
        assertEquals(listOf("com.example.nav"), plan.toInsert.targetApps.map { it.packageName })
        assertEquals(2, back.locations.size)
        assertTrue(back.locations.first { it.name == "West Lake" }.pinned)
        assertEquals(remote.routes.single().waypoints, back.routes.single().waypoints)
        assertEquals(remote.snapshots.single(), back.snapshots.single())

        // 第二次同步：什么都不该再加
        val again = BackupMerger.plan(back, BackupJsonCodec.encode(back))
        assertEquals(0, again.toInsert.size)
    }

    @Test
    fun routesWithDifferentWaypointsAreBothKept() {
        val a = route("Commute", listOf(RoutePoint(30.24, 120.14), RoutePoint(30.26, 120.16)))
        val b = route("Commute", listOf(RoutePoint(30.24, 120.14), RoutePoint(30.25, 120.13), RoutePoint(30.26, 120.16)))
        val plan = BackupMerger.plan(BackupBundle(routes = listOf(a)), BackupJsonCodec.encode(BackupBundle(routes = listOf(b))))
        assertEquals(1, plan.toInsert.routes.size)
    }

    @Test
    fun sameBssidWithDifferentSsidIsKept() {
        val local = BackupBundle(wifis = listOf(MockWifiItem(ssid = "Home", bssid = "AA:BB:CC:00:00:01")))
        val remote = BackupBundle(
            wifis = listOf(
                MockWifiItem(ssid = "Home", bssid = "aa:bb:cc:00:00:01"),
                MockWifiItem(ssid = "Home-Guest", bssid = "aa:bb:cc:00:00:01")
            )
        )
        val plan = BackupMerger.plan(local, BackupJsonCodec.encode(remote))
        assertEquals(listOf("Home-Guest"), plan.toInsert.wifis.map { it.ssid })
    }

    @Test
    fun itemInLocalTrashIsNotResurrected() {
        // existing 传的是“含回收站”的全部数据
        val trashed = loc("Old office", 31.2, 121.4)
        val plan = BackupMerger.plan(BackupBundle(locations = listOf(trashed)), BackupJsonCodec.encode(BackupBundle(locations = listOf(trashed))))
        assertEquals(0, plan.toInsert.size)
    }

    @Test
    fun v1RemoteBackupMerges() {
        val v1 = """{"format":"loclab-backup-v1","locations":[{"name":"Pier","lat":22.3,"lng":114.1}],"routes":[],"wifis":[],"targetApps":[]}"""
        val plan = BackupMerger.plan(BackupBundle(), v1)
        assertEquals(1, plan.toInsert.locations.size)
    }

    @Test
    fun emptyRemoteMeansFirstSync() {
        assertEquals(0, BackupMerger.plan(BackupBundle(locations = listOf(loc("x", 1.0, 2.0))), null).toInsert.size)
        assertEquals(0, BackupMerger.plan(BackupBundle(), "   ").remoteTotal)
    }

    @Test(expected = NotABackupException::class)
    fun unrelatedJsonIsRejectedNotOverwritten() {
        BackupMerger.plan(BackupBundle(), """{"name":"my notes","items":[1,2,3]}""")
    }
}

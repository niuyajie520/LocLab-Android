package com.loclab.freelocation

import com.loclab.freelocation.data.model.CellSample
import com.loclab.freelocation.data.model.CellType
import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.WifiSample
import com.loclab.freelocation.data.store.SnapshotCodec
import com.loclab.freelocation.env.ActiveEnvironment
import com.loclab.freelocation.xposed.EnvDecodeCache
import com.loclab.freelocation.xposed.HookObjects
import com.loclab.freelocation.xposed.RootConfigCodec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class EnvironmentBridgeTest {

    private val snap = EnvironmentSnapshot(
        id = 7,
        label = "West Lake",
        latitude = 30.2500,
        longitude = 120.1500,
        wifi = listOf(WifiSample("Lake Cafe", "aa:bb:cc:dd:ee:01", -50, 2437)),
        cells = listOf(CellSample(CellType.LTE, "460", "11", 1, 2L, 3, 100, -90, registered = true, operator = "CTCC"))
    )

    @After
    fun tearDown() = ActiveEnvironment.set(null)

    @Test
    fun payloadOnlyNearTheCapturePoint() {
        ActiveEnvironment.set(snap)
        assertNotNull(ActiveEnvironment.payloadFor(30.2510, 120.1510)) // ~140 m
        assertNull(ActiveEnvironment.payloadFor(30.2900, 120.1500)) // ~4.4 km
        ActiveEnvironment.set(null)
        assertNull(ActiveEnvironment.payloadFor(30.2500, 120.1500))
    }

    @Test
    fun rootJsonEnvironmentDrivesCellsAndOperator() {
        val p = ActiveEnvironment.run { set(snap); payloadFor(snap.latitude, snap.longitude)!! }
        val root = JSONObject()
            .put("location", JSONObject().put("active", true).put("lat", 30.25).put("lng", 120.15))
            .put("cellsMockEnabled", false)
            .put("environment", JSONObject().put("id", p.id).put("wifi", JSONArray(p.wifiJson)).put("cells", JSONArray(p.cellJson)))
        val cfg = RootConfigCodec.parse(root.toString())
        assertTrue(cfg.useEnvCells)
        assertTrue(cfg.useEnvWifi)
        // 合成基站开关关着，快照基站照样生效
        assertTrue(cfg.hasMockCell)
        assertEquals("46011", cfg.plmnNumeric)
        assertEquals("CTCC", cfg.operatorName)
        assertEquals("cn", cfg.countryIso)
    }

    @Test
    fun withoutEnvironmentFallsBackToSynthesizedCell() {
        val cfg = RootConfigCodec.parse(
            """{"location":{"active":true},"cellsMockEnabled":true,"cell":{"mcc":460,"mncStr":"00","op":"CMCC","iso":"cn"}}"""
        )
        assertFalse(cfg.useEnvCells)
        assertFalse(cfg.useEnvWifi)
        assertEquals("46000", cfg.plmnNumeric)
        assertEquals("CMCC", cfg.operatorName)
    }

    @Test
    fun environmentIgnoredWhenNotMocking() {
        val json = JSONObject()
            .put("location", JSONObject().put("active", false))
            .put("environment", JSONObject().put("cells", JSONArray(SnapshotCodec.encodeCells(snap.cells))))
        val cfg = RootConfigCodec.parse(json.toString())
        assertFalse(cfg.hasMockCell)
        assertFalse(cfg.useEnvWifi)
    }

    @Test
    fun decodeCacheReusesParsedListWhileRawIsUnchanged() {
        val cache = EnvDecodeCache()
        val raw = SnapshotCodec.encodeWifi(snap.wifi)
        val first = cache.wifi(raw)
        assertSame(first, cache.wifi(String(raw.toCharArray())))
        assertEquals(1, first.size)
        assertTrue(cache.wifi("").isEmpty())
    }

    @Test
    fun lteBandFromEarfcn() {
        assertEquals(1, HookObjects.lteBand(100))
        assertEquals(3, HookObjects.lteBand(1850))
        assertEquals(8, HookObjects.lteBand(3590))
        assertEquals(39, HookObjects.lteBand(38400))
        assertEquals(40, HookObjects.lteBand(38950))
        assertEquals(41, HookObjects.lteBand(40936))
    }
}

package com.loclab.freelocation

import com.loclab.freelocation.sensor.DeviceCarryPose
import com.loclab.freelocation.xposed.RootConfigCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootConfigCodecTest {

    @Test
    fun parsesFullConfig() {
        val cfg = RootConfigCodec.parse(
            """
            {"location":{"active":true,"lat":30.25,"lng":120.15,"alt":12.5,"speed":3.0,"bearing":90},
             "accuracy":2.0,
             "wifi":{"active":true,"ssid":"Cafe","bssid":"aa:bb:cc:dd:ee:ff","frequency":5180,"level":-48},
             "mockGpsSignal":true,"mockSim":true,"cellsMockEnabled":true,
             "cell":{"mcc":460,"mnc":0,"mncStr":"00","iso":"cn","op":"CMCC","tac":1234,"ci":5678,"pci":101,
                     "earfcn":1850,"band":3,"rsrp":-85,"rsrq":-9,"ta":3,"neighbors":""},
             "stepsActive":true,"mockSteps":4321,"mockAccel":true,"accelPose":"pocket","hideVpn":true,
             "targetedPackages":[" com.example.maps ","",  "com.example.chat"]}
            """.trimIndent()
        )
        assertTrue(cfg.locActive)
        assertEquals(30.25, cfg.lat, 1e-9)
        assertEquals(120.15, cfg.lng, 1e-9)
        assertEquals(2.0f, cfg.accuracy)
        assertEquals("Cafe", cfg.wifiSsid)
        assertEquals(5180, cfg.wifiFreq)
        assertTrue(cfg.hasMockCell)
        assertEquals("46000", cfg.plmnNumeric)
        assertEquals(4321L, cfg.mockSteps)
        assertTrue(cfg.mockAccel)
        assertTrue(cfg.hideVpn)
        assertEquals(DeviceCarryPose.POCKET_VERTICAL.ordinal, cfg.accelPose)
        assertEquals(setOf("com.example.maps", "com.example.chat"), cfg.targetedPackages)
    }

    @Test
    fun missingSectionsFallBackToDefaults() {
        val cfg = RootConfigCodec.parse("{}")
        assertFalse(cfg.locActive)
        assertFalse(cfg.wifiActive)
        assertFalse(cfg.hasMockCell)
        assertEquals(1.2f, cfg.accuracy)
        assertEquals(2437, cfg.wifiFreq)
        assertEquals(-55, cfg.wifiLevel)
        assertTrue(cfg.targetedPackages.isEmpty())
        assertFalse(cfg.mockAccel)
        assertFalse(cfg.hideVpn)
        assertEquals(DeviceCarryPose.HANDHELD_PORTRAIT.ordinal, cfg.accelPose)
    }
}

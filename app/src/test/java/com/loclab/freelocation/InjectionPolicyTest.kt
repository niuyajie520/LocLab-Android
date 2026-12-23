package com.loclab.freelocation

import com.loclab.freelocation.engine.LsposedScope
import com.loclab.freelocation.xposed.InjectionPolicy
import com.loclab.freelocation.xposed.LocationHooks
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InjectionPolicyTest {

    @Test
    fun appsReportedToCrashGetNoInProcessHooks() {
        assertFalse(InjectionPolicy.allowsInProcessHooks("com.icbc.elife"))
        assertFalse(InjectionPolicy.allowsInProcessHooks("com.icbc"))
        assertFalse(InjectionPolicy.allowsInProcessHooks("com.ccb.longjiLife"))
        assertFalse(InjectionPolicy.allowsInProcessHooks("com.spdbccc.app"))
    }

    @Test
    fun otherAppsKeepInProcessHooks() {
        assertTrue(InjectionPolicy.allowsInProcessHooks("com.autonavi.minimap"))
        assertTrue(InjectionPolicy.allowsInProcessHooks("com.baidu.BaiduMap"))
    }

    @Test
    fun onlyListsCrashingAppsThatAreInScope() {
        assertEquals(
            listOf("com.icbc.elife"),
            InjectionPolicy.shouldUntick(setOf("system", "com.icbc.elife", "com.autonavi.minimap"))
        )
        assertTrue(InjectionPolicy.shouldUntick(null).isEmpty())
    }

    @Test
    fun detectsSystemScopeUsingBothLspDbAndManifestNames() {
        assertTrue(LsposedScope.containsSystemScope(setOf("system")))
        assertTrue(LsposedScope.containsSystemScope(setOf("android")))
        assertFalse(LsposedScope.containsSystemScope(setOf("com.autonavi.minimap")))
        assertFalse(LsposedScope.containsSystemScope(emptySet()))
        assertFalse(LsposedScope.containsSystemScope(null))
    }

    @Test
    fun stripsSystemAndSelfFromHookedApps() {
        val raw = setOf("system", "android", "com.android.phone", "com.loclab.freelocation", "com.spdbccc.app")
        assertEquals(
            setOf("com.spdbccc.app"),
            LsposedScope.hookedAppsFromScope(raw, "com.loclab.freelocation")
        )
        assertEquals(
            emptySet<String>(),
            LsposedScope.hookedAppsFromScope(setOf("system", "com.android.phone"), "com.loclab.freelocation")
        )
        assertEquals(
            null,
            LsposedScope.hookedAppsFromScope(null, "com.loclab.freelocation")
        )
    }

    @Test
    fun satelliteCountStaysInRealisticRange() {
        for (t in listOf(0L, 19_999L, 20_000L, 123_456_789L, 1_797_984_000_000L)) {
            val sats = LocationHooks.computeSatelliteCount(t)
            assertTrue("expected 9..16, got $sats", sats in 9..16)
        }
    }

    @Test
    fun coreProcessesNeverGetAppHooks() {
        for (p in listOf("android", "system", "system_server", "com.android.phone")) {
            assertTrue(p, InjectionPolicy.isCoreProcess(p))
        }
        assertFalse(InjectionPolicy.isCoreProcess("com.autonavi.minimap"))
        assertFalse(InjectionPolicy.isCoreProcess(null))
    }
}

package com.loclab.freelocation

import com.loclab.freelocation.xposed.InjectionPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InjectionPolicyTest {

    @Test
    fun appsReportedToCrashGetNoInProcessHooks() {
        assertFalse(InjectionPolicy.allowsInProcessHooks("com.icbc.elife"))
        assertFalse(InjectionPolicy.allowsInProcessHooks("com.ccb.longjiLife"))
    }

    @Test
    fun otherAppsKeepInProcessHooks() {
        assertTrue(InjectionPolicy.allowsInProcessHooks("com.spdbccc.app"))
        assertTrue(InjectionPolicy.allowsInProcessHooks("com.autonavi.minimap"))
    }

    @Test
    fun onlyListsCrashingAppsThatAreInScope() {
        assertEquals(
            listOf("com.icbc.elife"),
            InjectionPolicy.shouldUntick(setOf("system", "com.icbc.elife", "com.autonavi.minimap"))
        )
        assertTrue(InjectionPolicy.shouldUntick(null).isEmpty())
    }
}

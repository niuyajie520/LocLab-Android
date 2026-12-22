package com.loclab.freelocation

import com.loclab.freelocation.util.Barometer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class BarometerTest {

    @Test
    fun isaMatchesStandardAtmosphereTable() {
        // ISA（位势高度）：0 m 1013.25、1000 m 898.75、2000 m 794.95、5000 m 540.20 hPa；
        // 查表常见的 540.48 是几何高度 5000 m（约等于位势 4996 m），两者差约 4 m，对模拟无影响

        assertEquals(1013.25, Barometer.isaPressureHpa(0.0), 0.01)
        assertEquals(898.75, Barometer.isaPressureHpa(1000.0), 0.1)
        assertEquals(794.95, Barometer.isaPressureHpa(2000.0), 0.1)
        assertEquals(540.20, Barometer.isaPressureHpa(5000.0), 0.05)
    }

    @Test
    fun inverseFormulaRoundTripsAltitude() {
        listOf(0.0, 8.0, 120.0, 1500.0, 3600.0).forEach { h ->
            val back = Barometer.altitudeFromPressure(Barometer.isaPressureHpa(h))
            assertEquals(h, back, 1.0)
        }
    }

    @Test
    fun pressureFallsAboutOneHpaPerEightMetresNearSeaLevel() {
        val drop = Barometer.isaPressureHpa(0.0) - Barometer.isaPressureHpa(8.0)
        assertEquals(0.96, drop, 0.05)
    }

    @Test
    fun driftIsSlowSmallAndDeterministic() {
        var max = 0.0
        var maxStep = 0.0
        var prev = Barometer.driftHpa(0L)
        for (s in 1..7200) {
            val d = Barometer.driftHpa(s * 1000L)
            max = maxOf(max, abs(d))
            maxStep = maxOf(maxStep, abs(d - prev))
            prev = d
        }
        assertTrue("amplitude $max", max <= 0.45)
        assertTrue("per-second change $maxStep", maxStep < 0.005)
        assertEquals(Barometer.driftHpa(123_456L), Barometer.driftHpa(123_456L), 0.0)
    }

    @Test
    fun simulatedReadingStaysWithinDriftOfIsa() {
        val t = 1_766_300_000_000L
        val v = Barometer.simulatedHpa(45.0, t).toDouble()
        assertEquals(Barometer.isaPressureHpa(45.0), v, 0.46)
    }
}

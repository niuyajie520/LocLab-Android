package com.loclab.freelocation

import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.util.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.random.Random

class GeoMathRealismTest {

    @Test
    fun altitudeInterpolatesLinearly() {
        val pts = listOf(
            RoutePoint(0.0, 0.0, altitude = 10.0),
            RoutePoint(0.0, 0.001, altitude = 50.0)
        )
        val total = GeoMath.totalDistanceMeters(pts)
        val p0 = GeoMath.interpolateAlongRoute(pts, 0.0)
        val pMid = GeoMath.interpolateAlongRoute(pts, total * 0.5)
        val pEnd = GeoMath.interpolateAlongRoute(pts, total + 5.0)
        assertEquals(10.0, p0.point.altitude, 1e-4)
        assertEquals(30.0, pMid.point.altitude, 1e-2)
        assertEquals(50.0, pEnd.point.altitude, 1e-4)
    }

    @Test
    fun turnAngleAndCornerDeceleration() {
        val straight = listOf(
            RoutePoint(0.0, 0.0),
            RoutePoint(0.001, 0.0),
            RoutePoint(0.002, 0.0)
        )
        val corner = listOf(
            RoutePoint(0.0, 0.0),
            RoutePoint(0.001, 0.0),
            RoutePoint(0.001, 0.001)
        )
        val straightTotal = GeoMath.totalDistanceMeters(straight)
        val straightMid = GeoMath.interpolateAlongRoute(straight, straightTotal * 0.5 - 5.0)
        assertEquals(0f, straightMid.turnAngleDeg, 1.0f)

        val cornerTotal = GeoMath.totalDistanceMeters(corner)
        val nearCorner = GeoMath.interpolateAlongRoute(corner, cornerTotal * 0.5 - 5.0)
        assertEquals(90f, nearCorner.turnAngleDeg, 2.0f)

        val vStraight = GeoMath.effectiveSpeedMps(10f, 0f, 0.0)
        val vCorner = GeoMath.effectiveSpeedMps(10f, nearCorner.turnAngleDeg, 0.0)
        assertTrue(vCorner < vStraight)
        assertTrue(vCorner >= 0.4f)
        assertTrue(GeoMath.effectiveSpeedMps(0.1f, 120f, 0.0) >= 0.4f)
    }

    @Test
    fun correlatedDriftIsBoundedAndSmooth() {
        val lat = 31.2304
        val maxRadius = 5.0
        val drift = GeoMath.CorrelatedDrift()
        val rng = Random(42)
        val cosLat = cos(Math.toRadians(lat))

        var prevX = 0.0
        var prevY = 0.0
        var sumStepDelta = 0.0
        var sumRadius = 0.0
        val n = 200
        for (i in 0 until n) {
            val (dLat, dLng) = drift.nextOffsetLatLng(lat, maxRadius, rng)
            val y = dLat * 111_320.0
            val x = dLng * 111_320.0 * cosLat
            val r = hypot(x, y)
            assertTrue("Drift exceeded radius: $r", r <= maxRadius + 1e-6)
            if (i > 0) sumStepDelta += hypot(x - prevX, y - prevY)
            sumRadius += r
            prevX = x
            prevY = y
        }
        val meanStep = sumStepDelta / (n - 1)
        val meanRadius = sumRadius / n
        assertTrue("Expected smooth correlated steps: meanStep=$meanStep meanRadius=$meanRadius", meanStep < meanRadius)
        assertTrue(abs(meanRadius) > 0.1)
    }
}

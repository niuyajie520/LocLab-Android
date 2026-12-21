package com.loclab.freelocation

import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.util.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteDurationTest {

    @Test
    fun straightLineWeightedLengthEqualsDistance() {
        val pts = listOf(RoutePoint(25.0, 113.0), RoutePoint(25.01, 113.0), RoutePoint(25.02, 113.0))
        val d = GeoMath.totalDistanceMeters(pts)
        assertEquals(d, GeoMath.cornerWeightedLength(pts), 0.01)
    }

    @Test
    fun zigzagWeightedLengthExceedsDistance() {
        val pts = zigzag(20)
        val d = GeoMath.totalDistanceMeters(pts)
        assertTrue(GeoMath.cornerWeightedLength(pts) > d * 1.05)
    }

    /** 按 MockLocationService 的 tick 逻辑模拟跑完全程，验证 K / v 能预测用时。 */
    @Test
    fun weightedLengthPredictsSimulatedTime() {
        val pts = zigzag(40)
        val k = GeoMath.cornerWeightedLength(pts)
        val speed = 4.2f
        val dt = 0.2
        var traveled = 0.0
        var phase = 0.0
        var t = 0.0
        val total = GeoMath.totalDistanceMeters(pts)
        while (traveled < total) {
            val angle = GeoMath.interpolateAlongRoute(pts, traveled).turnAngleDeg
            phase += dt * 0.45
            traveled += GeoMath.effectiveSpeedMps(speed, angle, phase) * dt
            t += dt
        }
        val predicted = k / speed
        assertEquals(predicted, t, predicted * 0.03)
    }

    private fun zigzag(n: Int): List<RoutePoint> {
        val out = ArrayList<RoutePoint>()
        var lat = 25.0
        var lng = 113.0
        for (i in 0 until n) {
            out.add(RoutePoint(lat, lng))
            lat += 0.0008
            lng += if (i % 2 == 0) 0.0006 else -0.0006
        }
        return out
    }
}

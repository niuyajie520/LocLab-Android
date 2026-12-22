package com.loclab.freelocation

import com.loclab.freelocation.util.GeoMath
import com.loclab.freelocation.util.RouteThinner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteThinnerTest {

    // 纬度 30° 附近，经度每 1e-5 约 0.96 m
    private fun walk(thinner: RouteThinner, steps: Int, metresPerStep: Double, startMs: Long = 0L, acc: Float = 5f) {
        val dLng = metresPerStep / 96_000.0
        for (i in 0 until steps) thinner.offer(30.25, 120.15 + i * dLng, 10.0, acc, startMs + i * 1000L)
    }

    @Test
    fun keepsAPointRoughlyEveryMinDistance() {
        val t = RouteThinner(minDistanceM = 10.0)
        walk(t, 101, 1.4) // 1 Hz 步行 140 m
        val pts = t.finish()
        assertTrue("kept ${pts.size}", pts.size in 12..16)
        for (i in 1 until pts.size - 1) {
            val d = GeoMath.distanceMeters(pts[i - 1].latitude, pts[i - 1].longitude, pts[i].latitude, pts[i].longitude)
            assertTrue("gap $d", d >= 10.0)
        }
        assertEquals(140.0, t.distanceM, 3.0)
    }

    @Test
    fun finishAddsTheRealEndPoint() {
        val t = RouteThinner(minDistanceM = 10.0)
        walk(t, 16, 1.0) // 15 m：保留 0 m、10 m，终点 15 m 由 finish 补上
        val pts = t.finish()
        assertEquals(3, pts.size)
        assertEquals(120.15 + 15 / 96_000.0, pts.last().longitude, 1e-9)
    }

    @Test
    fun dropsInaccurateFixesAndGpsJumps() {
        val t = RouteThinner(minDistanceM = 5.0, maxAccuracyM = 30f)
        assertTrue(t.offer(30.25, 120.15, 0.0, 5f, 0L))
        assertFalse(t.offer(30.25, 120.1502, 0.0, 80f, 1000L)) // 精度差
        assertFalse(t.offer(30.30, 120.15, 0.0, 5f, 2000L)) // 2 秒跳 5.5 km
        assertFalse(t.offer(0.0, 0.0, 0.0, 5f, 3000L)) // 空坐标
        assertTrue(t.offer(30.25, 120.1501, 0.0, 5f, 4000L))
        assertEquals(2, t.points.size)
    }

    @Test
    fun averageSpeedFromKeptPoints() {
        val t = RouteThinner(minDistanceM = 10.0)
        walk(t, 61, 5.0) // 5 m/s 骑行 300 m
        t.finish()
        assertEquals(5.0, t.averageSpeedMps().toDouble(), 0.3)
    }
}

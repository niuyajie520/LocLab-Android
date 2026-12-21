package com.loclab.freelocation

import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.util.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GeoMathTest {

    @Test
    fun distanceAndBearingNorth() {
        val dist = GeoMath.distanceMeters(0.0, 0.0, 1.0, 0.0)
        assertEquals(111_194.9, dist, 50.0)
        val brng = GeoMath.bearingDegrees(0.0, 0.0, 1.0, 0.0)
        assertEquals(0f, brng, 0.5f)
    }

    @Test
    fun movePointRoundTripDistance() {
        val moved = GeoMath.movePoint(31.2304, 121.4737, 90.0, 100.0)
        val dist = GeoMath.distanceMeters(31.2304, 121.4737, moved.latitude, moved.longitude)
        assertEquals(100.0, dist, 0.5)
        assertTrue(moved.longitude > 121.4737)
    }

    @Test
    fun multiWaypointRouteInterpolation() {
        val pts = listOf(
            RoutePoint(0.0, 0.0),
            RoutePoint(0.0, 0.01),
            RoutePoint(0.01, 0.01)
        )
        val total = GeoMath.totalDistanceMeters(pts)
        val half = GeoMath.interpolateAlongRoute(pts, total * 0.5)
        assertFalse(half.finished)
        assertEquals(0.0, half.point.latitude, 1e-3)
        assertEquals(0.01, half.point.longitude, 1e-3)
    }

    @Test
    fun interpolateAlongRoute() {
        val pts = listOf(RoutePoint(0.0, 0.0), RoutePoint(0.01, 0.0))
        val total = GeoMath.totalDistanceMeters(pts)
        val mid = GeoMath.interpolateAlongRoute(pts, total / 2.0)
        assertFalse(mid.finished)
        assertEquals(0.005, mid.point.latitude, 1e-4)

        val end = GeoMath.interpolateAlongRoute(pts, total + 10.0)
        assertTrue(end.finished)
        assertEquals(0.01, end.point.latitude, 1e-6)
    }
}

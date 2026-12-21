package com.loclab.freelocation

import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.util.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouteStartValidationTest {

    @Test
    fun degenerateRouteDistanceIsUnderFiveMeters() {
        val route = MockRouteItem(
            name = "same point",
            startName = "A",
            startLat = 30.270500,
            startLng = 120.114700,
            endName = "B",
            endLat = 30.270510,
            endLng = 120.114710
        )
        val pts = route.allPoints()
        assertEquals(2, pts.size)
        assertTrue(GeoMath.totalDistanceMeters(pts) < 5.0)
    }

    @Test
    fun validRouteDistanceAndInitialBearing() {
        val pts = listOf(
            RoutePoint(30.270500, 120.114700),
            RoutePoint(30.279500, 120.114700)
        )
        val dist = GeoMath.totalDistanceMeters(pts)
        assertTrue("Expected ~1000m, got $dist", dist in 990.0..1010.0)
        val bearing = GeoMath.bearingDegrees(pts[0].latitude, pts[0].longitude, pts[1].latitude, pts[1].longitude)
        assertTrue("Expected due north (~0°), got $bearing", bearing < 1f || bearing > 359f)
    }
}

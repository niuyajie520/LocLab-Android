package com.loclab.freelocation

import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.engine.EngineResult
import com.loclab.freelocation.engine.MockEngine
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

    @Test
    fun updateLocationImmediateDelegatesByDefaultForHotSwap() {
        var lastLat = 0.0
        var lastLng = 0.0
        var lastBearing = -1f
        val engine = object : MockEngine {
            override val mode: RunMode = RunMode.NOROOT
            override fun isMockLocationAvailable(context: android.content.Context) = true
            override fun startLocationMock(context: android.content.Context, initial: MockLocationItem) = EngineResult.Ok
            override fun updateLocation(item: MockLocationItem, speedMps: Float, bearingDeg: Float): EngineResult {
                lastLat = item.latitude
                lastLng = item.longitude
                lastBearing = bearingDeg
                return EngineResult.Ok
            }
            override fun stopLocationMock() = EngineResult.Ok
            override fun startWifiMock(context: android.content.Context, wifi: MockWifiItem) = EngineResult.Ok
            override fun stopWifiMock(context: android.content.Context) = EngineResult.Ok
            override fun updateTargetedPackages(context: android.content.Context, packages: List<String>) = EngineResult.Ok
        }
        val target = MockLocationItem(name = "hot", latitude = 30.287052, longitude = 120.108350)
        val res = engine.updateLocationImmediate(target, speedMps = 0f, bearingDeg = 42f)
        assertEquals(EngineResult.Ok, res)
        assertEquals(30.287052, lastLat, 1e-6)
        assertEquals(120.108350, lastLng, 1e-6)
        assertEquals(42f, lastBearing, 1e-4f)
    }
}

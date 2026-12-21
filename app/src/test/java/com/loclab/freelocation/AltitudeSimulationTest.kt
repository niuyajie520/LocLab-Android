package com.loclab.freelocation

import com.loclab.freelocation.ai.ChatCommands
import com.loclab.freelocation.ai.RoutePlan
import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.util.AltitudeJitter
import com.loclab.freelocation.util.ElevationHelper
import com.loclab.freelocation.util.FlightProfile
import com.loclab.freelocation.util.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class AltitudeSimulationTest {

    private val sha = RoutePoint(31.1979, 121.3363, altitude = 3.0)    // 上海虹桥
    private val pek = RoutePoint(40.0799, 116.6031, altitude = 35.0)   // 北京首都
    private val khn = RoutePoint(28.8650, 115.9000, altitude = 43.0)   // 南昌昌北

    @Test fun modeCommandsAreBuiltIn() {
        assertEquals("骑行", ChatCommands.parse("/骑行 西湖 到 千岛湖 19h")!!.command.key)
        assertEquals("骑行", ChatCommands.parse("/bike 西湖 到 千岛湖")!!.command.key)
        assertEquals("开车", ChatCommands.parse("/自驾 上海虹桥站 到 外滩")!!.command.key)
        assertEquals("飞行", ChatCommands.parse("/飞行上海 到 北京")!!.command.key)
        assertEquals("飞行", ChatCommands.parse("/fly 上海 到 北京")!!.command.key)
        assertEquals("散步", ChatCommands.parse("/步行 佘山 1 小时")!!.command.key)
        assertTrue(ChatCommands.all.first { it.key == "飞行" }.prompt.contains("mode=fly"))
    }

    @Test fun flightClimbsCruisesAndLands() {
        val r = FlightProfile.build(listOf(sha, pek))
        val pts = r.points
        assertEquals(sha.altitude, pts.first().altitude, 1e-6)
        assertEquals(pek.altitude, pts.last().altitude, 1e-6)
        val cruise = r.legCruiseM.first()
        val max = pts.maxOf { it.altitude }
        assertTrue("应爬到巡航高度附近: $max", max > cruise - 200)
        // 起飞段单调爬升
        val peak = pts.indexOfFirst { it.altitude >= max - 1 }
        for (i in 1..peak) assertTrue(pts[i].altitude >= pts[i - 1].altitude - 1e-6)
        // 地面慢、巡航满速
        assertTrue(pts.first().speedFactor < 0.5f)
        assertEquals(1f, pts[pts.size / 2].speedFactor, 0.02f)
        pts.forEach { assertTrue(it.speedFactor in 0.05f..1f) }
    }

    @Test fun shortLegLevelsOffBelowCruise() {
        val near = RoutePoint(31.33, 121.50, altitude = 5.0) // 约 21 km
        val r = FlightProfile.build(listOf(sha, near), cruiseAltM = 9000.0)
        val max = r.points.maxOf { it.altitude }
        assertTrue("短航段不该爬到 9000: $max", max < 2000)
        assertTrue(max > 200)
    }

    @Test fun stopoverAirportAppearsOnceAndTouchesGround() {
        val r = FlightProfile.build(listOf(sha, khn, pek))
        val atKhn = r.points.filter { GeoMath.distanceMeters(it.latitude, it.longitude, khn.latitude, khn.longitude) < 1.0 }
        assertEquals(1, atKhn.size)
        assertEquals(khn.altitude, atKhn[0].altitude, 1e-6)
        assertEquals(2, r.legCruiseM.size)
    }

    @Test fun elevationSamplingAndInterpolation() {
        val pts = (0..100).map { RoutePoint(28.0 + it * 0.0001, 113.0) } // 每段约 11 m
        val idx = ElevationHelper.sampleIndices(pts, maxSamples = 300, minSpacingM = 90.0)
        assertEquals(0, idx.first()); assertEquals(100, idx.last())
        assertTrue(idx.size in 10..14)
        val filled = ElevationHelper.applyElevations(pts, listOf(0, 100), listOf(100.0, 200.0))
        assertEquals(100.0, filled.first().altitude, 1e-6)
        assertEquals(150.0, filled[50].altitude, 0.5)
        assertEquals(200.0, filled.last().altitude, 1e-6)
    }

    @Test fun smoothKeepsEndpointsAndStatsCountClimb() {
        val s = ElevationHelper.smooth(listOf(10.0, 30.0, 10.0, 50.0))
        assertEquals(10.0, s.first(), 1e-9); assertEquals(50.0, s.last(), 1e-9)
        assertEquals(20.0, s[1], 1e-9)
        val alts = listOf(100.0, 101.0, 150.0, 120.0, 180.0, 90.0)
        val st = ElevationHelper.stats(alts.mapIndexed { i, a -> RoutePoint(28.0 + i * 0.001, 113.0, altitude = a) })!!
        assertEquals(100.0, st.startM, 1e-9); assertEquals(90.0, st.endM, 1e-9)
        assertEquals(90.0, st.minM, 1e-9); assertEquals(180.0, st.maxM, 1e-9)
        assertEquals(110.0, st.climbM, 1.5)
        assertEquals(120.0, st.descentM, 1e-6)
    }

    @Test fun routePlanKeepsAltitudeAndSpeedFactor() {
        val plan = RoutePlan(
            id = "t1", name = "上海 → 北京", startName = "上海", endName = "北京",
            points = listOf(RoutePoint(28.1, 113.2, 65.0, 0.33f), RoutePoint(40.0, 116.6, 9200.0, 1f)),
            argsJson = "{\"mode\":\"fly\"}", distanceKm = 1400.0, roadKm = null, speedKmh = 850.0,
            durationText = "1 小时 40 分", eta = "12:00", source = "flight_profile", note = null,
        )
        val back = RoutePlan.fromJson(plan.toJson())
        assertEquals(65.0, back.points[0].altitude, 0.01)
        assertEquals(0.33f, back.points[0].speedFactor, 0.001f)
        assertEquals(9200.0, back.points[1].altitude, 0.01)
        assertEquals("fly", back.mode)
    }

    @Test fun slowSegmentsWeighMoreInDuration() {
        val a = RoutePoint(28.0, 113.0); val b = RoutePoint(28.01, 113.0)
        val normal = GeoMath.cornerWeightedLength(listOf(a, b))
        val slow = GeoMath.cornerWeightedLength(listOf(a.copy(speedFactor = 0.5f), b.copy(speedFactor = 0.5f)))
        assertEquals(normal * 2, slow, normal * 0.01)
    }

    @Test fun altitudeJitterStaysBounded() {
        val j = AltitudeJitter(maxM = 4.0, random = Random(42))
        var moved = false
        repeat(5000) {
            val v = j.next(1.0)
            assertTrue(v in -4.0..4.0)
            if (kotlin.math.abs(v) > 0.5) moved = true
        }
        assertTrue(moved)
        j.reset(); assertEquals(0.0, j.offsetM, 1e-9)
        assertNotNull(j)
    }
}

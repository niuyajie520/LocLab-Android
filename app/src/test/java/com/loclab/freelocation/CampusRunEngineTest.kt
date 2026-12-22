package com.loclab.freelocation

import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.run.CampusRunEngine
import com.loclab.freelocation.run.CampusRunPlan
import com.loclab.freelocation.run.RunTrack
import com.loclab.freelocation.util.GeoMath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos

class CampusRunEngineTest {

    // 示例坐标：杭州西湖附近，纯虚构的一圈
    private val lat0 = 30.2431
    private val lng0 = 120.1495

    private fun pt(eastM: Double, northM: Double) = RoutePoint(
        lat0 + northM / 111_320.0,
        lng0 + eastM / (111_320.0 * cos(Math.toRadians(lat0)))
    )

    /** 100 × 100 米的方形闭环（首尾相同），一圈 400 米 */
    private val square = listOf(pt(0.0, 0.0), pt(100.0, 0.0), pt(100.0, 100.0), pt(0.0, 100.0), pt(0.0, 0.0))

    /** 300 米直线，折返 */
    private val line = listOf(pt(0.0, 0.0), pt(150.0, 0.0), pt(300.0, 0.0))

    private val t0 = 1_766_300_000_000L

    private fun dist(a: CampusRunEngine.Frame, b: CampusRunEngine.Frame) = GeoMath.distanceMeters(a.lat, a.lng, b.lat, b.lng)

    @Test
    fun trackModeIsDetectedAndLapLengthsAreRight() {
        val loop = RunTrack(square)
        assertEquals(RunTrack.Mode.LOOP, loop.mode)
        assertEquals(400.0, loop.lapLength, 1.0)
        // 首尾差 10 米也算闭环，补上闭合段
        val open = RunTrack(square.dropLast(1) + pt(0.0, 10.0))
        assertEquals(RunTrack.Mode.LOOP, open.mode)
        assertEquals(400.0, open.lapLength, 1.0)

        val back = RunTrack(line)
        assertEquals(RunTrack.Mode.OUT_AND_BACK, back.mode)
        assertEquals(600.0, back.lapLength, 1.0)
        // 折返的后半段反向走回
        val p = back.positionAt(450.0)
        assertEquals(150.0, GeoMath.distanceMeters(lat0, lng0, p.lat, p.lng), 1.0)
        assertEquals(270f, p.bearing, 1f)
        assertEquals(0, p.lap)
        assertEquals(1, back.positionAt(601.0).lap)
        // 手动强制模式
        assertEquals(RunTrack.Mode.OUT_AND_BACK, RunTrack(square, RunTrack.Mode.OUT_AND_BACK).mode)
    }

    @Test
    fun runsToTargetDistanceThenStopsAtTheFinish() {
        val plan = CampusRunPlan(paceSecPerKm = 360, targetMeters = 1200, finishMode = CampusRunPlan.FinishMode.STOP, lateralM = 0.0)
        val e = CampusRunEngine(plan, RunTrack(square), t0, stepsAtStart = 5000L)
        var now = t0
        var prev = e.frame(now)
        var maxJump = 0.0
        while (e.phase != CampusRunEngine.Phase.FINISHED && now < t0 + 3_600_000L) {
            now += 500L
            val f = e.frame(now)
            maxJump = maxOf(maxJump, dist(prev, f))
            assertTrue(f.courseMeters >= prev.courseMeters - 1e-6)
            prev = f
        }
        assertEquals(CampusRunEngine.Phase.FINISHED, e.phase)
        assertEquals(1200.0, prev.courseMeters, 1e-6)
        assertEquals(3, prev.lap)
        assertEquals(0.0, prev.speedMps, 0.0)
        // 1.2 km @ 6'00" ≈ 432 s，起步加速和浮动只差几秒
        val sec = (now - t0) / 1000.0
        assertTrue("took $sec s", sec in 400.0..480.0)
        assertTrue("teleported $maxJump m", maxJump < 2.5)
        // 步数和距离匹配
        val stride = prev.courseMeters / prev.runSteps
        assertTrue("stride $stride", stride in 0.8..1.25)
        assertEquals(5000L + prev.runSteps, prev.totalSteps)
        assertTrue(prev.avgPaceSecPerKm in 330..400)
        // 停下后位置、步数都不再变
        val later = e.frame(now + 60_000L)
        assertEquals(prev.totalSteps, later.totalSteps)
        assertEquals(0.0, dist(prev, later), 1e-6)
        assertFalse(e.motionSpec(true).moving)
    }

    @Test
    fun cooldownWalksFortyMetresAfterTheTarget() {
        val plan = CampusRunPlan(paceSecPerKm = 300, targetKind = CampusRunPlan.TargetKind.LAPS, targetLaps = 2, lateralM = 0.0)
        val e = CampusRunEngine(plan, RunTrack(square), t0, 0L)
        assertEquals(800.0, e.targetMeters, 2.0)
        var now = t0
        var sawCooldown = false
        while (e.phase != CampusRunEngine.Phase.FINISHED && now < t0 + 3_600_000L) {
            now += 400L
            val f = e.frame(now)
            if (e.phase == CampusRunEngine.Phase.COOLDOWN) {
                sawCooldown = true
                assertTrue("cooldown speed ${f.speedMps}", f.speedMps in 1.0..1.6)
            }
        }
        assertTrue(sawCooldown)
        val end = e.frame(now)
        assertEquals(e.targetMeters, end.courseMeters, 1e-6) // 仪表盘里程停在目标
        val p = RunTrack(square).positionAt(e.targetMeters + CampusRunEngine.COOLDOWN_METERS)
        assertEquals(0.0, GeoMath.distanceMeters(p.lat, p.lng, end.lat, end.lng), 0.5)
    }

    @Test
    fun pauseHandsOverToJoystickAndResumeWalksBackWithoutTeleporting() {
        val plan = CampusRunPlan(paceSecPerKm = 360, targetMeters = 2000, lateralM = 1.6)
        val e = CampusRunEngine(plan, RunTrack(square), t0, 100L)
        var now = t0 + 60_000L
        val before = e.frame(now)
        assertTrue(e.pause(now))
        assertFalse(e.pause(now))
        assertEquals(CampusRunEngine.Phase.PAUSED, e.phase)
        assertFalse(e.motionSpec(true).moving)

        // 摇杆把人带到 25 米外（系鞋带 / 去打卡点）
        val away = GeoMath.movePoint(before.lat, before.lng, 45.0, 25.0)
        now += 30_000L
        val paused = e.frame(now, away.latitude, away.longitude)
        assertEquals(before.courseMeters, paused.courseMeters, 1e-6)
        assertEquals(away.latitude, paused.lat, 1e-9)
        assertEquals(0.0, paused.speedMps, 0.0)

        assertTrue(e.resume(now, away.latitude, away.longitude, stepsNow = paused.totalSteps + 30))
        assertEquals(CampusRunEngine.Phase.RETURNING, e.phase)
        var prev = e.frame(now)
        assertEquals(0.0, GeoMath.distanceMeters(prev.lat, prev.lng, away.latitude, away.longitude), 0.01)
        assertEquals(paused.totalSteps + 30, prev.totalSteps)
        var maxJump = 0.0
        var backAtRun = -1L
        while (now < t0 + 400_000L) {
            now += 250L
            val f = e.frame(now)
            maxJump = maxOf(maxJump, dist(prev, f))
            if (e.phase == CampusRunEngine.Phase.RETURNING) assertTrue(f.speedMps <= 1.4 * 1.15)
            if (backAtRun < 0 && e.phase == CampusRunEngine.Phase.RUNNING) backAtRun = now
            prev = f
        }
        assertTrue("never resumed", backAtRun > 0)
        // 25 m @ 1.4 m/s ≈ 18 s + 起步
        assertTrue("return took ${(backAtRun - t0 - 90_000L) / 1000.0}s", backAtRun - (t0 + 90_000L) in 15_000L..26_000L)
        assertTrue("teleported $maxJump m", maxJump < 1.5)
        assertTrue(prev.courseMeters > before.courseMeters + 100)
        assertTrue(prev.totalSteps > paused.totalSteps + 30)
    }

    @Test
    fun appFrameAndHookSpecAgreeOnSteps() {
        val plan = CampusRunPlan(paceSecPerKm = 330, realismLevel = 3, fluctuationPct = 20)
        val e = CampusRunEngine(plan, RunTrack(line), t0, 777L)
        var now = t0
        repeat(400) {
            now += 333L
            val f = e.frame(now)
            val spec = e.motionSpec(true)
            assertEquals(f.totalSteps, spec.wholeStepsAt(now))
            assertEquals(f.speedMps, spec.speedAt(now), 1e-9)
        }
    }

    @Test
    fun lapsDoNotOverlapButStayNearTheTrack() {
        val plan = CampusRunPlan(paceSecPerKm = 360, targetKind = CampusRunPlan.TargetKind.LAPS, targetLaps = 5, lateralM = 1.7)
        val track = RunTrack(square)
        val e = CampusRunEngine(plan, track, t0, 0L)
        val lapStarts = HashMap<Int, CampusRunEngine.Frame>()
        var now = t0
        var maxOff = 0.0
        while (e.phase == CampusRunEngine.Phase.RUNNING) {
            now += 200L
            val f = e.frame(now)
            if (e.phase != CampusRunEngine.Phase.RUNNING) break
            val base = track.positionAt(f.courseMeters)
            maxOff = maxOf(maxOff, GeoMath.distanceMeters(base.lat, base.lng, f.lat, f.lng))
            // 每圈 50 米处取一个点
            val inLap = f.courseMeters - f.lap * track.lapLength
            if (inLap in 50.0..51.5 && f.lap !in lapStarts) lapStarts[f.lap] = f
        }
        assertTrue("offset $maxOff", maxOff <= 1.7 + 0.05)
        assertTrue(maxOff > 0.4)
        val pts = lapStarts.values.toList()
        assertTrue(pts.size >= 4)
        var distinct = 0
        for (i in pts.indices) for (j in i + 1 until pts.size) if (dist(pts[i], pts[j]) > 0.15) distinct++
        assertTrue("laps overlap: $distinct", distinct >= pts.size * (pts.size - 1) / 2 - 1)
    }

    @Test
    fun planJsonRoundTripsAndPaceParsing() {
        val plan = CampusRunPlan(
            routeId = 9, paceSecPerKm = 285, targetKind = CampusRunPlan.TargetKind.LAPS, targetLaps = 6,
            trackMode = CampusRunPlan.TrackMode.OUT_AND_BACK, finishMode = CampusRunPlan.FinishMode.STOP,
            lateralM = 1.5, realismLevel = 1, fluctuationPct = 18, autoCadence = false, fixedCadenceSpm = 176,
            pose = "flat", syncSensors = false, useGaitTemplate = false, envSnapshotIds = listOf(3, 8), restartPackage = "com.example.run"
        )
        assertEquals(plan, CampusRunPlan.fromJsonString(plan.toJson().toString()))
        assertEquals(CampusRunPlan(), CampusRunPlan.fromJsonString("{}"))
        assertEquals(CampusRunPlan(), CampusRunPlan.fromJsonString("not json"))
        assertEquals(CampusRunPlan.MAX_LATERAL_M, CampusRunPlan.fromJsonString("{\"lateralM\": 99}").lateralM, 0.0)

        assertEquals(390, CampusRunPlan.parsePace("6'30\""))
        assertEquals(390, CampusRunPlan.parsePace("6:30"))
        assertEquals(390, CampusRunPlan.parsePace("6.5"))
        assertEquals(300, CampusRunPlan.parsePace("5'"))
        assertNull(CampusRunPlan.parsePace("6'75"))
        assertNull(CampusRunPlan.parsePace("1:00"))
        assertEquals("4'30\"", CampusRunPlan.formatPace(270))
        assertEquals(270, CampusRunPlan.speedToPace(CampusRunPlan.paceToSpeed(270)))
        assertEquals(2.778, CampusRunPlan.paceToSpeed(360), 0.001)
        assertTrue(abs(CampusRunPlan(paceSecPerKm = 360).speedMps * 3.6 - 10.0) < 0.01)
    }
}

package com.loclab.freelocation

import com.loclab.freelocation.run.LateralDeviation
import com.loclab.freelocation.run.MotionRealism
import com.loclab.freelocation.run.RunMotionSpec
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class MotionRealismTest {

    private val seed = 1_766_300_000_000L

    @Test
    fun independentSessionsWithSameSeedAgreeExactly() {
        // 模拟两个进程：各自 new 一个 Session，不共享任何状态
        val a = MotionRealism.Session(seed, MotionRealism.Level.HIGH, 25, MotionRealism.DEFAULT_RAMP_SEC)
        val b = MotionRealism.Session(seed, MotionRealism.Level.HIGH, 25, MotionRealism.DEFAULT_RAMP_SEC)
        var t = 0.0
        while (t < 1800.0) {
            assertEquals(a.distance(2.8, t), b.distance(2.8, t), 0.0)
            assertEquals(a.steps(165.0, t), b.steps(165.0, t), 0.0)
            assertEquals(a.speed(2.8, t), b.speed(2.8, t), 0.0)
            t += 0.733
        }
        val other = MotionRealism.Session(seed + 1, MotionRealism.Level.HIGH, 25, MotionRealism.DEFAULT_RAMP_SEC)
        assertTrue(abs(other.distance(2.8, 600.0) - a.distance(2.8, 600.0)) > 0.01)
    }

    @Test
    fun distanceAndStepsAreIntegralsOfSpeedAndCadence() {
        val s = MotionRealism.Session(seed, MotionRealism.Level.MEDIUM, 20, MotionRealism.DEFAULT_RAMP_SEC)
        val dt = 0.01
        var dist = 0.0
        var steps = 0.0
        var t = 0.0
        while (t < 300.0) {
            dist += s.speed(3.0, t + dt / 2) * dt
            steps += s.cadence(170.0, t + dt / 2) / 60.0 * dt
            t += dt
        }
        assertEquals(s.distance(3.0, 300.0), dist, 0.05)
        assertEquals(s.steps(170.0, 300.0), steps, 0.05)
        // 步数和距离匹配：平均步幅 = 距离 / 步数，在 3 m/s、170 SPM 下约 1.06 m
        val stride = s.distance(3.0, 300.0) / s.steps(170.0, 300.0)
        assertEquals(3.0 * 60 / 170, stride, 0.05)
    }

    @Test
    fun startRampNeverRunsBackwardsForAnySeed() {
        for (k in 0 until 200) {
            val s = MotionRealism.Session(seed + k * 7919L, MotionRealism.Level.HIGH, MotionRealism.MAX_SPEED_FLUCTUATION_PCT, MotionRealism.DEFAULT_RAMP_SEC)
            assertEquals(0.0, s.distance(3.0, 0.0), 1e-9)
            assertEquals(0.0, s.speed(3.0, 0.0), 1e-9)
            assertEquals(0.0, s.steps(170.0, 0.0), 1e-9)
            var prevD = 0.0
            var prevS = 0.0
            var t = 0.05
            while (t < 120.0) {
                val d = s.distance(3.0, t)
                val st = s.steps(170.0, t)
                assertTrue("seed $k t=$t distance went back", d >= prevD - 1e-9)
                assertTrue("seed $k t=$t steps went back", st >= prevS - 1e-9)
                prevD = d
                prevS = st
                t += 0.05
            }
        }
    }

    @Test
    fun speedFluctuationIsBoundedAndKilometreSplitsDiffer() {
        val pct = 10
        val s = MotionRealism.Session(seed, MotionRealism.Level.MEDIUM, pct, MotionRealism.DEFAULT_RAMP_SEC)
        var t = 30.0
        while (t < 3600.0) {
            val v = s.speed(2.8, t)
            assertTrue("speed $v at $t", v in 2.8 * (1 - pct / 100.0) - 0.01..2.8 * (1 + pct / 100.0) + 0.01)
            t += 1.3
        }
        // 每公里用时：二分求距离达到 k 公里的时刻
        fun timeAt(m: Double): Double {
            var lo = 0.0
            var hi = 10_000.0
            repeat(60) { val mid = (lo + hi) / 2; if (s.distance(2.8, mid) >= m) hi = mid else lo = mid }
            return hi
        }
        val splits = (1..5).map { timeAt(it * 1000.0) - timeAt((it - 1) * 1000.0) }
        val nominal = 1000.0 / 2.8
        splits.forEach { assertTrue("split $it", abs(it - nominal) < nominal * 0.12 + 3.0) }
        assertTrue("splits all identical: $splits", splits.maxOrNull()!! - splits.minOrNull()!! > 1.0)

        // 关闭浮动且关闭真实度：退化为匀速
        val flat = MotionRealism.Session(seed, MotionRealism.Level.OFF, 0, 0.0)
        assertEquals(2.8 * 100, flat.distance(2.8, 100.0), 1e-9)
        assertEquals(170.0 / 60 * 100, flat.steps(170.0, 100.0), 1e-9)
    }

    @Test
    fun cadenceCarriesFortyPercentOfSpeedChange() {
        val s = MotionRealism.Session(seed, MotionRealism.Level.OFF, 30, 0.0)
        var t = 0.0
        while (t < 1200.0) {
            val dv = s.speed(3.0, t) / 3.0 - 1
            val dc = s.cadence(170.0, t) / 170.0 - 1
            assertEquals(MotionRealism.CADENCE_SHARE_OF_SPEED * dv, dc, 1e-9)
            t += 2.1
        }
    }

    @Test
    fun autoCadenceCoversWalkToSprintWithinRange() {
        val walk = MotionRealism.autoCadenceSpm(1.4)
        val campus = MotionRealism.autoCadenceSpm(1000.0 / 360)
        val test = MotionRealism.autoCadenceSpm(1000.0 / 270)
        assertTrue("walk $walk", walk in 100.0..125.0)
        assertTrue("campus $campus", campus in 150.0..170.0)
        assertTrue("test $test", test in 165.0..185.0)
        assertTrue(test > campus && campus > walk)
        assertTrue(MotionRealism.autoCadenceSpm(0.0) >= MotionRealism.MIN_CADENCE_SPM)
        assertEquals(MotionRealism.MAX_CADENCE_SPM.toDouble(), MotionRealism.autoCadenceSpm(12.0), 1e-9)
    }

    @Test
    fun specRoundTripsAndGivesSameStepsAsTheSession() {
        val spec = RunMotionSpec(
            active = true, moving = true, segStartMs = seed, baseSpeed = 2.9, baseCadenceSpm = 166.0,
            level = 3, fluctuationPct = 15, rampSec = 3.0, stepsBase = 1234.5, pose = 1, template = "", sensors = true
        )
        val back = RunMotionSpec.fromJson(JSONObject(spec.toJson().toString()))
        assertEquals(spec, back)
        val now = seed + 95_432L
        val expect = 1234.5 + MotionRealism.Session(seed, MotionRealism.Level.HIGH, 15, 3.0).steps(166.0, 95.432)
        assertEquals(expect, back.stepsAt(now), 1e-9)
        assertEquals(1234.5, back.copy(moving = false).stepsAt(now), 0.0)
        assertEquals(RunMotionSpec.INACTIVE, RunMotionSpec.fromJson(JSONObject().put("active", false)))
    }

    @Test
    fun lateralDeviationIsBoundedAndSmooth() {
        val dev = LateralDeviation(seed, 1.7)
        var prev = dev.offsetAt(0.0)
        var maxAbs = 0.0
        var d = 0.0
        while (d < 5000.0) {
            val o = dev.offsetAt(d)
            maxAbs = maxOf(maxAbs, abs(o))
            assertTrue("jump at $d", abs(o - prev) < 0.2)
            prev = o
            d += 1.0
        }
        assertTrue(maxAbs <= 1.7 + 1e-9)
        assertTrue("barely moves: $maxAbs", maxAbs > 0.5)
        assertEquals(0.0, LateralDeviation(seed, 0.0).offsetAt(123.0), 0.0)
    }
}

/*
 * Pause / walk-back-to-pause-point behaviour adapted from LocationSpoofer 3.0.1
 * (core-data/motion/MotionController.kt), Copyright (C) 2026 SuseOAA. GPL-3.0-or-later; see NOTICE.
 */
package com.loclab.freelocation.run

import com.loclab.freelocation.util.GeoMath

/**
 * 一次校园跑的状态机，纯 JVM、时间由调用方传入，便于单测。
 *
 * 跑步中位置 = 轨迹上「段偏移 + [MotionRealism] 解析距离」处，再加横向偏移；
 * 暂停后摇杆接管（位置由调用方传入），继续时先按步行速度直线走回暂停点，再从暂停时的里程续跑。
 * 到达目标后按设定缓行一小段再停，或直接停在终点。
 */
class CampusRunEngine(
    val plan: CampusRunPlan,
    val track: RunTrack,
    val startMs: Long,
    stepsAtStart: Long,
    private val poseOrdinal: Int = 0,
    private val templateEncoded: String = ""
) {
    enum class Phase { RUNNING, PAUSED, RETURNING, COOLDOWN, FINISHED }

    data class Frame(
        val phase: Phase,
        val lat: Double,
        val lng: Double,
        val alt: Double,
        val bearing: Float,
        val speedMps: Double,
        val cadenceSpm: Double,
        /** 沿轨迹已跑里程（不含走回暂停点的路） */
        val courseMeters: Double,
        val targetMeters: Double,
        val lap: Int,
        val lapFraction: Double,
        /** 本次跑步累计步数 */
        val runSteps: Long,
        /** 今日模拟步数的绝对值（含本次之前的） */
        val totalSteps: Long,
        val elapsedMs: Long,
        /** 只算跑步段的时间，平均配速用它 */
        val runningMs: Long,
        val avgPaceSecPerKm: Int,
        val remainingSec: Int
    )

    private enum class SegKind { RUN, RETURN, COOLDOWN, HOLD }

    private class Segment(
        val kind: SegKind,
        val startMs: Long,
        val courseOffset: Double,
        val baseSpeed: Double,
        val cadence: Double,
        val stepsBase: Double,
        val rampSec: Double,
        val fromLat: Double = 0.0,
        val fromLng: Double = 0.0,
        val lineLength: Double = 0.0
    )

    val targetMeters: Double = plan.targetMetersFor(track.lapLength)
    private val deviation = LateralDeviation(startMs, plan.lateralM)
    private val stepsStart = stepsAtStart.toDouble()
    private var seg = Segment(SegKind.RUN, startMs, 0.0, plan.speedMps, plan.baseCadenceSpm, stepsStart, MotionRealism.DEFAULT_RAMP_SEC)
    private var runningMsBefore = 0L
    private var pauseCourse = 0.0
    private var pauseLat = 0.0
    private var pauseLng = 0.0
    private var holdLat = 0.0
    private var holdLng = 0.0
    private var holdAlt = 0.0
    private var holdBearing = 0f
    private var holdCourse = 0.0
    private var finished = false

    var phase: Phase = Phase.RUNNING
        private set

    private fun session(s: Segment) = MotionRealism.session(s.startMs, plan.realismLevel, plan.fluctuationPct, s.rampSec)

    private fun t(s: Segment, now: Long) = (now - s.startMs).coerceAtLeast(0L) / 1000.0

    private fun stepsIn(s: Segment, now: Long): Double =
        if (s.kind == SegKind.HOLD || s.cadence <= 0.0) s.stepsBase
        else s.stepsBase + session(s).steps(s.cadence, t(s, now))

    private fun courseIn(s: Segment, now: Long): Double = when (s.kind) {
        SegKind.RUN, SegKind.COOLDOWN -> s.courseOffset + session(s).distance(s.baseSpeed, t(s, now))
        SegKind.RETURN, SegKind.HOLD -> s.courseOffset
    }

    /** 推进到 [now]，返回这一刻的位置和统计。[manualLat]/[manualLng]：暂停时摇杆给的当前位置。 */
    fun frame(now: Long, manualLat: Double? = null, manualLng: Double? = null): Frame {
        // 跨过段终点时切段，再按新段算；一次 tick 最多切两次（跑 → 缓行 → 停）
        repeat(2) { advanceSegmentIfDone(now) }
        val s = seg
        val f = when (s.kind) {
            SegKind.RUN, SegKind.COOLDOWN -> {
                val course = courseIn(s, now)
                val pos = track.positionAt(course, deviation.offsetAt(course))
                val sess = session(s)
                Frame(
                    phase, pos.lat, pos.lng, pos.alt, pos.bearing,
                    sess.speed(s.baseSpeed, t(s, now)), sess.cadence(s.cadence, t(s, now)),
                    course.coerceAtMost(if (s.kind == SegKind.RUN) targetMeters else Double.MAX_VALUE),
                    targetMeters, pos.lap, pos.lapFraction,
                    0L, 0L, now - startMs, runningMs(now), 0, 0
                )
            }
            SegKind.RETURN -> {
                val sess = session(s)
                val walked = sess.distance(s.baseSpeed, t(s, now)).coerceIn(0.0, s.lineLength)
                val frac = if (s.lineLength > 0) walked / s.lineLength else 1.0
                val lat = s.fromLat + (pauseLat - s.fromLat) * frac
                val lng = s.fromLng + (pauseLng - s.fromLng) * frac
                val bearing = GeoMath.bearingDegrees(s.fromLat, s.fromLng, pauseLat, pauseLng)
                val pos = track.positionAt(pauseCourse)
                Frame(
                    phase, lat, lng, pos.alt, bearing,
                    sess.speed(s.baseSpeed, t(s, now)), sess.cadence(s.cadence, t(s, now)),
                    pauseCourse, targetMeters, pos.lap, pos.lapFraction,
                    0L, 0L, now - startMs, runningMs(now), 0, 0
                )
            }
            SegKind.HOLD -> {
                val lat = if (phase == Phase.PAUSED) manualLat ?: holdLat else holdLat
                val lng = if (phase == Phase.PAUSED) manualLng ?: holdLng else holdLng
                val pos = track.positionAt(holdCourse)
                Frame(
                    phase, lat, lng, holdAlt, holdBearing, 0.0, 0.0,
                    holdCourse.coerceAtMost(targetMeters), targetMeters, pos.lap, pos.lapFraction,
                    0L, 0L, now - startMs, runningMs(now), 0, 0
                )
            }
        }
        val steps = stepsIn(s, now)
        val course = f.courseMeters
        val running = f.runningMs
        val avgPace = if (course >= 10.0 && running > 0) ((running / 1000.0) / (course / 1000.0)).toInt() else 0
        val remaining = if (finished) 0 else ((targetMeters - course).coerceAtLeast(0.0) / plan.speedMps).toInt()
        val out = f.copy(
            runSteps = (steps - stepsStart).toLong().coerceAtLeast(0L),
            totalSteps = steps.toLong(),
            avgPaceSecPerKm = avgPace,
            remainingSec = remaining
        )
        return out
    }

    private fun runningMs(now: Long): Long =
        runningMsBefore + if (seg.kind == SegKind.RUN) (now - seg.startMs).coerceAtLeast(0L) else 0L

    /** 找出本段在 [now] 前是否已到终点，到了就从终点那一刻切到下一段 */
    private fun advanceSegmentIfDone(now: Long) {
        val s = seg
        when (s.kind) {
            SegKind.RUN -> {
                if (courseIn(s, now) < targetMeters) return
                val hitMs = crossingTime(s, now, targetMeters)
                runningMsBefore += hitMs - s.startMs
                val steps = stepsIn(s, hitMs)
                if (plan.finishMode == CampusRunPlan.FinishMode.COOLDOWN) {
                    phase = Phase.COOLDOWN
                    seg = Segment(SegKind.COOLDOWN, hitMs, targetMeters, COOLDOWN_SPEED_MPS, MotionRealism.autoCadenceSpm(COOLDOWN_SPEED_MPS), steps, 0.0)
                } else {
                    finishAt(targetMeters, hitMs, steps)
                }
            }
            SegKind.COOLDOWN -> {
                val end = s.courseOffset + COOLDOWN_METERS
                if (courseIn(s, now) < end) return
                val hitMs = crossingTime(s, now, end)
                finishAt(end, hitMs, stepsIn(s, hitMs))
            }
            SegKind.RETURN -> {
                val walked = session(s).distance(s.baseSpeed, t(s, now))
                if (walked < s.lineLength) return
                // 走回暂停点的确切时刻：在 [start, now] 里二分
                var lo = s.startMs
                var hi = now
                while (hi - lo > 5) {
                    val mid = (lo + hi) / 2
                    if (session(s).distance(s.baseSpeed, t(s, mid)) >= s.lineLength) hi = mid else lo = mid
                }
                startRunSegment(hi, pauseCourse, stepsIn(s, hi))
            }
            SegKind.HOLD -> Unit
        }
    }

    private fun crossingTime(s: Segment, now: Long, distance: Double): Long {
        var lo = s.startMs
        var hi = now
        while (hi - lo > 5) {
            val mid = (lo + hi) / 2
            if (courseIn(s, mid) >= distance) hi = mid else lo = mid
        }
        return hi
    }

    private fun finishAt(course: Double, atMs: Long, steps: Double) {
        val pos = track.positionAt(course, deviation.offsetAt(course))
        holdLat = pos.lat
        holdLng = pos.lng
        holdAlt = pos.alt
        holdBearing = pos.bearing
        holdCourse = course
        finished = true
        phase = Phase.FINISHED
        seg = Segment(SegKind.HOLD, atMs, course, 0.0, 0.0, steps, 0.0)
    }

    private fun startRunSegment(atMs: Long, course: Double, steps: Double) {
        phase = Phase.RUNNING
        seg = Segment(SegKind.RUN, atMs, course, plan.speedMps, plan.baseCadenceSpm, steps, MotionRealism.DEFAULT_RAMP_SEC)
    }

    /** 暂停：停在当前位置，之后由摇杆接管。只在跑步中有效。 */
    fun pause(now: Long): Boolean {
        if (phase != Phase.RUNNING) return false
        val f = frame(now)
        if (phase != Phase.RUNNING) return false
        runningMsBefore += (now - seg.startMs).coerceAtLeast(0L)
        pauseCourse = f.courseMeters
        pauseLat = f.lat
        pauseLng = f.lng
        holdLat = f.lat
        holdLng = f.lng
        holdAlt = f.alt
        holdBearing = f.bearing
        holdCourse = pauseCourse
        phase = Phase.PAUSED
        seg = Segment(SegKind.HOLD, now, pauseCourse, 0.0, 0.0, stepsIn(seg, now), 0.0)
        return true
    }

    /** 暂停期间摇杆走的步数（今日模拟步数的绝对值）记进当前段，计步器读数跟着涨 */
    fun syncPausedSteps(stepsNow: Long) {
        val s = seg
        if (phase != Phase.PAUSED || stepsNow.toDouble() <= s.stepsBase) return
        seg = Segment(SegKind.HOLD, s.startMs, s.courseOffset, 0.0, 0.0, stepsNow.toDouble(), 0.0)
    }

    /**
     * 继续：当前位置（[curLat], [curLng]）离暂停点超过 1 米就先走回去。
     * [stepsNow] 是此刻今日模拟步数的绝对值（暂停时摇杆走的步数也算进去）。
     */
    fun resume(now: Long, curLat: Double, curLng: Double, stepsNow: Long): Boolean {
        if (phase != Phase.PAUSED) return false
        val steps = maxOf(stepsNow.toDouble(), seg.stepsBase)
        val gap = GeoMath.distanceMeters(curLat, curLng, pauseLat, pauseLng)
        if (gap < 1.0) {
            startRunSegment(now, pauseCourse, steps)
        } else {
            phase = Phase.RETURNING
            seg = Segment(
                SegKind.RETURN, now, pauseCourse, RETURN_SPEED_MPS, MotionRealism.autoCadenceSpm(RETURN_SPEED_MPS),
                steps, MotionRealism.DEFAULT_RAMP_SEC, curLat, curLng, gap
            )
        }
        return true
    }

    /** 当前段写给 Hook 的参数 */
    fun motionSpec(sensors: Boolean): RunMotionSpec {
        val s = seg
        val moving = s.kind != SegKind.HOLD
        return RunMotionSpec(
            active = true,
            moving = moving,
            segStartMs = s.startMs,
            baseSpeed = s.baseSpeed,
            baseCadenceSpm = s.cadence,
            level = plan.realismLevel,
            fluctuationPct = plan.fluctuationPct,
            rampSec = s.rampSec,
            stepsBase = s.stepsBase,
            pose = poseOrdinal,
            template = templateEncoded,
            sensors = sensors
        )
    }

    companion object {
        const val RETURN_SPEED_MPS = 1.4
        const val COOLDOWN_SPEED_MPS = 1.3
        const val COOLDOWN_METERS = 40.0
    }
}

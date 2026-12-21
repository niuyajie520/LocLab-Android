package com.loclab.freelocation.util

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Generates human-like movement dynamics along a route so GPS playback feels natural instead of
 * moving like a constant-speed robot:
 * - Smooth start acceleration and arrival deceleration
 * - Organic multi-harmonic pace rhythm
 * - Occasional realistic pauses at sharp turns / crosswalks / intersections
 * - Smooth shortest-arc bearing interpolation (no instant 90° snaps)
 * - Speed-gated pedometer step accumulation (0 steps while paused or driving)
 */
class HumanMotionModel(
    private val enablePauses: Boolean = true,
    private val random: Random = Random.Default
) {
    data class MotionStep(
        val advanceMeters: Double,
        val displaySpeedMps: Float,
        val smoothedBearingDeg: Float,
        val stepCountDelta: Long,
        val isMicroPaused: Boolean
    )

    private var speedPhaseRad: Double = 0.0
    private var pauseRemainingSec: Double = 0.0
    private var distSinceLastPauseMeters: Double = 0.0
    private var lastStopTurnBucket: Int = -1
    private var currentBearingDeg: Float? = null
    private var pendingStepRemainder: Double = 0.0

    fun reset(initialBearingDeg: Float? = null) {
        speedPhaseRad = 0.0
        pauseRemainingSec = 0.0
        distSinceLastPauseMeters = 0.0
        lastStopTurnBucket = -1
        currentBearingDeg = initialBearingDeg
        pendingStepRemainder = 0.0
    }

    fun nextStep(
        dtSec: Double,
        distanceAlongMeters: Double,
        totalMeters: Double,
        baseSpeedMps: Float,
        turnAngleDeg: Float,
        targetBearingDeg: Float
    ): MotionStep {
        val dt = dtSec.coerceIn(0.05, 5.0)
        val base = baseSpeedMps.coerceAtLeast(0.3f)

        val maxTurnRate = if (base <= 4.5f) 45f else 65f
        val smoothedBearing = smoothBearing(currentBearingDeg, targetBearingDeg, dt, maxTurnRate)
        currentBearingDeg = smoothedBearing

        // Handle active natural micro-pause (traffic light / crosswalk / brief stop)
        if (pauseRemainingSec > 0.0) {
            pauseRemainingSec = (pauseRemainingSec - dt).coerceAtLeast(0.0)
            return MotionStep(
                advanceMeters = 0.0,
                displaySpeedMps = 0f,
                smoothedBearingDeg = smoothedBearing,
                stepCountDelta = 0L,
                isMicroPaused = true
            )
        }

        // Trigger occasional brief stop at sharp intersections on realistic urban routes
        if (enablePauses && totalMeters >= 150.0 && base <= 18f &&
            turnAngleDeg >= 55f && distSinceLastPauseMeters >= 140.0
        ) {
            val bucket = (distanceAlongMeters / 40.0).toInt()
            if (bucket != lastStopTurnBucket) {
                lastStopTurnBucket = bucket
                if (random.nextDouble() < 0.35) {
                    pauseRemainingSec = if (base <= 6.0f) {
                        random.nextDouble(4.0, 12.0)
                    } else {
                        random.nextDouble(5.0, 15.0)
                    }
                    distSinceLastPauseMeters = 0.0
                    return MotionStep(
                        advanceMeters = 0.0,
                        displaySpeedMps = 0f,
                        smoothedBearingDeg = smoothedBearing,
                        stepCountDelta = 0L,
                        isMicroPaused = true
                    )
                }
            }
        }

        // Smooth start acceleration (first 25 m) and arrival deceleration (final 20 m)
        val startWindow = minOf(25.0, (totalMeters * 0.15).coerceAtLeast(1.0))
        val endWindow = minOf(20.0, (totalMeters * 0.15).coerceAtLeast(1.0))
        val startFactor = if (totalMeters > 10.0 && distanceAlongMeters < startWindow) {
            0.25 + 0.75 * (distanceAlongMeters / startWindow).coerceIn(0.0, 1.0)
        } else {
            1.0
        }
        val remaining = (totalMeters - distanceAlongMeters).coerceAtLeast(0.0)
        val endFactor = if (totalMeters > 10.0 && remaining < endWindow) {
            0.35 + 0.65 * (remaining / endWindow).coerceIn(0.0, 1.0)
        } else {
            1.0
        }
        val rampFactor = minOf(startFactor, endFactor)

        // Multi-harmonic organic pace drift
        speedPhaseRad += dt * 0.42
        val driftFactor = (1.0 + 0.09 * sin(speedPhaseRad) + 0.05 * cos(speedPhaseRad * 2.17) + 0.03 * sin(speedPhaseRad * 0.37))
            .coerceIn(0.55, 1.25)

        val turnFactor = when {
            turnAngleDeg <= 20f -> 1.0
            turnAngleDeg >= 100f -> 0.45
            else -> 1.0 - ((turnAngleDeg - 20f) / 80f) * 0.55
        }

        val actualSpeed = (base * rampFactor * driftFactor * turnFactor).toFloat().coerceAtLeast(0.25f)
        val advance = actualSpeed * dt
        distSinceLastPauseMeters += advance

        val steps = accumulateSteps(advance, actualSpeed)
        return MotionStep(
            advanceMeters = advance,
            displaySpeedMps = actualSpeed,
            smoothedBearingDeg = smoothedBearing,
            stepCountDelta = steps,
            isMicroPaused = false
        )
    }

    private fun accumulateSteps(distMeters: Double, actualSpeedMps: Float): Long {
        if (actualSpeedMps < 0.25f || actualSpeedMps > 4.5f) return 0L
        // Speed-adaptive stride length: ~0.66 m slow walk -> ~0.85 m brisk walk / jog
        val frac = ((actualSpeedMps - 0.8f) / 2.4f).coerceIn(0f, 1f)
        val strideMeters = 0.66 + 0.19 * frac
        pendingStepRemainder += distMeters / strideMeters
        val whole = pendingStepRemainder.toLong()
        if (whole > 0) pendingStepRemainder -= whole
        return whole
    }

    companion object {
        fun smoothBearing(
            currentDeg: Float?,
            targetDeg: Float,
            dtSec: Double,
            maxDegPerSec: Float = 45f
        ): Float {
            val normTarget = ((targetDeg % 360f) + 360f) % 360f
            if (currentDeg == null) return normTarget
            val normCur = ((currentDeg % 360f) + 360f) % 360f
            var diff = normTarget - normCur
            if (diff > 180f) diff -= 360f
            if (diff < -180f) diff += 360f
            val maxStep = (maxDegPerSec * dtSec).toFloat().coerceAtLeast(1f)
            if (abs(diff) <= maxStep) return normTarget
            val next = normCur + if (diff > 0f) maxStep else -maxStep
            return ((next % 360f) + 360f) % 360f
        }
    }
}

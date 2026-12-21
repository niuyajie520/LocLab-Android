package com.loclab.freelocation

import com.loclab.freelocation.util.HumanMotionModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class HumanMotionModelTest {

    @Test
    fun smoothStartAccelerationAndZeroStepsWhileDriving() {
        val walk = HumanMotionModel(enablePauses = false)
        walk.reset(0f)
        val first = walk.nextStep(dtSec = 0.5, distanceAlongMeters = 0.0, totalMeters = 500.0, baseSpeedMps = 1.4f, turnAngleDeg = 0f, targetBearingDeg = 0f)
        assertTrue("Expected gentle start speed < 0.7 m/s, got ${first.displaySpeedMps}", first.displaySpeedMps < 0.7f)
        val mid = walk.nextStep(dtSec = 0.5, distanceAlongMeters = 100.0, totalMeters = 500.0, baseSpeedMps = 1.4f, turnAngleDeg = 0f, targetBearingDeg = 0f)
        assertTrue("Expected cruise speed > start speed", mid.displaySpeedMps > first.displaySpeedMps)

        val drive = HumanMotionModel(enablePauses = false)
        drive.reset(90f)
        var totalDriveSteps = 0L
        repeat(10) {
            totalDriveSteps += drive.nextStep(
                dtSec = 1.0,
                distanceAlongMeters = 200.0 + it * 15.0,
                totalMeters = 2000.0,
                baseSpeedMps = 15.0f,
                turnAngleDeg = 0f,
                targetBearingDeg = 90f
            ).stepCountDelta
        }
        assertEquals("Driving should accumulate 0 pedometer steps", 0L, totalDriveSteps)
    }

    @Test
    fun sharpTurnTriggersMicroPauseWithZeroSpeedAndSteps() {
        // Seed chosen deterministically; first advance > 140m so the cooldown gate is satisfied.
        val model = HumanMotionModel(enablePauses = true, random = Random(1))
        model.reset(0f)
        var dist = 0.0
        var sawPause = false
        for (i in 0 until 200) {
            val turn = if (dist >= 150.0 && i % 10 == 0) 75f else 0f
            val step = model.nextStep(
                dtSec = 1.0,
                distanceAlongMeters = dist,
                totalMeters = 2000.0,
                baseSpeedMps = 1.5f,
                turnAngleDeg = turn,
                targetBearingDeg = turn
            )
            dist += step.advanceMeters
            if (step.isMicroPaused) {
                assertEquals(0.0, step.advanceMeters, 1e-6)
                assertEquals(0f, step.displaySpeedMps, 1e-6f)
                assertEquals(0L, step.stepCountDelta)
                sawPause = true
                break
            }
        }
        assertTrue("Expected at least one natural sharp-turn pause", sawPause)
    }

    @Test
    fun smoothBearingWrapsAcrossNorth() {
        val next = HumanMotionModel.smoothBearing(currentDeg = 350f, targetDeg = 10f, dtSec = 0.2, maxDegPerSec = 45f)
        // 45 * 0.2 = 9 deg step from 350 -> 359 deg (not backwards through south!)
        assertEquals(359f, next, 0.1f)
    }
}

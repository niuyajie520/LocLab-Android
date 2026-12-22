package com.loclab.freelocation

import com.loclab.freelocation.run.GaitWaveform
import com.loclab.freelocation.run.PoseGravityAligner
import com.loclab.freelocation.sensor.DeviceCarryPose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class PoseGravityAlignerTest {

    @Test
    fun tracksGravityAndExpiresWhenStale() {
        val aligner = PoseGravityAligner(staleAfterMs = 1_000L, lpfAlpha = 1.0f)
        assertFalse(aligner.hasFreshPose(100L))

        aligner.observeGravity(0f, -9.8f, 0f, nowMs = 100L)
        assertTrue(aligner.hasFreshPose(500L))

        val g = FloatArray(3)
        aligner.currentGravityUnit(g, nowMs = 500L)
        assertEquals(0f, g[0], 1e-4f)
        assertEquals(-1f, g[1], 1e-4f)
        assertEquals(0f, g[2], 1e-4f)

        // Past staleAfterMs reverts to default +Z unit vector
        assertFalse(aligner.hasFreshPose(1_200L))
        aligner.currentGravityUnit(g, nowMs = 1_200L)
        assertEquals(0f, g[0], 1e-4f)
        assertEquals(0f, g[1], 1e-4f)
        assertEquals(1f, g[2], 1e-4f)
    }

    @Test
    fun quaternionObservationAlignsGravityVector() {
        val aligner = PoseGravityAligner(staleAfterMs = 5_000L, lpfAlpha = 1.0f)
        // 90° rotation about X axis: q = (sin(45°), 0, 0, cos(45°))
        val s = sqrt(0.5f)
        aligner.observeQuaternion(s, 0f, 0f, s, nowMs = 1_000L)

        val g = FloatArray(3)
        aligner.currentGravityUnit(g, nowMs = 1_000L)
        assertEquals(0f, g[0], 1e-4f)
        assertEquals(1f, g[1], 1e-4f)
        assertEquals(0f, g[2], 1e-4f)

        val out = FloatArray(3)
        aligner.rotateGaitIntoDeviceFrame(out, latAccel = 0f, fwdAccel = 0f, vertAccel = 2.0f, includeGravity = true, nowMs = 1_000L)
        assertEquals(0f, out[0], 1e-3f)
        assertEquals(PoseGravityAligner.GRAVITY + 2.0f, out[1], 1e-3f)
        assertEquals(0f, out[2], 1e-3f)
    }

    @Test
    fun addDynamicIntoReturnsFalseWithoutFreshPose() {
        val aligner = PoseGravityAligner(staleAfterMs = 1_000L, lpfAlpha = 1.0f)
        val out = floatArrayOf(1f, 2f, 3f)
        assertFalse(aligner.addDynamicInto(out, 1f, 2f, 3f, nowMs = 100L))
        assertEquals(1f, out[0], 1e-5f)
        assertEquals(2f, out[1], 1e-5f)
        assertEquals(3f, out[2], 1e-5f)
    }

    @Test
    fun gaitWaveformProjectsAlongObservedSidewaysGravityAndStaysZeroMean() {
        val aligner = PoseGravityAligner(staleAfterMs = 10_000L, lpfAlpha = 1.0f)
        // Phone held sideways along +X
        aligner.observeAccel(9.81f, 0f, 0f, nowMs = 1_000L)

        val samples = 256
        var sumX = 0.0
        var sumY = 0.0
        var sumZ = 0.0
        var energyX = 0.0
        var energyY = 0.0
        var energyZ = 0.0
        val v = FloatArray(3)
        for (i in 0 until samples) {
            v[0] = 0f; v[1] = 0f; v[2] = 0f
            val stepsFloat = (i.toDouble() / samples) * 2.0 // full L+R stride
            GaitWaveform.addInto(
                values = v,
                stepsFloat = stepsFloat,
                speedMps = 3.2,
                strength = 1.0,
                template = null,
                pose = DeviceCarryPose.FLAT_TABLE,
                noise = 0.0,
                noiseKey = 0L,
                poseAligner = aligner,
                nowMs = 1_000L
            )
            sumX += v[0]; sumY += v[1]; sumZ += v[2]
            energyX += v[0] * v[0]
            energyY += v[1] * v[1]
            energyZ += v[2] * v[2]
        }

        // Dominant energy must align with the observed gravity axis (+X), not flat +Z
        assertTrue("Expected X energy ($energyX) > Y ($energyY)", energyX > energyY)
        assertTrue("Expected X energy ($energyX) > Z ($energyZ)", energyX > energyZ)

        // Zero-mean over a full L+R stride
        assertTrue("Expected |meanX| < 0.05, got ${abs(sumX / samples)}", abs(sumX / samples) < 0.05)
        assertTrue("Expected |meanY| < 0.05, got ${abs(sumY / samples)}", abs(sumY / samples) < 0.05)
        assertTrue("Expected |meanZ| < 0.05, got ${abs(sumZ / samples)}", abs(sumZ / samples) < 0.05)
    }
}

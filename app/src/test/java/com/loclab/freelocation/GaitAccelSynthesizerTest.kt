package com.loclab.freelocation

import android.hardware.Sensor
import com.loclab.freelocation.sensor.DeviceCarryPose
import com.loclab.freelocation.sensor.GaitAccelSynthesizer
import com.loclab.freelocation.xposed.AccelerometerHooks
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

class GaitAccelSynthesizerTest {

    @Test
    fun stationaryMagnitudeMatchesGravityForAllPoses() {
        DeviceCarryPose.values().forEach { pose ->
            val s = GaitAccelSynthesizer.sample(speedMps = 0f, timestampMs = 1000L, includeGravity = true, pose = pose)
            val mag = sqrt(s.ax * s.ax + s.ay * s.ay + s.az * s.az)
            assertEquals("Pose $pose magnitude mismatch", GaitAccelSynthesizer.GRAVITY, mag, 0.1f)
        }
        assertTrue(GaitAccelSynthesizer.sample(0f, 1000L, true, DeviceCarryPose.FLAT_TABLE).az > 9.5f)
        assertTrue(GaitAccelSynthesizer.sample(0f, 1000L, true, DeviceCarryPose.POCKET_VERTICAL).ay < -9.5f)
    }

    @Test
    fun cadenceAndPeakAmplitudeScaleFromWalkToRun() {
        assertEquals(0f, GaitAccelSynthesizer.stepCadenceHz(0.1f), 0.001f)
        assertEquals(0f, GaitAccelSynthesizer.stepCadenceHz(Float.NaN), 0.001f)
        val walkHz = GaitAccelSynthesizer.stepCadenceHz(1.4f)
        val runHz = GaitAccelSynthesizer.stepCadenceHz(4.0f)
        assertTrue("walk cadence $walkHz", walkHz in 1.4f..2.2f)
        assertTrue(runHz > walkHz)

        val walkPeak = (0..1000 step 10).maxOf { t -> abs(GaitAccelSynthesizer.sample(1.4f, t.toLong(), includeGravity = false).ay) }
        val runPeak = (0..1000 step 10).maxOf { t -> abs(GaitAccelSynthesizer.sample(4.0f, t.toLong(), includeGravity = false).ay) }
        assertTrue("run $runPeak vs walk $walkPeak", runPeak > walkPeak * 1.8f)
    }

    @Test
    fun linearAccelerationExcludesGravityAndReusesBuffer() {
        val buf = FloatArray(3)
        GaitAccelSynthesizer.sampleInto(buf, speedMps = 0f, timestampMs = 500L, includeGravity = false)
        buf.forEach { assertTrue(abs(it) < 0.05f) }
    }

    @Test
    fun hookIsAdditiveAndLeavesStillPhoneAndOtherSensorsAlone() {
        // 真实读数：手机斜放，任意朝向
        val real = floatArrayOf(3.1f, 4.2f, 8.0f)

        val still = real.copyOf()
        assertFalse(AccelerometerHooks.applyToSensorEvent(Sensor.TYPE_ACCELEROMETER, still, 0.2f, 1234L, DeviceCarryPose.HANDHELD_PORTRAIT))
        assertArrayEquals(real, still, 0f)

        val gyro = real.copyOf()
        assertFalse(AccelerometerHooks.applyToSensorEvent(Sensor.TYPE_GYROSCOPE, gyro, 1.4f, 1234L, DeviceCarryPose.HANDHELD_PORTRAIT))
        assertArrayEquals(real, gyro, 0f)

        // 走路时：均值仍是真实读数（朝向不被锁定），但有明显起伏
        val sum = FloatArray(3)
        var maxDev = 0f
        val n = 2000
        for (i in 0 until n) {
            val v = real.copyOf()
            assertTrue(AccelerometerHooks.applyToSensorEvent(Sensor.TYPE_ACCELEROMETER, v, 1.4f, i * 5L, DeviceCarryPose.HANDHELD_PORTRAIT))
            for (k in 0..2) sum[k] += v[k]
            maxDev = maxOf(maxDev, abs(v[1] - real[1]))
        }
        for (k in 0..2) assertEquals(real[k], sum[k] / n, 0.15f)
        assertTrue("bounce $maxDev", maxDev > 0.8f)

        val linear = FloatArray(3)
        assertTrue(AccelerometerHooks.applyToSensorEvent(Sensor.TYPE_LINEAR_ACCELERATION, linear, 3.0f, 777L, DeviceCarryPose.POCKET_VERTICAL))
    }

    @Test
    fun poseIdsRoundTrip() {
        DeviceCarryPose.values().forEach {
            assertEquals(it, DeviceCarryPose.fromId(it.id))
            assertEquals(it, DeviceCarryPose.fromOrdinal(it.ordinal))
        }
        assertEquals(DeviceCarryPose.HANDHELD_PORTRAIT, DeviceCarryPose.fromId("bogus"))
        assertEquals(DeviceCarryPose.HANDHELD_PORTRAIT, DeviceCarryPose.fromOrdinal(9))
    }
}

package com.loclab.freelocation

import com.loclab.freelocation.run.GaitTemplate
import com.loclab.freelocation.run.GaitWaveform
import com.loclab.freelocation.run.RawAccelSample
import com.loclab.freelocation.sensor.DeviceCarryPose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs

class GaitTemplateTest {

    /** 模拟揣兜走路的录音：不均匀的 ~60 Hz 采样、真实重力方向、步态 + 噪声 */
    private fun recording(cadenceSpm: Double, seconds: Double, speed: Double = 1.4): List<RawAccelSample> {
        val rnd = Random(42)
        val out = ArrayList<RawAccelSample>()
        var tNs = 1_000_000_000L
        val endNs = tNs + (seconds * 1e9).toLong()
        val buf = FloatArray(3)
        while (tNs < endNs) {
            val tSec = (tNs - 1_000_000_000L) / 1e9
            buf[0] = 0.3f
            buf[1] = -9.6f
            buf[2] = 1.2f
            GaitWaveform.addInto(buf, tSec * cadenceSpm / 60.0, speed, 1.0, null, DeviceCarryPose.POCKET_VERTICAL)
            for (k in 0..2) buf[k] += (rnd.nextGaussian() * 0.15).toFloat()
            out += RawAccelSample(tNs, buf[0], buf[1], buf[2])
            tNs += 14_000_000L + rnd.nextInt(6_000_000)
        }
        return out
    }

    @Test
    fun extractsCadenceAndStridesFromTwentySecondWalk() {
        val res = GaitTemplate.extract(recording(112.0, GaitTemplate.RECORDING_SEC.toDouble()))
        assertTrue("got $res", res is GaitTemplate.Extraction.Success)
        val tpl = (res as GaitTemplate.Extraction.Success).template
        assertEquals(112.0, tpl.cadenceSpm.toDouble(), 5.0)
        assertTrue("strides ${tpl.strideCount}", tpl.strideCount >= GaitTemplate.MIN_STRIDES)
        // 周期均值就是录制时的重力方向
        assertEquals(-9.6f, tpl.meanY, 0.3f)
    }

    @Test
    fun runningRecordingAlsoWorks() {
        val res = GaitTemplate.extract(recording(168.0, 20.0, speed = 3.0))
        val tpl = (res as GaitTemplate.Extraction.Success).template
        assertEquals(168.0, tpl.cadenceSpm.toDouble(), 6.0)
    }

    @Test
    fun encodedTemplateIsAboutOneKilobyteAndRoundTrips() {
        val tpl = (GaitTemplate.extract(recording(110.0, 20.0)) as GaitTemplate.Extraction.Success).template
        val enc = tpl.encode()
        assertTrue("size ${enc.length}", enc.length in 600..1600)
        val back = requireNotNull(GaitTemplate.decode(enc))
        assertEquals(tpl.cadenceSpm, back.cadenceSpm)
        assertEquals(tpl.strideCount, back.strideCount)
        for (i in 0 until GaitTemplate.SAMPLES) {
            assertEquals(tpl.x[i], back.x[i], 0.001f)
            assertEquals(tpl.z[i], back.z[i], 0.001f)
        }
    }

    @Test
    fun rejectsShortFlatAndGarbageInput() {
        assertTrue((GaitTemplate.extract(recording(110.0, 4.0)) as GaitTemplate.Extraction.Failure).reason == GaitTemplate.Reason.TOO_SHORT)
        val rnd = Random(7)
        val still = (0 until 1000).map { RawAccelSample(it * 20_000_000L, 0f, 0f, 9.81f + (rnd.nextGaussian() * 0.02).toFloat()) }
        assertTrue(GaitTemplate.extract(still) is GaitTemplate.Extraction.Failure)
        assertNull(GaitTemplate.decode(null))
        assertNull(GaitTemplate.decode("v1;110;6;1,2"))
        assertNull(GaitTemplate.decode("v9;1;1;" + List(3) { List(64) { "0" }.joinToString(",") }.joinToString(";")))
        assertNull(GaitTemplate.decode("v1;x;6;" + List(3) { List(64) { "0" }.joinToString(",") }.joinToString(";")))
    }

    @Test
    fun playbackAddsOnlyZeroMeanDynamicPart() {
        val tpl = (GaitTemplate.extract(recording(115.0, 20.0)) as GaitTemplate.Extraction.Success).template
        val real = floatArrayOf(0.1f, 0.2f, 9.8f) // 手机平放：回放不应改掉真实重力方向
        val sum = DoubleArray(3)
        var maxDev = 0f
        val n = 6400
        for (i in 0 until n) {
            val v = real.copyOf()
            tpl.addDynamicInto(v, i / n.toDouble() * 100.0, 1f)
            for (k in 0..2) sum[k] += v[k].toDouble()
            maxDev = maxOf(maxDev, abs(v[1] - real[1]))
        }
        for (k in 0..2) assertEquals(real[k].toDouble(), sum[k] / n, 0.02)
        assertTrue("dynamic too small $maxDev", maxDev > 0.5f)
    }
}

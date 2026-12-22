package com.loclab.freelocation

import android.hardware.Sensor
import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.WifiSample
import com.loclab.freelocation.data.store.BackupBundle
import com.loclab.freelocation.data.store.BackupExtras
import com.loclab.freelocation.data.store.BackupJsonCodec
import com.loclab.freelocation.env.ActiveEnvironment
import com.loclab.freelocation.run.CampusRunPlan
import com.loclab.freelocation.run.GaitTemplate
import com.loclab.freelocation.run.RawAccelSample
import com.loclab.freelocation.run.RunMotionSpec
import com.loclab.freelocation.run.RunTrack
import com.loclab.freelocation.run.TrackShapes
import com.loclab.freelocation.sync.BackupMerger
import com.loclab.freelocation.xposed.BridgeConfig
import com.loclab.freelocation.xposed.RootConfigCodec
import com.loclab.freelocation.xposed.RunSensorHooks
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** 校园跑各模块之间的衔接：跑道生成、Hook 侧传感器改写、桥接解析、沿途快照、备份。 */
class CampusRunIntegrationTest {

    private val lat0 = 30.2431
    private val lng0 = 120.1495

    @After
    fun tearDown() {
        ActiveEnvironment.bind(emptyList())
        ActiveEnvironment.set(null)
    }

    @Test
    fun standardTrackIsA400mLoop() {
        for (bearing in listOf(0.0, 37.0, 90.0, 160.0)) {
            val track = RunTrack(TrackShapes.standard400(lat0, lng0, bearing))
            assertEquals(RunTrack.Mode.LOOP, track.mode)
            assertEquals("bearing $bearing", 400.0, track.lapLength, 2.0)
        }
    }

    private fun runSpec(startMs: Long, moving: Boolean = true) = RunMotionSpec(
        active = true,
        moving = moving,
        segStartMs = startMs,
        baseSpeed = 2.8,
        baseCadenceSpm = 165.0,
        level = 2,
        fluctuationPct = 10,
        rampSec = 3.0,
        stepsBase = 1000.0,
        pose = 1,
        sensors = true
    )

    private fun cfg(spec: RunMotionSpec) = BridgeConfig(locActive = true, lat = lat0, lng = lng0, alt = 15.0, run = spec)

    @Test
    fun stepCounterIsRealPlusSharedSteps() {
        val start = 1_700_000_000_000L
        val spec = runSpec(start)
        val c = cfg(spec)
        var last = -1f
        for (sec in 0..600 step 30) {
            val now = start + sec * 1000L
            val v = floatArrayOf(5000f)
            assertTrue(RunSensorHooks.apply(Sensor.TYPE_STEP_COUNTER, v, c, now, now * 1_000_000))
            assertEquals(5000f + spec.wholeStepsAt(now).toFloat(), v[0], 0.01f)
            assertTrue("counter never goes backwards", v[0] >= last)
            last = v[0]
        }
        // 10 分钟 165 步/分左右，加上起步基数 1000
        assertEquals(1000.0 + 165.0 * 10, last - 5000.0, 165.0 * 10 * 0.12)
    }

    @Test
    fun accelOnlyBouncesWhileMoving() {
        val start = 1_700_000_000_000L
        val now = start + 60_000L
        val moving = FloatArray(3) { 0f }.also { it[2] = 9.81f }
        assertTrue(RunSensorHooks.apply(Sensor.TYPE_ACCELEROMETER, moving, cfg(runSpec(start)), now, 42L))
        val dynamic = abs(moving[0]) + abs(moving[1]) + abs(moving[2] - 9.81f)
        assertTrue("moving run should add a gait bounce, got $dynamic", dynamic > 0.05f)

        val paused = FloatArray(3) { 0f }.also { it[2] = 9.81f }
        assertTrue(RunSensorHooks.apply(Sensor.TYPE_ACCELEROMETER, paused, cfg(runSpec(start, moving = false)), now, 42L))
        assertEquals(9.81f, paused[2], 0f)
        assertEquals(0f, paused[0], 0f)
    }

    @Test
    fun pressureFollowsMockAltitudeAndOtherSensorsAreUntouched() {
        val start = 1_700_000_000_000L
        val p = floatArrayOf(900f)
        assertTrue(RunSensorHooks.apply(Sensor.TYPE_PRESSURE, p, cfg(runSpec(start)), start, 0L))
        assertEquals(1011.4f, p[0], 2f) // ISA 在 15 m 约 1011.5 hPa，外加小幅漂移

        val gyro = floatArrayOf(0.1f, 0.2f, 0.3f)
        assertFalse(RunSensorHooks.apply(Sensor.TYPE_GYROSCOPE, gyro, cfg(runSpec(start)), start, 0L))
        assertEquals(0.2f, gyro[1], 0f)

        val idle = floatArrayOf(5000f)
        assertFalse(RunSensorHooks.apply(Sensor.TYPE_STEP_COUNTER, idle, BridgeConfig(locActive = true), start, 0L))
        assertFalse(
            RunSensorHooks.apply(Sensor.TYPE_STEP_COUNTER, idle, cfg(runSpec(start).copy(sensors = false)), start, 0L)
        )
        assertEquals(5000f, idle[0], 0f)
    }

    @Test
    fun rootConfigCarriesTheRunSpec() {
        val spec = runSpec(1_700_000_000_000L).copy(template = "")
        val root = JSONObject()
            .put("location", JSONObject().put("active", true).put("lat", lat0).put("lng", lng0))
            .put("run", spec.toJson())
        val parsed = RootConfigCodec.parse(root.toString())
        assertEquals(spec, parsed.run)
        assertEquals(RunMotionSpec.INACTIVE, RootConfigCodec.parse("{}").run)
    }

    private fun snapAt(id: Long, dNorthM: Double) = EnvironmentSnapshot(
        id = id,
        label = "Point $id",
        latitude = lat0 + dNorthM / 111_320.0,
        longitude = lng0,
        wifi = listOf(WifiSample("Net$id", "aa:bb:cc:dd:ee:%02x".format(id), -50, 2437))
    )

    @Test
    fun boundSnapshotsMatchNearestWithin50m() {
        ActiveEnvironment.bind(listOf(snapAt(1, 0.0), snapAt(2, 120.0), snapAt(3, 240.0)))
        val northOf = { m: Double -> lat0 + m / 111_320.0 }
        assertEquals(1L, ActiveEnvironment.payloadFor(northOf(10.0), lng0)!!.id)
        assertEquals(2L, ActiveEnvironment.payloadFor(northOf(100.0), lng0)!!.id)
        assertEquals(3L, ActiveEnvironment.payloadFor(northOf(250.0), lng0)!!.id)
        // 两个快照之间超过 50 m：没有套用快照时返回 null，有的话退回到它
        assertEquals(null, ActiveEnvironment.payloadFor(northOf(60.0), lng0))
        ActiveEnvironment.set(snapAt(9, 60.0))
        assertEquals(9L, ActiveEnvironment.payloadFor(northOf(60.0), lng0)!!.id)
        assertEquals(1L, ActiveEnvironment.payloadFor(northOf(5.0), lng0)!!.id)
    }

    private fun walkTemplate(): String {
        val rate = 50
        val samples = (0 until 20 * rate).map { i ->
            val t = i / rate.toDouble()
            val ph = 2 * PI * 1.85 * t
            RawAccelSample(
                (t * 1e9).toLong(),
                (0.6 * sin(ph / 2)).toFloat(),
                (0.4 * sin(ph + 1.0)).toFloat(),
                (9.81 + 2.2 * sin(ph)).toFloat()
            )
        }
        val r = GaitTemplate.extract(samples)
        return (r as GaitTemplate.Extraction.Success).template.encode()
    }

    @Test
    fun backupCarriesPortablePlanAndGait() {
        val plan = CampusRunPlan(routeId = 42, paceSecPerKm = 330, envSnapshotIds = listOf(3L, 4L), lateralM = 1.7)
        val gait = walkTemplate()
        val extras = BackupExtras.portable(plan, gait)
        val json = BackupJsonCodec.encode(BackupBundle(extras = extras))
        val back = BackupJsonCodec.decode(json).extras
        val backPlan = CampusRunPlan.fromJsonString(back.campusRunPlan)
        assertEquals(330, backPlan.paceSecPerKm)
        assertEquals(1.7, backPlan.lateralM, 1e-9)
        assertEquals("database ids are not portable", 0L, backPlan.routeId)
        assertTrue(backPlan.envSnapshotIds.isEmpty())
        assertEquals(gait, back.gaitTemplate)
        assertNotNull(GaitTemplate.decode(back.gaitTemplate))
        assertTrue("extras-only file is still a backup", BackupJsonCodec.looksLikeBackup(json))

        // 老备份没有 extras；坏掉的步态模板直接丢弃
        assertTrue(BackupJsonCodec.decode("""{"format":"loclab-backup-v2","locations":[]}""").extras.isEmpty)
        val broken = JSONObject(json)
        broken.getJSONObject("extras").put("gaitTemplate", "v1;garbage")
        assertEquals("", BackupJsonCodec.decode(broken.toString()).extras.gaitTemplate)
    }

    @Test
    fun mergeOnlyFillsMissingSettings() {
        val remote = BackupJsonCodec.encode(
            BackupBundle(extras = BackupExtras.portable(CampusRunPlan(paceSecPerKm = 300), walkTemplate()))
        )
        val empty = BackupMerger.plan(BackupBundle(), remote).toInsert.extras
        assertTrue(empty.campusRunPlan.isNotEmpty())
        assertTrue(empty.gaitTemplate.isNotEmpty())

        val local = BackupBundle(extras = BackupExtras.portable(CampusRunPlan(paceSecPerKm = 420), ""))
        val fill = BackupMerger.plan(local, remote).toInsert.extras
        assertEquals("local plan is kept", "", fill.campusRunPlan)
        assertTrue("missing gait is filled", fill.gaitTemplate.isNotEmpty())
    }
}

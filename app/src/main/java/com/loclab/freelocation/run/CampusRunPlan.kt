package com.loclab.freelocation.run

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

/** 校园跑的一次设定。存为 JSON（偏好 + 备份），字段缺失时用默认值，老备份也能读。 */
data class CampusRunPlan(
    val routeId: Long = 0L,
    /** 配速，秒 / 公里 */
    val paceSecPerKm: Int = 390,
    val targetKind: TargetKind = TargetKind.DISTANCE,
    val targetMeters: Int = 2000,
    val targetLaps: Int = 5,
    val trackMode: TrackMode = TrackMode.AUTO,
    val finishMode: FinishMode = FinishMode.COOLDOWN,
    /** 每圈左右偏移幅度（米） */
    val lateralM: Double = 1.6,
    val realismLevel: Int = MotionRealism.DEFAULT_LEVEL_ID,
    val fluctuationPct: Int = MotionRealism.DEFAULT_SPEED_FLUCTUATION_PCT,
    val autoCadence: Boolean = true,
    val fixedCadenceSpm: Int = 170,
    /** DeviceCarryPose.id */
    val pose: String = "pocket",
    /** 计步器 + 加速度计 + 气压计联动 */
    val syncSensors: Boolean = true,
    val useGaitTemplate: Boolean = true,
    /** 沿途绑定的实采环境快照 id */
    val envSnapshotIds: List<Long> = emptyList(),
    /** 开始时用 root 重启的跑步 App 包名，空 = 不重启 */
    val restartPackage: String = ""
) {
    enum class TargetKind { DISTANCE, LAPS }
    enum class TrackMode { AUTO, LOOP, OUT_AND_BACK }
    enum class FinishMode { COOLDOWN, STOP }

    val speedMps: Double get() = paceToSpeed(paceSecPerKm)

    val baseCadenceSpm: Double
        get() = if (autoCadence) MotionRealism.autoCadenceSpm(speedMps)
        else fixedCadenceSpm.toDouble().coerceIn(MotionRealism.MIN_CADENCE_SPM.toDouble(), MotionRealism.MAX_CADENCE_SPM.toDouble())

    /** 实际目标距离：按圈数时乘以圈长 */
    fun targetMetersFor(lapLength: Double): Double = when (targetKind) {
        TargetKind.DISTANCE -> targetMeters.toDouble().coerceAtLeast(MIN_TARGET_M)
        TargetKind.LAPS -> lapLength * targetLaps.coerceIn(1, MAX_LAPS)
    }

    fun forcedTrackMode(): RunTrack.Mode? = when (trackMode) {
        TrackMode.AUTO -> null
        TrackMode.LOOP -> RunTrack.Mode.LOOP
        TrackMode.OUT_AND_BACK -> RunTrack.Mode.OUT_AND_BACK
    }

    fun toJson(): JSONObject = JSONObject()
        .put("routeId", routeId)
        .put("paceSecPerKm", paceSecPerKm)
        .put("targetKind", targetKind.name)
        .put("targetMeters", targetMeters)
        .put("targetLaps", targetLaps)
        .put("trackMode", trackMode.name)
        .put("finishMode", finishMode.name)
        .put("lateralM", lateralM)
        .put("realismLevel", realismLevel)
        .put("fluctuationPct", fluctuationPct)
        .put("autoCadence", autoCadence)
        .put("fixedCadenceSpm", fixedCadenceSpm)
        .put("pose", pose)
        .put("syncSensors", syncSensors)
        .put("useGaitTemplate", useGaitTemplate)
        .put("envSnapshotIds", JSONArray().also { a -> envSnapshotIds.forEach { a.put(it) } })
        .put("restartPackage", restartPackage)

    /** 夹到合法范围，UI 和导入的数据都走这里 */
    fun sanitized(): CampusRunPlan = copy(
        paceSecPerKm = paceSecPerKm.coerceIn(MIN_PACE_SEC, MAX_PACE_SEC),
        targetMeters = targetMeters.coerceIn(MIN_TARGET_M.toInt(), MAX_TARGET_M),
        targetLaps = targetLaps.coerceIn(1, MAX_LAPS),
        lateralM = lateralM.coerceIn(0.0, MAX_LATERAL_M),
        realismLevel = realismLevel.coerceIn(0, 3),
        fluctuationPct = fluctuationPct.coerceIn(0, MotionRealism.MAX_SPEED_FLUCTUATION_PCT),
        fixedCadenceSpm = fixedCadenceSpm.coerceIn(MotionRealism.MIN_CADENCE_SPM, MotionRealism.MAX_CADENCE_SPM),
        restartPackage = restartPackage.trim()
    )

    companion object {
        const val MIN_PACE_SEC = 240 // 4'00"
        const val MAX_PACE_SEC = 720 // 12'00"
        const val MIN_TARGET_M = 100.0
        const val MAX_TARGET_M = 50_000
        const val MAX_LAPS = 100
        const val MAX_LATERAL_M = 3.0

        fun paceToSpeed(secPerKm: Int): Double = 1000.0 / secPerKm.coerceAtLeast(1)

        fun speedToPace(speedMps: Double): Int =
            if (speedMps <= 0.0) MAX_PACE_SEC else (1000.0 / speedMps).roundToInt()

        /** 390 → 6'30" */
        fun formatPace(secPerKm: Int): String = String.format(Locale.US, "%d'%02d\"", secPerKm / 60, secPerKm % 60)

        /** 接受 6'30"、6'30、6:30、6.5（分钟）；不合法返回 null */
        fun parsePace(text: String): Int? {
            val t = text.trim().replace('’', '\'').replace('′', '\'').replace("\"", "").replace("″", "")
            if (t.isEmpty()) return null
            val parts = t.split('\'', ':')
            val sec = if (parts.size == 2) {
                val m = parts[0].trim().toIntOrNull() ?: return null
                val s = parts[1].trim().ifEmpty { "0" }.toIntOrNull() ?: return null
                if (s !in 0..59) return null
                m * 60 + s
            } else {
                val minutes = t.toDoubleOrNull() ?: return null
                (minutes * 60).roundToInt()
            }
            return sec.takeIf { it in MIN_PACE_SEC..MAX_PACE_SEC }
        }

        fun fromJson(o: JSONObject?): CampusRunPlan {
            if (o == null) return CampusRunPlan()
            val d = CampusRunPlan()
            val ids = o.optJSONArray("envSnapshotIds")
            return CampusRunPlan(
                routeId = o.optLong("routeId", d.routeId),
                paceSecPerKm = o.optInt("paceSecPerKm", d.paceSecPerKm),
                targetKind = enumOr(o.optString("targetKind"), d.targetKind),
                targetMeters = o.optInt("targetMeters", d.targetMeters),
                targetLaps = o.optInt("targetLaps", d.targetLaps),
                trackMode = enumOr(o.optString("trackMode"), d.trackMode),
                finishMode = enumOr(o.optString("finishMode"), d.finishMode),
                lateralM = o.optDouble("lateralM", d.lateralM).takeIf { it.isFinite() } ?: d.lateralM,
                realismLevel = o.optInt("realismLevel", d.realismLevel),
                fluctuationPct = o.optInt("fluctuationPct", d.fluctuationPct),
                autoCadence = o.optBoolean("autoCadence", d.autoCadence),
                fixedCadenceSpm = o.optInt("fixedCadenceSpm", d.fixedCadenceSpm),
                pose = o.optString("pose", d.pose).ifBlank { d.pose },
                syncSensors = o.optBoolean("syncSensors", d.syncSensors),
                useGaitTemplate = o.optBoolean("useGaitTemplate", d.useGaitTemplate),
                envSnapshotIds = if (ids == null) emptyList() else (0 until ids.length()).map { ids.optLong(it) }.filter { it > 0 },
                restartPackage = o.optString("restartPackage", "")
            ).sanitized()
        }

        fun fromJsonString(s: String?): CampusRunPlan =
            if (s.isNullOrBlank()) CampusRunPlan() else runCatching { fromJson(JSONObject(s)) }.getOrDefault(CampusRunPlan())

        private inline fun <reified E : Enum<E>> enumOr(name: String?, fallback: E): E =
            enumValues<E>().firstOrNull { it.name == name } ?: fallback
    }
}

/** 配速预设 */
enum class PacePreset(val paceSecPerKm: Int) {
    WALK(660),
    JOG(420),
    CAMPUS(360),
    FITNESS_TEST(270)
}

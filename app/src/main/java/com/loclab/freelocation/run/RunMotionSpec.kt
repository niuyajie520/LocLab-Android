package com.loclab.freelocation.run

import org.json.JSONObject
import kotlin.math.floor

/**
 * 当前这一段运动的参数，App 写进桥接配置，Hook 进程据此在任意时刻独立算出连续步数和步态相位。
 * 只在段切换（开始、暂停、继续、到达目标）时变化，平时每次写配置内容都一样。
 *
 * [moving] 为 false（暂停、已完成）时步数停在 [stepsBase]，加速度不叠加步态。
 */
data class RunMotionSpec(
    val active: Boolean = false,
    val moving: Boolean = false,
    val segStartMs: Long = 0L,
    val baseSpeed: Double = 0.0,
    val baseCadenceSpm: Double = 0.0,
    val level: Int = MotionRealism.DEFAULT_LEVEL_ID,
    val fluctuationPct: Int = 0,
    val rampSec: Double = 0.0,
    /** 本段开始时的累计步数（今日模拟步数的绝对值） */
    val stepsBase: Double = 0.0,
    /** DeviceCarryPose 序号 */
    val pose: Int = 0,
    /** GaitTemplate.encode()，空 = 用内置波形 */
    val template: String = "",
    /** 计步器 / 加速度计 / 气压计是否联动 */
    val sensors: Boolean = true
) {
    fun session(): MotionRealism.Session =
        MotionRealism.session(segStartMs, level, fluctuationPct, rampSec)

    private fun elapsedSec(nowMs: Long): Double = (nowMs - segStartMs).coerceAtLeast(0L) / 1000.0

    /** 连续累计步数：整数部分是步数，小数部分是这一步的相位 */
    fun stepsAt(nowMs: Long): Double {
        if (!active || !moving || baseCadenceSpm <= 0.0) return stepsBase
        return stepsBase + session().steps(baseCadenceSpm, elapsedSec(nowMs))
    }

    fun speedAt(nowMs: Long): Double =
        if (!active || !moving) 0.0 else session().speed(baseSpeed, elapsedSec(nowMs))

    fun cadenceAt(nowMs: Long): Double =
        if (!active || !moving) 0.0 else session().cadence(baseCadenceSpm, elapsedSec(nowMs))

    /** 整数步数，计步器读数用 */
    fun wholeStepsAt(nowMs: Long): Long = floor(stepsAt(nowMs)).toLong()

    fun toJson(): JSONObject = JSONObject()
        .put("active", active)
        .put("moving", moving)
        .put("segStartMs", segStartMs)
        .put("baseSpeed", baseSpeed)
        .put("baseCadence", baseCadenceSpm)
        .put("level", level)
        .put("fluctPct", fluctuationPct)
        .put("rampSec", rampSec)
        .put("stepsBase", stepsBase)
        .put("pose", pose)
        .put("template", template)
        .put("sensors", sensors)

    companion object {
        val INACTIVE = RunMotionSpec()

        fun fromJson(o: JSONObject?): RunMotionSpec {
            if (o == null || !o.optBoolean("active", false)) return INACTIVE
            return RunMotionSpec(
                active = true,
                moving = o.optBoolean("moving", false),
                segStartMs = o.optLong("segStartMs", 0L),
                baseSpeed = o.optDouble("baseSpeed", 0.0).finiteOr(0.0),
                baseCadenceSpm = o.optDouble("baseCadence", 0.0).finiteOr(0.0),
                level = o.optInt("level", MotionRealism.DEFAULT_LEVEL_ID),
                fluctuationPct = o.optInt("fluctPct", 0),
                rampSec = o.optDouble("rampSec", 0.0).finiteOr(0.0),
                stepsBase = o.optDouble("stepsBase", 0.0).finiteOr(0.0),
                pose = o.optInt("pose", 0),
                template = o.optString("template", ""),
                sensors = o.optBoolean("sensors", true)
            )
        }

        private fun Double.finiteOr(d: Double) = if (isFinite()) this else d
    }
}

/*
 * Built-in walk / run waveforms adapted from LocationSpoofer 3.0.1 (core-geo/utils/MotionRealism.kt),
 * Copyright (C) 2026 SuseOAA. GPL-3.0-or-later; see NOTICE.
 */
package com.loclab.freelocation.run

import com.loclab.freelocation.sensor.DeviceCarryPose
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin

/**
 * 步态加速度的动态分量（不含重力），按连续步数 stepsFloat 对齐相位，**叠加**到真实读数上。
 * 有个人模板时回放模板，否则用内置的步行 / 跑步波形。所有表在类加载时算好，采样零分配。
 */
object GaitWaveform {

    private const val SHAPE_SAMPLES = 256

    private fun bump(p: Double, center: Double, width: Double): Double {
        var d = abs(p - center)
        if (d > 0.5) d = 1 - d
        return exp(-0.5 * (d / width) * (d / width))
    }

    /** 采样成表并去均值：一个步态周期内的平均值必须为 0，叠加后长时间平均才等于真实重力 */
    private inline fun zeroMeanTable(shape: (Double) -> Double): FloatArray {
        val table = DoubleArray(SHAPE_SAMPLES) { shape(it.toDouble() / SHAPE_SAMPLES) }
        val mean = table.average()
        return FloatArray(SHAPE_SAMPLES) { (table[it] - mean).toFloat() }
    }

    // 步行：脚跟着地冲击 → 支撑期回落 → 蹬地第二峰 → 摆动期低谷
    private val WALK_VERTICAL = zeroMeanTable { p ->
        1.0 * bump(p, 0.00, 0.045) - 0.45 * bump(p, 0.13, 0.07) + 0.55 * bump(p, 0.42, 0.09) - 0.65 * bump(p, 0.72, 0.13)
    }
    private val WALK_FORWARD = zeroMeanTable { p ->
        -0.5 * bump(p, 0.03, 0.05) + 0.45 * bump(p, 0.40, 0.09) - 0.15 * bump(p, 0.75, 0.15)
    }

    // 跑步：尖锐的落地冲击 + 支撑期主峰 + 腾空期接近失重
    private val RUN_VERTICAL = zeroMeanTable { p ->
        1.0 * bump(p, 0.00, 0.035) + 0.55 * bump(p, 0.16, 0.09) - 0.85 * bump(p, 0.62, 0.18)
    }
    private val RUN_FORWARD = zeroMeanTable { p ->
        -0.6 * bump(p, 0.02, 0.04) + 0.5 * bump(p, 0.25, 0.08)
    }

    /** 着地瞬间的侧向冲击，左右脚方向相反；去均值后按跨步交替，一个跨步内平均为 0 */
    private val SIDE_IMPACT = zeroMeanTable { p -> bump(p, 0.02, 0.05) }

    private fun lookup(table: FloatArray, phase: Double): Float {
        val pos = (phase - floor(phase)) * table.size
        val i = pos.toInt() % table.size
        val frac = (pos - floor(pos)).toFloat()
        return table[i] * (1 - frac) + table[(i + 1) % table.size] * frac
    }

    /** 竖直方向动态幅度（m/s²）：步行 1.4 m/s 约 3.4，跑步 3 m/s 约 10.5 */
    fun amplitude(speedMps: Double): Double =
        if (speedMps >= MotionRealism.WALK_RUN_SPEED_MPS) 6.0 + 1.5 * speedMps else 2.0 + 1.0 * speedMps

    /**
     * 把 [stepsFloat] 处的步态动态分量加到 [values] 前三个元素上。
     * @param strength 这一步的力度系数（见 [MotionRealism.Session.stepStrength]）
     * @param template 个人模板；为 null 时用内置波形，此时按 [pose] 把上下 / 前后 / 左右分到设备轴上
     * @param noise 白噪声幅度，[noiseKey] 通常是事件时间戳，同一事件在所有进程里噪声一样
     */
    fun addInto(
        values: FloatArray,
        stepsFloat: Double,
        speedMps: Double,
        strength: Double,
        template: GaitTemplate?,
        pose: DeviceCarryPose,
        noise: Double = 0.0,
        noiseKey: Long = 0L,
        poseAligner: PoseGravityAligner? = null,
        nowMs: Long = 0L
    ) {
        if (values.size < 3) return
        if (template != null) {
            template.addDynamicInto(values, stepsFloat / 2.0, strength.toFloat())
        } else {
            val stepIndex = floor(stepsFloat).toLong()
            val phase = stepsFloat - stepIndex
            val running = speedMps >= MotionRealism.WALK_RUN_SPEED_MPS
            val amp = amplitude(speedMps) * strength
            val vert = (amp * lookup(if (running) RUN_VERTICAL else WALK_VERTICAL, phase)).toFloat()
            val fwd = (amp * 0.35 * lookup(if (running) RUN_FORWARD else WALK_FORWARD, phase)).toFloat()
            val side = if ((stepIndex and 1L) == 0L) 1.0 else -1.0
            val lat = (amp * (0.12 * sin(PI * stepsFloat) + 0.1 * side * lookup(SIDE_IMPACT, phase))).toFloat()
            val aligned = poseAligner != null && poseAligner.addDynamicInto(values, lat, fwd, vert, nowMs)
            if (!aligned) when (pose) {
                DeviceCarryPose.HANDHELD_PORTRAIT -> {
                    values[0] += lat
                    values[1] += vert * 0.88f
                    values[2] += fwd * 0.78f + vert * 0.28f
                }
                DeviceCarryPose.POCKET_VERTICAL -> {
                    values[0] += lat * 1.1f
                    values[1] -= vert
                    values[2] += fwd * 0.9f
                }
                DeviceCarryPose.FLAT_TABLE -> {
                    values[0] += lat
                    values[1] += fwd
                    values[2] += vert
                }
            }
        }
        if (noise > 0.0) {
            values[0] += (noise * MotionRealism.hashUnit(noiseKey, 11L)).toFloat()
            values[1] += (noise * MotionRealism.hashUnit(noiseKey, 29L)).toFloat()
            values[2] += (noise * MotionRealism.hashUnit(noiseKey, 53L)).toFloat()
        }
    }
}

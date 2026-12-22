/*
 * Adapted from LocationSpoofer 3.0.1 (core-geo/utils/MotionRealism.kt),
 * Copyright (C) 2026 SuseOAA. GPL-3.0-or-later; see NOTICE.
 */
package com.loclab.freelocation.run

import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin

/**
 * 运动真实度引擎：速度、步频、累计距离、累计步数都是「段起点时间戳」的确定性函数。
 *
 * 主 App 的仪表盘、模拟服务、system_server 和每个被 Hook 的 App 进程各自独立计算，只要拿到同一份
 * [RunMotionSpec]，同一毫秒算出的距离 / 步数就完全一样，不依赖逐帧累加的状态。
 * 纯 JVM，没有 Android 依赖，供单测和 Xposed 共用。
 */
object MotionRealism {

    enum class Level(
        val id: Int,
        /** 步频独立于速度的相对起伏 */
        val cadenceVariation: Double,
        /** 每一步冲击力度的相对差异 */
        val stepAmplitudeVariation: Double,
        /** 加速度计白噪声幅度（m/s²） */
        val sensorNoise: Double
    ) {
        OFF(0, 0.0, 0.0, 0.0),
        LOW(1, 0.015, 0.05, 0.03),
        MEDIUM(2, 0.03, 0.10, 0.06),
        HIGH(3, 0.05, 0.18, 0.10);

        companion object {
            private val ALL = values()
            fun fromId(id: Int): Level = ALL.firstOrNull { it.id == id } ?: MEDIUM
        }
    }

    const val DEFAULT_LEVEL_ID = 2
    const val DEFAULT_SPEED_FLUCTUATION_PCT = 10
    const val MAX_SPEED_FLUCTUATION_PCT = 30
    const val MIN_CADENCE_SPM = 90
    const val MAX_CADENCE_SPM = 200

    /** 速度变化中由步频承担的比例，其余 60% 由步幅承担（步幅 = 速度 / 步频） */
    const val CADENCE_SHARE_OF_SPEED = 0.4

    /** 起步加速的时间常数（秒）：约 3τ 后到达目标配速 */
    const val DEFAULT_RAMP_SEC = 3.0

    /** 走 / 跑分界：低于它用步行波形和步行步频 */
    const val WALK_RUN_SPEED_MPS = 2.0

    private const val SPEED_SALT = 0x5EED5EEDL
    private const val CADENCE_SALT = 0x0CADE0CEL
    const val STEP_SALT = 0x57E9057EL

    /**
     * 若干周期、相位随机的正弦叠加，取值 [-1, 1]。积分有解析解，所以任意时刻的累计量都能直接算出。
     */
    class SmoothNoise(seed: Long, minPeriodSec: Double, maxPeriodSec: Double, components: Int = 4) {
        private val omegas: DoubleArray
        private val phases: DoubleArray
        private val weights: DoubleArray

        init {
            val rnd = Random(seed)
            omegas = DoubleArray(components) {
                2 * PI / (minPeriodSec * (maxPeriodSec / minPeriodSec).pow(rnd.nextDouble()))
            }
            phases = DoubleArray(components) { rnd.nextDouble() * 2 * PI }
            val raw = DoubleArray(components) { 0.5 + rnd.nextDouble() }
            val sum = raw.sum()
            weights = DoubleArray(components) { raw[it] / sum }
        }

        fun value(t: Double): Double {
            var v = 0.0
            for (i in omegas.indices) v += weights[i] * sin(omegas[i] * t + phases[i])
            return v
        }

        /** ∫₀ᵗ value(τ) dτ */
        fun integral(t: Double): Double {
            var v = 0.0
            for (i in omegas.indices) v += weights[i] / omegas[i] * (cos(phases[i]) - cos(omegas[i] * t + phases[i]))
            return v
        }
    }

    /**
     * 一段匀速目标的运动。[rampSec] > 0 时从静止起步：速度按 1 − e^(−t/τ) 爬升，噪声项也减去它在 t=0 的值
     * （同样按 e^(−t/τ) 衰减），保证起步时速度、步频都从 0 开始、累计距离不会倒退。
     */
    class Session(
        val seedMs: Long,
        val level: Level,
        speedFluctuationPct: Int,
        val rampSec: Double = 0.0
    ) {
        val speedFluctuationPct = speedFluctuationPct.coerceIn(0, MAX_SPEED_FLUCTUATION_PCT)
        private val f = this.speedFluctuationPct / 100.0
        private val speedNoise = SmoothNoise(seedMs xor SPEED_SALT, 20.0, 600.0)
        private val cadenceNoise = SmoothNoise(seedMs xor CADENCE_SALT, 3.0, 60.0)
        private val sn0 = speedNoise.value(0.0)
        private val cn0 = cadenceNoise.value(0.0)

        private fun ramp(t: Double): Double = if (rampSec <= 0.0) 1.0 else 1.0 - exp(-t / rampSec)

        /** ∫₀ᵗ ramp */
        private fun rampIntegral(t: Double): Double =
            if (rampSec <= 0.0) t else t - rampSec * (1.0 - exp(-t / rampSec))

        /** 噪声减去起点值后的「去起点」版本，rampSec 为 0 时就是原噪声 */
        private fun shifted(n: SmoothNoise, n0: Double, t: Double): Double =
            if (rampSec <= 0.0) n.value(t) else n.value(t) - n0 * exp(-t / rampSec)

        private fun shiftedIntegral(n: SmoothNoise, n0: Double, t: Double): Double =
            if (rampSec <= 0.0) n.integral(t) else n.integral(t) - n0 * rampSec * (1.0 - exp(-t / rampSec))

        fun speed(baseSpeed: Double, t: Double): Double {
            val tt = t.coerceAtLeast(0.0)
            return (baseSpeed * (ramp(tt) + f * shifted(speedNoise, sn0, tt))).coerceAtLeast(0.0)
        }

        /** 从段起点到 t 秒的累计行进距离（米） */
        fun distance(baseSpeed: Double, t: Double): Double {
            val tt = t.coerceAtLeast(0.0)
            return baseSpeed * (rampIntegral(tt) + f * shiftedIntegral(speedNoise, sn0, tt))
        }

        fun cadence(baseCadenceSpm: Double, t: Double): Double {
            val tt = t.coerceAtLeast(0.0)
            return (
                baseCadenceSpm * (
                    ramp(tt) + CADENCE_SHARE_OF_SPEED * f * shifted(speedNoise, sn0, tt) +
                        level.cadenceVariation * shifted(cadenceNoise, cn0, tt)
                    )
                ).coerceAtLeast(0.0)
        }

        /** 累计步数（连续值：整数部分是步数，小数部分是当前这一步的相位） */
        fun steps(baseCadenceSpm: Double, t: Double): Double {
            val tt = t.coerceAtLeast(0.0)
            return baseCadenceSpm / 60.0 * (
                rampIntegral(tt) + CADENCE_SHARE_OF_SPEED * f * shiftedIntegral(speedNoise, sn0, tt) +
                    level.cadenceVariation * shiftedIntegral(cadenceNoise, cn0, tt)
                )
        }

        /** 第 [stepIndex] 步的力度系数，同一步在所有进程里一样 */
        fun stepStrength(stepIndex: Long): Double =
            1.0 + level.stepAmplitudeVariation * hashUnit(seedMs xor STEP_SALT, stepIndex)
    }

    /**
     * 速度 → 基准步频（SPM）。走路 1.4 m/s 约 112，慢跑 2.2 m/s 约 150，3.0 m/s 约 163，
     * 4'30"/km（3.7 m/s）约 172，5 m/s 约 186；限制在 [MIN_CADENCE_SPM, MAX_CADENCE_SPM]。
     */
    fun autoCadenceSpm(speedMps: Double): Double {
        val v = speedMps.coerceAtLeast(0.0)
        // 约 2 m/s 是走 → 跑的切换点，真实步频在这里本来就有一次跳变
        val spm = if (v < WALK_RUN_SPEED_MPS) {
            95.0 + 22.0 * (v - 0.6).coerceAtLeast(0.0)
        } else {
            val d = v - WALK_RUN_SPEED_MPS
            148.0 + 15.0 * d - 0.9 * d * d
        }
        return spm.coerceIn(MIN_CADENCE_SPM.toDouble(), MAX_CADENCE_SPM.toDouble())
    }

    /** 由 (seed, n) 确定的 [-1, 1] 伪随机数（SplitMix64） */
    fun hashUnit(seed: Long, n: Long): Double {
        var x = seed xor (n * -0x61c8864680b583ebL)
        x = (x xor (x ushr 33)) * -0xae502812aa7333L
        x = (x xor (x ushr 33)) * -0x3b314601e57a13adL
        x = x xor (x ushr 33)
        return (x ushr 11).toDouble() / (1L shl 53).toDouble() * 2 - 1
    }

    @Volatile
    private var cached: Session? = null

    /** 高频 Hook 里复用同一个 Session，参数不变时不重新初始化噪声 */
    fun session(seedMs: Long, levelId: Int, speedFluctuationPct: Int, rampSec: Double): Session {
        val level = Level.fromId(levelId)
        val pct = speedFluctuationPct.coerceIn(0, MAX_SPEED_FLUCTUATION_PCT)
        val c = cached
        if (c != null && c.seedMs == seedMs && c.level == level && c.speedFluctuationPct == pct && c.rampSec == rampSec) {
            return c
        }
        return Session(seedMs, level, pct, rampSec).also { cached = it }
    }
}

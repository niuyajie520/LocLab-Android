package com.loclab.freelocation.util

import kotlin.math.sqrt
import kotlin.random.Random

/**
 * 真实 GPS 的海拔读数会在几米范围内缓慢漂移，不会每次都是同一个值，也不会每秒乱跳。
 * 这里用有界的 Ornstein–Uhlenbeck 随机游走：偏移会慢慢回到 0，单步变化很小，绝对值不超过 [maxM]。
 */
class AltitudeJitter(
    private val maxM: Double = 4.0,
    /** 回归速度（1/秒），越大越快回到 0。 */
    private val theta: Double = 0.08,
    /** 噪声强度（米/√秒）。 */
    private val sigma: Double = 0.9,
    private val random: Random = Random.Default,
) {
    var offsetM: Double = 0.0
        private set

    /** 前进 dtSec 秒，返回新的偏移量（米）。 */
    fun next(dtSec: Double): Double {
        val dt = dtSec.coerceIn(0.01, 10.0)
        val noise = gaussian() * sigma * sqrt(dt)
        offsetM = (offsetM - theta * offsetM * dt + noise).coerceIn(-maxM, maxM)
        return offsetM
    }

    fun reset() {
        offsetM = 0.0
    }

    private fun gaussian(): Double {
        // Box–Muller
        var u = 0.0
        while (u <= 1e-12) u = random.nextDouble()
        val v = random.nextDouble()
        return sqrt(-2.0 * kotlin.math.ln(u)) * kotlin.math.cos(2 * Math.PI * v)
    }
}

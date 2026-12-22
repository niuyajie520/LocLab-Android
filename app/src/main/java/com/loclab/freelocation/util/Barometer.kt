package com.loclab.freelocation.util

import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/**
 * 由海拔推气压（国际标准大气 ISA，对流层公式），再叠一点缓慢的天气起伏，
 * 让气压计读数和模拟位置的海拔对得上，又不是一条死板的直线。纯 JVM，便于单测。
 */
object Barometer {

    /** 海平面标准气压，hPa。 */
    const val SEA_LEVEL_HPA = 1013.25

    /** ISA：P = P0 · (1 − L·h / T0)^(g·M / (R·L))，即 P0 · (1 − 2.25577e-5·h)^5.25588，适用于 11 km 以下。 */
    fun isaPressureHpa(altitudeM: Double, seaLevelHpa: Double = SEA_LEVEL_HPA): Double {
        val h = altitudeM.coerceIn(-500.0, 11_000.0)
        return seaLevelHpa * (1.0 - 2.25577e-5 * h).pow(5.25588)
    }

    /** ISA 反算海拔（与 Android 的 SensorManager.getAltitude 同一公式）。 */
    fun altitudeFromPressure(pressureHpa: Double, seaLevelHpa: Double = SEA_LEVEL_HPA): Double =
        44_330.0 * (1.0 - (pressureHpa / seaLevelHpa).pow(1.0 / 5.255))

    /**
     * 慢漂移：两个长周期正弦叠加，振幅合计不超过 ±0.45 hPa（约 ±4 m），
     * 周期 23 分钟和 7 分钟，模拟气压的自然起伏；同一时刻多次读取结果一致。
     */
    fun driftHpa(timeMs: Long): Double {
        val t = timeMs / 1000.0
        return 0.30 * sin(2 * PI * t / (23 * 60)) + 0.15 * sin(2 * PI * t / (7 * 60) + 1.3)
    }

    /** 模拟气压计在 [timeMs] 时刻对海拔 [altitudeM] 的读数，hPa，保留 2 位小数。 */
    fun simulatedHpa(altitudeM: Double, timeMs: Long): Float {
        val p = isaPressureHpa(altitudeM) + driftHpa(timeMs)
        return (Math.round(p * 100.0) / 100.0).toFloat()
    }
}

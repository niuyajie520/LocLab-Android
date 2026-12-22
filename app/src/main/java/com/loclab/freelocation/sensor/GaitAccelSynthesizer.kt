package com.loclab.freelocation.sensor

import kotlin.math.PI
import kotlin.math.sin

/** 手机怎么拿：决定步态的上下/前后/左右分量落在哪几个轴上。 */
enum class DeviceCarryPose(val id: String) {
    /** 竖着拿在面前（+Y 朝上，+Z 朝人）。 */
    HANDHELD_PORTRAIT("handheld"),
    /** 竖着放在裤兜里（+Y 朝下）。 */
    POCKET_VERTICAL("pocket"),
    /** 平放在支架/桌面上（+Z 朝上）。 */
    FLAT_TABLE("flat");

    companion object {
        private val ALL = values()

        fun fromId(raw: String?): DeviceCarryPose = ALL.firstOrNull { it.id == raw } ?: HANDHELD_PORTRAIT

        /** Hook 里按序号取，不分配对象。 */
        fun fromOrdinal(i: Int): DeviceCarryPose = if (i in ALL.indices) ALL[i] else HANDHELD_PORTRAIT
    }
}

data class AccelSample(val ax: Float, val ay: Float, val az: Float)

/**
 * 按地面速度合成走路/跑步的三轴加速度波形，纯 JVM、每次调用零分配。
 *
 * Hook 里用 [addGaitInto]：把步态的线性加速度**叠加**到真实读数上，
 * 手机本身的朝向（真实重力方向）和传感器噪声都保留，不会把屏幕方向锁死；
 * 速度低于 [STATIONARY_THRESHOLD_MPS] 时什么都不改。
 */
object GaitAccelSynthesizer {

    const val GRAVITY = 9.80665f
    const val STATIONARY_THRESHOLD_MPS = 0.25f
    private const val TWO_PI = (2.0 * PI).toFloat()

    /** 速度（m/s）→ 步频（Hz），静止返回 0。 */
    fun stepCadenceHz(speedMps: Float): Float {
        if (!speedMps.isFinite() || speedMps < STATIONARY_THRESHOLD_MPS) return 0f
        return when {
            speedMps <= 1.8f -> 1.4f + (speedMps - 0.25f) * (0.65f / 1.55f) // 走路 ~1.4..2.05 Hz
            speedMps <= 3.5f -> 2.05f + (speedMps - 1.8f) * (0.75f / 1.7f) // 慢跑 ~2.05..2.8 Hz
            else -> (2.80f + (speedMps - 3.5f) * 0.12f).coerceAtMost(3.4f) // 跑步 ~2.8..3.4 Hz
        }
    }

    private fun intensity(speedMps: Float): Float = when {
        speedMps <= 1.8f -> 0.85f + (speedMps - 0.25f) * 0.7f // ~0.85..1.95 m/s²
        speedMps <= 3.5f -> 1.95f + (speedMps - 1.8f) * 1.4f // ~1.95..4.35 m/s²
        else -> (4.35f + (speedMps - 3.5f) * 0.8f).coerceAtMost(7.5f) // ~4.35..7.5 m/s²
    }

    private fun phaseOf(cadence: Float, timestampMs: Long): Float {
        // 取 2^20 ms（约 17 分钟）的余数保证 Float 精度，跨界时相位跳一次，人感觉不到
        val tSec = ((timestampMs and 0xFFFFFL) / 1000.0).toFloat()
        return TWO_PI * cadence * tSec
    }

    /**
     * 把步态的线性加速度叠加到 [values]（至少 3 个元素）上。静止或参数不对时不改，返回 false。
     * 零分配，供 SensorEvent Hook 使用。
     */
    fun addGaitInto(values: FloatArray, speedMps: Float, timestampMs: Long, pose: DeviceCarryPose): Boolean {
        if (values.size < 3) return false
        val cadence = stepCadenceHz(speedMps)
        if (cadence <= 0f) return false
        val phase = phaseOf(cadence, timestampMs)
        val k = intensity(speedMps)
        // 脚跟着地：基频 + 二次谐波的上下颠簸；前后的制动/推进；半步频的左右摆
        val vert = k * (sin(phase) + 0.35f * sin(2f * phase + 0.6f))
        val fwd = k * 0.42f * sin(phase + 1.15f)
        val lat = k * 0.28f * sin(0.5f * phase + 0.2f)
        when (pose) {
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
        return true
    }

    /**
     * 完整合成一份读数（含重力和微小噪声），写进 [out]。只用于测试和预览，Hook 用 [addGaitInto]。
     */
    fun sampleInto(
        out: FloatArray,
        speedMps: Float,
        timestampMs: Long,
        includeGravity: Boolean = true,
        pose: DeviceCarryPose = DeviceCarryPose.HANDHELD_PORTRAIT
    ) {
        if (out.size < 3) return
        val g = if (includeGravity) GRAVITY else 0f
        when (pose) {
            DeviceCarryPose.HANDHELD_PORTRAIT -> { // 屏幕朝脸约 65° 俯仰
                out[0] = 0f
                out[1] = g * 0.906f
                out[2] = g * 0.423f
            }
            DeviceCarryPose.POCKET_VERTICAL -> {
                out[0] = 0f
                out[1] = -g
                out[2] = 0f
            }
            DeviceCarryPose.FLAT_TABLE -> {
                out[0] = 0f
                out[1] = 0f
                out[2] = g
            }
        }
        out[0] += microNoise(timestampMs, 11)
        out[1] += microNoise(timestampMs, 29)
        out[2] += microNoise(timestampMs, 53)
        addGaitInto(out, speedMps, timestampMs, pose)
    }

    fun sample(
        speedMps: Float,
        timestampMs: Long,
        includeGravity: Boolean = true,
        pose: DeviceCarryPose = DeviceCarryPose.HANDHELD_PORTRAIT
    ): AccelSample {
        val buf = FloatArray(3)
        sampleInto(buf, speedMps, timestampMs, includeGravity, pose)
        return AccelSample(buf[0], buf[1], buf[2])
    }

    /** ±0.03 m/s² 的确定性 MEMS 底噪。 */
    private fun microNoise(ts: Long, salt: Int): Float {
        var h = (ts xor (ts ushr 16)).toInt() * 73856093 xor (salt * 19349663)
        h = h xor (h ushr 13)
        return (((h and 0xFFFF) / 32767.5f) - 1f) * 0.03f
    }
}

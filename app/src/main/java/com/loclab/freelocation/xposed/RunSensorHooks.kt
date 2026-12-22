package com.loclab.freelocation.xposed

import android.hardware.Sensor
import com.loclab.freelocation.run.GaitTemplate
import com.loclab.freelocation.run.GaitWaveform
import com.loclab.freelocation.run.PoseGravityAligner
import com.loclab.freelocation.run.RunMotionSpec
import com.loclab.freelocation.sensor.DeviceCarryPose
import com.loclab.freelocation.util.Barometer
import kotlin.math.floor

/**
 * 校园跑期间的传感器联动：计步器、加速度计（含线性加速度）、气压计都按同一个 [RunMotionSpec]
 * 在事件时刻算出的连续步数 stepsFloat 输出，计步器的整数步和加速度波形的冲击峰对得上。
 *
 * 由 [GnssAndSensorHooks] 的 dispatchSensorEvent Hook 调用；没在跑或关了传感器联动时返回 false，
 * 调用方走原来的逻辑。除模板换了时解码一次外，零分配。
 */
internal object RunSensorHooks {

    @Volatile private var templateSource: String? = null
    @Volatile private var templateCache: GaitTemplate? = null

    /** 共享物理重力姿态跟踪器，让模拟步态沿真实握持角度投射。 */
    val poseAligner = PoseGravityAligner()

    /** 本进程最近一次看到的真实计步器读数（开机以来步数），合成事件以它为基数。-1 = 还没见过。 */
    @Volatile var lastRealStepCounter: Float = -1f
        private set

    fun wants(cfg: BridgeConfig): Boolean = cfg.locActive && cfg.run.active && cfg.run.sensors

    fun template(spec: RunMotionSpec): GaitTemplate? {
        val src = spec.template
        if (src.isEmpty()) return null
        if (src != templateSource) {
            templateCache = GaitTemplate.decode(src)
            templateSource = src
        }
        return templateCache
    }

    /** 原地改写 [values]，返回 true 表示这个事件已由校园跑处理。 */
    fun apply(type: Int, values: FloatArray, cfg: BridgeConfig, nowMs: Long, eventTimestampNs: Long): Boolean {
        if (!wants(cfg) || values.isEmpty()) return false
        val run = cfg.run
        return when (type) {
            Sensor.TYPE_STEP_COUNTER -> {
                if (values[0] >= 0f) {
                    lastRealStepCounter = values[0]
                    values[0] = values[0] + run.wholeStepsAt(nowMs).toFloat()
                }
                true
            }
            Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_LINEAR_ACCELERATION -> {
                if (run.moving && values.size >= 3) addGait(values, run, nowMs, eventTimestampNs)
                true
            }
            Sensor.TYPE_PRESSURE -> {
                values[0] = Barometer.simulatedHpa(cfg.alt, nowMs)
                true
            }
            else -> false
        }
    }

    fun addGait(values: FloatArray, run: RunMotionSpec, nowMs: Long, noiseKey: Long) {
        val speed = run.speedAt(nowMs)
        if (speed < MIN_GAIT_SPEED_MPS) return
        val steps = run.stepsAt(nowMs)
        val session = run.session()
        GaitWaveform.addInto(
            values,
            steps,
            speed,
            session.stepStrength(floor(steps).toLong()),
            template(run),
            DeviceCarryPose.fromOrdinal(run.pose),
            session.level.sensorNoise,
            noiseKey,
            poseAligner = poseAligner,
            nowMs = nowMs
        )
    }

    /** 起步加速的头零点几秒速度很低，此时不加波形，免得出现一个怪异的半步 */
    private const val MIN_GAIT_SPEED_MPS = 0.3
}

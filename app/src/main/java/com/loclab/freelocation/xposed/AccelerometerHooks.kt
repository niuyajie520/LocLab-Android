package com.loclab.freelocation.xposed

import android.hardware.Sensor
import com.loclab.freelocation.sensor.DeviceCarryPose
import com.loclab.freelocation.sensor.GaitAccelSynthesizer

/**
 * 加速度计步态模拟，由 [GnssAndSensorHooks] 的 dispatchSensorEvent Hook 调用（不单独装 Hook）。
 * 开关关闭时调用方直接返回，这里不会被调到。
 */
object AccelerometerHooks {

    /** 只认 ACCELEROMETER / LINEAR_ACCELERATION，原地叠加步态，返回是否改了读数。 */
    fun applyToSensorEvent(
        sensorType: Int,
        values: FloatArray,
        speedMps: Float,
        timestampMs: Long,
        pose: DeviceCarryPose
    ): Boolean = when (sensorType) {
        Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_LINEAR_ACCELERATION ->
            GaitAccelSynthesizer.addGaitInto(values, speedMps, timestampMs, pose)
        else -> false
    }
}

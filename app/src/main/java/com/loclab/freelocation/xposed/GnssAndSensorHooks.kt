package com.loclab.freelocation.xposed

import android.hardware.Sensor
import android.util.SparseArray
import com.loclab.freelocation.sensor.DeviceCarryPose
import com.loclab.freelocation.sensor.GaitAccelSynthesizer
import com.loclab.freelocation.util.Barometer
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/** GNSS 卫星状态（GnssStatus）与传感器事件（计步器、加速度计、气压计；校园跑见 [RunSensorHooks]）。 */
internal object GnssAndSensorHooks {

    private val sensorTypeCache = ConcurrentHashMap<Int, Int>()

    fun installGnss(pkg: String, cl: ClassLoader) {
        val gnssCls = "android.location.GnssStatus"
        XposedHelpers.findAndHookMethod(gnssCls, cl, "getSatelliteCount", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.locActive && cfg.mockGpsSignal) {
                    val cur = (param.getResult() as? Int) ?: 0
                    if (cur < 12) param.setResult(12)
                }
            }
        })
        runCatching {
            XposedHelpers.findAndHookMethod(gnssCls, cl, "getCn0DbHz", Int::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (!cfg.locActive || !cfg.mockGpsSignal) return
                    val cur = (param.getResult() as? Float) ?: 0f
                    if (cur < 20f) {
                        val idx = (param.args.getOrNull(0) as? Int) ?: 0
                        param.setResult(28f + (idx % 12) * 1.1f)
                    }
                }
            })
        }
        runCatching {
            XposedHelpers.findAndHookMethod(gnssCls, cl, "usedInFix", Int::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (!cfg.locActive || !cfg.mockGpsSignal) return
                    val idx = (param.args.getOrNull(0) as? Int) ?: return
                    if (idx in 0 until 10) param.setResult(true)
                }
            })
        }
        runCatching {
            XposedHelpers.findAndHookMethod(gnssCls, cl, "getConstellationType", Int::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (!cfg.locActive || !cfg.mockGpsSignal) return
                    val cur = (param.getResult() as? Int) ?: 0
                    if (cur == 0) {
                        val idx = (param.args.getOrNull(0) as? Int) ?: 0
                        // 1 = CONSTELLATION_GPS, 5 = CONSTELLATION_BEIDOU
                        param.setResult(if (idx % 2 == 0) 1 else 5)
                    }
                }
            })
        }
        runCatching {
            XposedHelpers.findAndHookMethod(gnssCls, cl, "getElevationDegrees", Int::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (!cfg.locActive || !cfg.mockGpsSignal) return
                    val cur = (param.getResult() as? Float) ?: 0f
                    if (cur <= 0f) {
                        val idx = (param.args.getOrNull(0) as? Int) ?: 0
                        param.setResult(35f + (idx % 5) * 9f)
                    }
                }
            })
        }
        runCatching {
            XposedHelpers.findAndHookMethod(gnssCls, cl, "getAzimuthDegrees", Int::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (!cfg.locActive || !cfg.mockGpsSignal) return
                    val cur = (param.getResult() as? Float) ?: 0f
                    if (cur <= 0f) {
                        val idx = (param.args.getOrNull(0) as? Int) ?: 0
                        param.setResult(((idx * 31) % 360).toFloat())
                    }
                }
            })
        }
    }

    /** 传感器 handle → 类型；一个进程里 handle 不变，查一次缓存起来。 */
    private fun sensorType(eventQueue: Any, handle: Int): Int {
        sensorTypeCache[handle]?.let { return it }
        val resolved = runCatching {
            val manager = XposedHelpers.getObjectField(eventQueue, "mManager") ?: return@runCatching -1
            val map = XposedHelpers.getObjectField(manager, "mHandleToSensor") ?: return@runCatching -1
            val sensor = when (map) {
                is Map<*, *> -> map[handle] as? Sensor
                is SparseArray<*> -> map.get(handle) as? Sensor
                else -> null
            }
            sensor?.type ?: -1
        }.getOrDefault(-1)
        sensorTypeCache[handle] = resolved
        return resolved
    }

    fun installSensors(pkg: String, cl: ClassLoader) {
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.hardware.SystemSensorManager\$SensorEventQueue",
                cl,
                "dispatchSensorEvent",
                Int::class.javaPrimitiveType,
                FloatArray::class.java,
                Int::class.javaPrimitiveType,
                Long::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        val wantRun = RunSensorHooks.wants(cfg)
                        val wantSteps = cfg.stepsActive && cfg.mockSteps > 0L
                        val wantBaro = cfg.locActive && cfg.mockBarometer
                        val wantAccel = cfg.locActive && cfg.mockAccel &&
                            cfg.speed >= GaitAccelSynthesizer.STATIONARY_THRESHOLD_MPS
                        if (!wantRun && !wantSteps && !wantBaro && !wantAccel) return
                        val handle = param.args.getOrNull(0) as? Int ?: return
                        val eventQueue = param.thisObject ?: return
                        val values = param.args.getOrNull(1) as? FloatArray ?: return
                        if (values.isEmpty()) return
                        val type = sensorType(eventQueue, handle)
                        val nowMs = System.currentTimeMillis()
                        if ((wantRun || wantAccel) && values.size >= 3) {
                            when (type) {
                                Sensor.TYPE_GRAVITY ->
                                    RunSensorHooks.poseAligner.observeGravity(values[0], values[1], values[2], nowMs)
                                Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                                    val qw = if (values.size >= 4) {
                                        values[3]
                                    } else {
                                        sqrt((1f - values[0] * values[0] - values[1] * values[1] - values[2] * values[2]).coerceAtLeast(0f))
                                    }
                                    RunSensorHooks.poseAligner.observeQuaternion(values[0], values[1], values[2], qw, nowMs)
                                }
                                Sensor.TYPE_ACCELEROMETER ->
                                    RunSensorHooks.poseAligner.observeAccel(values[0], values[1], values[2], nowMs)
                            }
                        }
                        // 校园跑：计步器、加速度、气压按同一个会话相位输出
                        if (wantRun) {
                            val tsNanos = param.args.getOrNull(3) as? Long ?: 0L
                            if (RunSensorHooks.apply(type, values, cfg, nowMs, tsNanos)) return
                        }
                        when (type) {
                            Sensor.TYPE_STEP_COUNTER -> if (wantSteps && values[0] >= 0f) {
                                values[0] = values[0] + cfg.mockSteps.toFloat()
                            }
                            // 气压计：按模拟海拔给 ISA 气压 + 慢漂移，和定位里的海拔一致
                            Sensor.TYPE_PRESSURE -> if (wantBaro) {
                                values[0] = Barometer.simulatedHpa(cfg.alt, nowMs)
                            }
                            // 加速度计：移动时叠加步态，静止不改；真实朝向保留
                            Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_LINEAR_ACCELERATION -> if (wantAccel) {
                                val tsNanos = param.args.getOrNull(3) as? Long ?: 0L
                                AccelerometerHooks.applyToSensorEvent(
                                    sensorType = type,
                                    values = values,
                                    speedMps = cfg.speed,
                                    timestampMs = tsNanos / 1_000_000L,
                                    pose = DeviceCarryPose.fromOrdinal(cfg.accelPose)
                                )
                            }
                        }
                    }
                }
            )
        }
    }
}

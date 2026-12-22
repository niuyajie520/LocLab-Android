package com.loclab.freelocation.xposed

import android.hardware.Sensor
import android.util.SparseArray
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.ConcurrentHashMap

/** GNSS 卫星状态（GnssStatus）与传感器事件（计步器）。 */
internal object GnssAndSensorHooks {

    private val stepHandleCache = ConcurrentHashMap<Int, Boolean>()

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

    private fun isStepCounterHandle(eventQueue: Any, handle: Int): Boolean {
        stepHandleCache[handle]?.let { return it }
        val resolved = runCatching {
            val manager = XposedHelpers.getObjectField(eventQueue, "mManager") ?: return@runCatching false
            val map = XposedHelpers.getObjectField(manager, "mHandleToSensor") ?: return@runCatching false
            val sensor = when (map) {
                is Map<*, *> -> map[handle] as? Sensor
                is SparseArray<*> -> map.get(handle) as? Sensor
                else -> null
            }
            sensor?.type == Sensor.TYPE_STEP_COUNTER
        }.getOrDefault(false)
        stepHandleCache[handle] = resolved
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
                        if (!cfg.stepsActive || cfg.mockSteps <= 0L) return
                        val handle = param.args.getOrNull(0) as? Int ?: return
                        val eventQueue = param.thisObject ?: return
                        if (!isStepCounterHandle(eventQueue, handle)) return
                        val values = param.args.getOrNull(1) as? FloatArray ?: return
                        if (values.isNotEmpty() && values[0] >= 0f) {
                            values[0] = values[0] + cfg.mockSteps.toFloat()
                        }
                    }
                }
            )
        }
    }
}

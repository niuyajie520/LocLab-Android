/*
 * Listener capture + synthetic SensorEvent idea from LocationSpoofer 3.0.1
 * (xposed/hooks/SensorStepHooker.kt), Copyright (C) 2026 SuseOAA. GPL-3.0-or-later; see NOTICE.
 */
package com.loclab.freelocation.xposed

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Constructor
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 计步器和单步检测器都是「变化时才上报」的传感器：手机放着不动，真实硬件一个事件都不发，
 * 光改 dispatchSensorEvent 里的读数，跑步 App 看到的步数永远不涨。
 *
 * 这里记下目标 App 注册的计步 / 单步监听器，校园跑进行中在监听器自己的线程上按同一个
 * [com.loclab.freelocation.run.RunMotionSpec] 主动推事件：计步器推「真实基数 + 累计步数」，
 * 单步检测器在每跨过一个整数步时推一次。不在跑时只每秒看一眼配置，什么都不推。
 */
internal object StepEventPump {

    private const val ACTIVE_INTERVAL_MS = 200L
    private const val IDLE_INTERVAL_MS = 1000L
    /** 一次最多补推的单步事件，防止 App 卡顿恢复后瞬间涌入 */
    private const val MAX_DETECTOR_BURST = 4

    private val entries = CopyOnWriteArrayList<Entry>()
    @Volatile private var legacyCtor: Constructor<SensorEvent>? = null
    @Volatile private var fullCtor: Constructor<SensorEvent>? = null
    @Volatile private var fullCtorTried = false
    @Volatile private var ctorFailed = false

    private class Entry(val pkg: String, val listener: SensorEventListener, val sensor: Sensor, val handler: Handler) : Runnable {
        var lastWhole = -1L

        override fun run() {
            if (!entries.contains(this)) return
            val delay = runCatching { pump(this) }.getOrDefault(IDLE_INTERVAL_MS)
            handler.postDelayed(this, delay)
        }
    }

    fun install(pkg: String, cl: ClassLoader) {
        val cls = XposedHelpers.findClass("android.hardware.SystemSensorManager", cl)
        XposedBridge.hookAllMethods(cls, "registerListenerImpl", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.result == false) return
                var listener: SensorEventListener? = null
                var sensor: Sensor? = null
                var handler: Handler? = null
                for (a in param.args) {
                    when (a) {
                        is SensorEventListener -> listener = a
                        is Sensor -> sensor = a
                        is Handler -> handler = a
                    }
                }
                val l = listener ?: return
                val s = sensor ?: return
                if (s.type != Sensor.TYPE_STEP_COUNTER && s.type != Sensor.TYPE_STEP_DETECTOR) return
                if (entries.any { it.listener === l && it.sensor.type == s.type }) return
                val e = Entry(pkg, l, s, handler ?: Handler(Looper.getMainLooper()))
                entries += e
                e.handler.postDelayed(e, IDLE_INTERVAL_MS)
            }
        })
        XposedBridge.hookAllMethods(cls, "unregisterListenerImpl", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val l = param.args.getOrNull(0) as? SensorEventListener ?: return
                val s = param.args.getOrNull(1) as? Sensor
                entries.removeAll { it.listener === l && (s == null || it.sensor.type == s.type) }
            }
        })
    }

    /** 推一轮，返回下次间隔 */
    private fun pump(e: Entry): Long {
        val cfg = XposedConfigReader.forPackage(e.pkg)
        val run = cfg?.run
        if (cfg == null || run == null || !RunSensorHooks.wants(cfg)) {
            e.lastWhole = -1L
            return IDLE_INTERVAL_MS
        }
        val whole = run.wholeStepsAt(System.currentTimeMillis())
        if (e.lastWhole < 0L || whole < e.lastWhole) {
            // 刚开始跑，或换了一次跑步：从现在的步数接着数，不补推历史
            e.lastWhole = whole
            if (e.sensor.type == Sensor.TYPE_STEP_COUNTER) deliver(e, counterValue(whole))
            return ACTIVE_INTERVAL_MS
        }
        if (whole == e.lastWhole) return if (run.moving) ACTIVE_INTERVAL_MS else IDLE_INTERVAL_MS
        when (e.sensor.type) {
            Sensor.TYPE_STEP_COUNTER -> deliver(e, counterValue(whole))
            Sensor.TYPE_STEP_DETECTOR -> repeat((whole - e.lastWhole).coerceAtMost(MAX_DETECTOR_BURST.toLong()).toInt()) { deliver(e, 1f) }
        }
        e.lastWhole = whole
        return ACTIVE_INTERVAL_MS
    }

    /** 真实计步器的开机以来步数 + 模拟步数；还没见过真实读数时只报模拟步数 */
    private fun counterValue(whole: Long): Float = RunSensorHooks.lastRealStepCounter.coerceAtLeast(0f) + whole.toFloat()

    private fun deliver(e: Entry, value: Float) {
        val event = newEvent(e.sensor, value) ?: return
        try {
            e.listener.onSensorChanged(event)
        } catch (t: Throwable) {
            // 目标 App 自己的监听器抛异常：不再给它推，免得反复触发
            entries.remove(e)
            runCatching { XposedBridge.log("LocLab step pump: ${t.javaClass.simpleName}") }
        }
    }

    /**
     * SensorEvent 没有公开构造器：新系统有隐藏的 (Sensor, int, long, float[])，老系统只有 (int)。
     * 都走反射，找不到就关掉推送（不影响真实传感器事件的改写）。
     */
    private fun newEvent(sensor: Sensor, value: Float): SensorEvent? {
        if (ctorFailed) return null
        val ts = SystemClock.elapsedRealtimeNanos()
        return try {
            fullCtor?.let { return it.newInstance(sensor, SensorManager.SENSOR_STATUS_ACCURACY_HIGH, ts, floatArrayOf(value)) }
            if (!fullCtorTried) {
                fullCtorTried = true
                val c = runCatching {
                    SensorEvent::class.java.getDeclaredConstructor(
                        Sensor::class.java, Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, FloatArray::class.java
                    ).also { it.isAccessible = true }
                }.getOrNull()
                if (c != null) {
                    fullCtor = c
                    return c.newInstance(sensor, SensorManager.SENSOR_STATUS_ACCURACY_HIGH, ts, floatArrayOf(value))
                }
            }
            val ctor = legacyCtor ?: SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
                .also { it.isAccessible = true; legacyCtor = it }
            ctor.newInstance(1).apply {
                values[0] = value
                this.sensor = sensor
                this.accuracy = SensorManager.SENSOR_STATUS_ACCURACY_HIGH
                this.timestamp = ts
            }
        } catch (t: ReflectiveOperationException) {
            ctorFailed = true
            runCatching { XposedBridge.log("LocLab step pump disabled: ${t.javaClass.simpleName}") }
            null
        } catch (t: SecurityException) {
            ctorFailed = true
            null
        }
    }
}

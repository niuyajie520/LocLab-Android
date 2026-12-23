package com.loclab.freelocation.xposed

import com.loclab.freelocation.util.CoordTransform
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Targeted Xposed API 82 hooks for AMap, Baidu Location, and Tencent Location SDKs.
 * Automatically projects WGS-84 coordinates into each SDK's expected datum (GCJ-02 / BD-09)
 * using [CoordTransform].
 */
object ChinaMapSdkHooks {

    data class MapSdkSpoofState(
        val active: Boolean,
        val wgsLat: Double,
        val wgsLng: Double,
        val altitude: Double = 15.0,
        val accuracy: Float = 2.0f,
        val speedMps: Float = 0f,
        val bearingDeg: Float = 0f,
        val satellites: Int = 20
    )

    /** 已装过 Hook 的类。加固 App 会用后来的 ClassLoader 再装一次，同一个类只装一遍。 */
    private val hookedClasses: MutableSet<Class<*>> = ConcurrentHashMap.newKeySet()

    /** 已装过回调 Hook 的监听器类。 */
    private val hookedListenerClasses: MutableSet<Class<*>> = ConcurrentHashMap.newKeySet()

    /** 按类名找类；找不到或已经装过时返回 null。 */
    private fun claimClass(name: String, classLoader: ClassLoader): Class<*>? =
        XposedHelpers.findClassIfExists(name, classLoader)?.takeIf { hookedClasses.add(it) }

    private fun claimRuntimeClass(cls: Class<*>): Boolean = hookedClasses.add(cls)

    private fun hookAMapLocationClass(locCls: Class<*>, stateProvider: () -> MapSdkSpoofState?) {
        if (!claimRuntimeClass(locCls)) return
        hookSimpleGetter(locCls, "getLatitude", stateProvider) { CoordTransform.wgs84ToGcj02(it.wgsLat, it.wgsLng).first }
        hookSimpleGetter(locCls, "getLongitude", stateProvider) { CoordTransform.wgs84ToGcj02(it.wgsLat, it.wgsLng).second }
        hookSimpleGetter(locCls, "getAccuracy", stateProvider) { it.accuracy }
        hookSimpleGetter(locCls, "getSpeed", stateProvider) { it.speedMps }
        hookSimpleGetter(locCls, "getBearing", stateProvider) { it.bearingDeg }
        hookSimpleGetter(locCls, "getAltitude", stateProvider) { it.altitude }
        hookSimpleGetter(locCls, "getLocationType", stateProvider) { 1 }
        hookSimpleGetter(locCls, "getErrorCode", stateProvider) { 0 }
        hookSimpleGetter(locCls, "getErrorInfo", stateProvider) { "success" }
        hookSimpleGetter(locCls, "getTrustedLevel", stateProvider) { 1 }
        hookSimpleGetter(locCls, "getSatellites", stateProvider) { it.satellites }
        hookSimpleGetter(locCls, "isMock", stateProvider) { false }
    }

    private fun hookBaiduLocationClass(cls: Class<*>, stateProvider: () -> MapSdkSpoofState?) {
        if (!claimRuntimeClass(cls)) return
        val coordHook: (Boolean) -> XC_MethodHook = { isLat ->
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val st = stateProvider() ?: return
                    if (!st.active) return
                    val coorType = runCatching {
                        XposedHelpers.callMethod(param.thisObject, "getCoorType") as? String
                    }.getOrNull().orEmpty().lowercase(Locale.US)
                    val (lat, lng) = when (coorType) {
                        "bd09ll", "bd09" -> CoordTransform.wgs84ToBd09(st.wgsLat, st.wgsLng)
                        "gcj02" -> CoordTransform.wgs84ToGcj02(st.wgsLat, st.wgsLng)
                        else -> st.wgsLat to st.wgsLng
                    }
                    param.setResult(if (isLat) lat else lng)
                }
            }
        }
        runCatching { XposedBridge.hookAllMethods(cls, "getLatitude", coordHook(true)) }
        runCatching { XposedBridge.hookAllMethods(cls, "getLongitude", coordHook(false)) }
        hookSimpleGetter(cls, "getRadius", stateProvider) { it.accuracy }
        hookSimpleGetter(cls, "getSpeed", stateProvider) { it.speedMps * 3.6f } // Baidu uses km/h
        hookSimpleGetter(cls, "getDirection", stateProvider) { it.bearingDeg }
        hookSimpleGetter(cls, "getAltitude", stateProvider) { it.altitude }
        hookSimpleGetter(cls, "getLocType", stateProvider) { 61 } // TypeGpsLocation
        hookSimpleGetter(cls, "getSatelliteNumber", stateProvider) { it.satellites }
        hookSimpleGetter(cls, "isMockGps", stateProvider) { false }
    }

    private fun hookTencentLocationClass(cls: Class<*>, stateProvider: () -> MapSdkSpoofState?) {
        if (!claimRuntimeClass(cls)) return
        hookSimpleGetter(cls, "getLatitude", stateProvider) { CoordTransform.wgs84ToGcj02(it.wgsLat, it.wgsLng).first }
        hookSimpleGetter(cls, "getLongitude", stateProvider) { CoordTransform.wgs84ToGcj02(it.wgsLat, it.wgsLng).second }
        hookSimpleGetter(cls, "getAccuracy", stateProvider) { it.accuracy }
        hookSimpleGetter(cls, "getSpeed", stateProvider) { it.speedMps }
        hookSimpleGetter(cls, "getBearing", stateProvider) { it.bearingDeg }
        hookSimpleGetter(cls, "getAltitude", stateProvider) { it.altitude }
        hookSimpleGetter(cls, "isMockGps", stateProvider) { false }
    }

    fun installAll(classLoader: ClassLoader, stateProvider: () -> MapSdkSpoofState?) {
        installAMap(classLoader, stateProvider)
        installBaidu(classLoader, stateProvider)
        installTencent(classLoader, stateProvider)
    }

    fun installAMap(classLoader: ClassLoader, stateProvider: () -> MapSdkSpoofState?) {
        XposedHelpers.findClassIfExists("com.amap.api.location.AMapLocation", classLoader)?.let {
            hookAMapLocationClass(it, stateProvider)
        }
        val optCls = claimClass("com.amap.api.location.AMapLocationClientOption", classLoader)
        if (optCls != null) {
            runCatching {
                XposedBridge.hookAllMethods(optCls, "setMockEnable", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val st = stateProvider() ?: return
                        if (st.active && param.args.isNotEmpty()) param.args[0] = true
                    }
                })
            }
        }
        // Catch AMapLocation subclasses / late plugin ClassLoaders via listener registration.
        val clientCls = claimClass("com.amap.api.location.AMapLocationClient", classLoader)
        if (clientCls != null) {
            runCatching {
                XposedBridge.hookAllMethods(clientCls, "setLocationListener", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val listener = param.args.getOrNull(0) ?: return
                        val lCls = listener.javaClass
                        if (!hookedListenerClasses.add(lCls)) return
                        runCatching {
                            XposedBridge.hookAllMethods(lCls, "onLocationChanged", object : XC_MethodHook() {
                                override fun beforeHookedMethod(cbParam: MethodHookParam) {
                                    val loc = cbParam.args.getOrNull(0) ?: return
                                    hookAMapLocationClass(loc.javaClass, stateProvider)
                                }
                            })
                        }
                    }
                })
            }
        }
    }

    fun installBaidu(classLoader: ClassLoader, stateProvider: () -> MapSdkSpoofState?) {
        XposedHelpers.findClassIfExists("com.baidu.location.BDLocation", classLoader)?.let {
            hookBaiduLocationClass(it, stateProvider)
        }
        val clientCls = claimClass("com.baidu.location.LocationClient", classLoader) ?: return
        val regHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val listener = param.args.getOrNull(0) ?: return
                val lCls = listener.javaClass
                if (!hookedListenerClasses.add(lCls)) return
                runCatching {
                    XposedBridge.hookAllMethods(lCls, "onReceiveLocation", object : XC_MethodHook() {
                        override fun beforeHookedMethod(cbParam: MethodHookParam) {
                            val loc = cbParam.args.getOrNull(0) ?: return
                            hookBaiduLocationClass(loc.javaClass, stateProvider)
                        }
                    })
                }
            }
        }
        runCatching { XposedBridge.hookAllMethods(clientCls, "registerLocationListener", regHook) }
        runCatching { XposedBridge.hookAllMethods(clientCls, "registerAbstractLocationListener", regHook) }
    }

    fun installTencent(classLoader: ClassLoader, stateProvider: () -> MapSdkSpoofState?) {
        val candidates = listOf(
            "com.tencent.map.geolocation.internal.TencentLocationImpl",
            "com.tencent.map.geolocation.TencentLocationImpl",
            "com.tencent.tencentmap.mapsdk.map.model.TencentLocationImpl"
        )
        for (name in candidates) {
            XposedHelpers.findClassIfExists(name, classLoader)?.let {
                hookTencentLocationClass(it, stateProvider)
            }
        }
        // Catch obfuscated or plugin-loaded TencentLocation implementations via listener callbacks.
        val mgrCls = claimClass("com.tencent.map.geolocation.TencentLocationManager", classLoader) ?: return
        val listenerHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val args = param.args ?: return
                for (arg in args) {
                    if (arg == null) continue
                    val lCls = arg.javaClass
                    val hasMethod = runCatching { lCls.methods.any { it.name == "onLocationChanged" } }.getOrDefault(false)
                    if (!hasMethod || !hookedListenerClasses.add(lCls)) continue
                    runCatching {
                        XposedBridge.hookAllMethods(lCls, "onLocationChanged", object : XC_MethodHook() {
                            override fun beforeHookedMethod(cbParam: MethodHookParam) {
                                val st = stateProvider() ?: return
                                val loc = cbParam.args.getOrNull(0)
                                if (loc != null) hookTencentLocationClass(loc.javaClass, stateProvider)
                                if (st.active && cbParam.args.size >= 2 && cbParam.args[1] is Int) {
                                    cbParam.args[1] = 0 // ERROR_OK
                                    if (cbParam.args.size >= 3 && cbParam.args[2] is String) {
                                        cbParam.args[2] = "OK"
                                    }
                                }
                            }
                        })
                    }
                }
            }
        }
        runCatching { XposedBridge.hookAllMethods(mgrCls, "requestLocationUpdates", listenerHook) }
        runCatching { XposedBridge.hookAllMethods(mgrCls, "requestSingleFreshLocation", listenerHook) }
    }

    private fun hookSimpleGetter(
        cls: Class<*>,
        methodName: String,
        stateProvider: () -> MapSdkSpoofState?,
        mapper: (MapSdkSpoofState) -> Any
    ) {
        runCatching {
            XposedBridge.hookAllMethods(cls, methodName, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val st = stateProvider() ?: return
                    if (st.active) param.setResult(mapper(st))
                }
            })
        }
    }
}

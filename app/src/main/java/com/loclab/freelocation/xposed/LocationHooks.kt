package com.loclab.freelocation.xposed

import android.location.Location
import android.location.LocationListener
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.ConcurrentHashMap
import java.util.function.Consumer

/**
 * 普通 App 进程里的定位 Hook：Location getter、LocationManager、Listener/Consumer 回调、
 * Android 12+ LocationResult、GMS LocationResult/LocationCallback，以及去掉 mock 标记的 extras。
 */
internal object LocationHooks {

    private val hookedListenerClasses = ConcurrentHashMap.newKeySet<String>()
    private val hookedConsumerClasses = ConcurrentHashMap.newKeySet<String>()

    fun buildLocation(provider: String, cfg: BridgeConfig): Location =
        Location(provider).apply {
            latitude = cfg.lat
            longitude = cfg.lng
            altitude = cfg.alt
            accuracy = cfg.accuracy
            speed = cfg.speed
            bearing = cfg.bearing
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
            setAccuracies(this, cfg)
        }

    /** 补齐垂直精度、速度精度与航向精度，避免只有平面坐标被 SDK 识别为异常定位。 */
    private fun setAccuracies(loc: Location, cfg: BridgeConfig) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { loc.verticalAccuracyMeters = (cfg.accuracy * 1.5f).coerceAtLeast(3.0f) }
            runCatching { loc.speedAccuracyMetersPerSecond = 0.5f }
            runCatching { loc.bearingAccuracyDegrees = if (cfg.speed > 0.3f) 10.0f else 90.0f }
        }
    }

    /** 生成随时间轻微波动的可用卫星数（9..16），避免固定值且保证高于 SDK 过滤阈值。 */
    internal fun computeSatelliteCount(nowMs: Long = System.currentTimeMillis()): Int {
        val bucket = nowMs / 20_000L
        var h = bucket * -0x61c8864680b583ebL // 0x9E3779B97F4A7C15L
        h = h xor (h ushr 29)
        return 9 + ((h ushr 3) and 7L).toInt()
    }

    /** 构造接近真实 GNSS 芯片输出的 extras（satellites / maxCn0 / meanCn0），且剥离 mock 相关字段。 */
    internal fun buildGpsExtras(existing: Bundle? = null, nowMs: Long = System.currentTimeMillis()): Bundle {
        var sats = runCatching { existing?.getInt("satellites", 0) ?: 0 }.getOrDefault(0)
        if (sats < 6) sats = computeSatelliteCount(nowMs)
        return Bundle().apply {
            putInt("satellites", sats)
            putFloat("maxCn0", 38f + (sats % 5) * 1.5f)
            putFloat("meanCn0", 26f + (sats % 4) * 1.25f)
        }
    }

    fun applyToLocation(loc: Location, cfg: BridgeConfig) {
        loc.latitude = cfg.lat
        loc.longitude = cfg.lng
        loc.altitude = cfg.alt
        loc.accuracy = cfg.accuracy
        loc.speed = cfg.speed
        loc.bearing = cfg.bearing
        loc.time = System.currentTimeMillis()
        loc.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        setAccuracies(loc, cfg)
    }

    /** system_server 里改写位置：套用模拟值，并去掉一切「来自模拟定位源」的标记。 */
    fun sanitizeAndApplySystemLocation(loc: Location, cfg: BridgeConfig) {
        applyToLocation(loc, cfg)
        runCatching { XposedHelpers.callMethod(loc, "setIsFromMockProvider", false) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { XposedHelpers.callMethod(loc, "setMock", false) }
        }
        runCatching {
            if (loc.provider == "gps") {
                loc.extras = buildGpsExtras(loc.extras)
            } else {
                val extras = loc.extras
                if (extras != null && (extras.containsKey("mockLocation") || extras.containsKey("noGPSLocation"))) {
                    val copy = Bundle(extras)
                    copy.remove("mockLocation")
                    copy.remove("noGPSLocation")
                    loc.extras = copy
                }
            }
        }
    }

    private fun hookListenerClass(pkg: String, listener: LocationListener) {
        val cls = listener.javaClass
        val name = cls.name ?: return
        if (!hookedListenerClasses.add(name)) return
        runCatching {
            XposedBridge.hookAllMethods(cls, "onLocationChanged", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (!cfg.locActive) return
                    val first = param.args.getOrNull(0)
                    when (first) {
                        is Location -> applyToLocation(first, cfg)
                        is List<*> -> first.filterIsInstance<Location>().forEach { applyToLocation(it, cfg) }
                    }
                }
            })
        }
    }

    private fun hookConsumerClass(pkg: String, consumer: Any) {
        val cls = consumer.javaClass
        val name = cls.name ?: return
        if (!hookedConsumerClasses.add(name)) return
        runCatching {
            XposedHelpers.findAndHookMethod(
                cls,
                "accept",
                Any::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (!cfg.locActive) return
                        val loc = param.args.getOrNull(0) as? Location ?: return
                        applyToLocation(loc, cfg)
                    }
                }
            )
        }
    }

    fun install(pkg: String, cl: ClassLoader) {
        val locCls = "android.location.Location"

        XposedHelpers.findAndHookMethod(locCls, cl, "getLatitude", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.lat)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "getLongitude", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.lng)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "getAltitude", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.alt)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "getAccuracy", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.accuracy)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "getSpeed", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.speed)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "getBearing", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.bearing)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "isFromMockProvider", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.locActive) param.setResult(false)
            }
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                XposedHelpers.findAndHookMethod(locCls, cl, "isMock", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (cfg.locActive) param.setResult(false)
                    }
                })
            }
        }
        runCatching {
            XposedHelpers.findAndHookMethod(locCls, cl, "getExtras", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (!cfg.locActive) return
                    val extras = param.getResult() as? Bundle ?: return
                    if (extras.containsKey("mockLocation") || extras.containsKey("noGPSLocation")) {
                        val copy = Bundle(extras)
                        copy.remove("mockLocation")
                        copy.remove("noGPSLocation")
                        param.setResult(copy)
                    }
                }
            })
        }

        val lmCls = XposedHelpers.findClassIfExists("android.location.LocationManager", cl)
        if (lmCls != null) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    lmCls,
                    "getLastKnownLocation",
                    String::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val cfg = XposedConfigReader.forPackage(pkg) ?: return
                            if (!cfg.locActive) return
                            val provider = param.args.getOrNull(0) as? String ?: "gps"
                            val existing = param.getResult() as? Location
                            if (existing == null) {
                                param.setResult(buildLocation(provider, cfg))
                            } else {
                                applyToLocation(existing, cfg)
                            }
                        }
                    }
                )
            }
            runCatching {
                XposedBridge.hookAllMethods(lmCls, "requestLocationUpdates", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val args = param.args ?: return
                        for (arg in args) {
                            if (arg is LocationListener) {
                                hookListenerClass(pkg, arg)
                            }
                        }
                    }
                })
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    XposedBridge.hookAllMethods(lmCls, "getCurrentLocation", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val args = param.args ?: return
                            for (arg in args) {
                                if (arg is Consumer<*>) {
                                    hookConsumerClass(pkg, arg)
                                }
                            }
                        }
                    })
                }
            }
            runCatching {
                XposedHelpers.findAndHookMethod(
                    lmCls,
                    "isProviderEnabled",
                    String::class.java,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val cfg = XposedConfigReader.forPackage(pkg) ?: return
                            if (!cfg.locActive) return
                            val provider = param.args.getOrNull(0) as? String ?: return
                            if (provider == "gps" || provider == "network" || provider == "fused") {
                                param.setResult(true)
                            }
                        }
                    }
                )
            }
            runCatching {
                NmeaSpoofer.installLocationManagerNmeaHooks(cl) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return@installLocationManagerNmeaHooks null
                    NmeaSpoofer.NmeaState(
                        active = cfg.locActive,
                        lat = cfg.lat,
                        lng = cfg.lng,
                        altitudeM = cfg.alt,
                        speedMps = cfg.speed.toDouble(),
                        bearingDeg = cfg.bearing
                    )
                }
            }
        }

        // Android 12+ framework android.location.LocationResult
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.location.LocationResult",
                cl,
                "getLastLocation",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (!cfg.locActive) return
                        val existing = param.getResult() as? Location ?: return
                        applyToLocation(existing, cfg)
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.location.LocationResult",
                cl,
                "asList",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (!cfg.locActive) return
                        @Suppress("UNCHECKED_CAST")
                        val list = param.getResult() as? List<Location> ?: return
                        list.forEach { applyToLocation(it, cfg) }
                    }
                }
            )
        }

        runCatching {
            XposedHelpers.findAndHookMethod(
                "com.google.android.gms.location.LocationResult",
                cl,
                "getLastLocation",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (!cfg.locActive) return
                        val existing = param.getResult() as? Location ?: return
                        applyToLocation(existing, cfg)
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                "com.google.android.gms.location.LocationResult",
                cl,
                "getLocations",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (!cfg.locActive) return
                        @Suppress("UNCHECKED_CAST")
                        val list = param.getResult() as? List<Location> ?: return
                        list.forEach { applyToLocation(it, cfg) }
                    }
                }
            )
        }
        runCatching {
            val cbCls = XposedHelpers.findClassIfExists("com.google.android.gms.location.LocationCallback", cl)
            if (cbCls != null) {
                XposedBridge.hookAllMethods(cbCls, "onLocationResult", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (!cfg.locActive) return
                        val result = param.args.getOrNull(0) ?: return
                        val locs = runCatching { XposedHelpers.callMethod(result, "getLocations") as? List<*> }.getOrNull()
                        locs?.filterIsInstance<Location>()?.forEach { applyToLocation(it, cfg) }
                    }
                })
            }
        }
    }
}

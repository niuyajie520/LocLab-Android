package com.loclab.freelocation.xposed

import android.content.ContentResolver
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
            setVerticalAcc(this, cfg)
        }

    /** 有海拔时同时给垂直精度，真实 GPS 的垂直误差一般是水平误差的 1.5 倍左右。 */
    private fun setVerticalAcc(loc: Location, cfg: BridgeConfig) {
        if (cfg.alt != 0.0 && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            runCatching { loc.verticalAccuracyMeters = (cfg.accuracy * 1.5f).coerceAtLeast(2f) }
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
        setVerticalAcc(loc, cfg)
    }

    /** system_server 里改写位置：套用模拟值，并去掉一切「来自模拟定位源」的标记。 */
    fun sanitizeAndApplySystemLocation(loc: Location, cfg: BridgeConfig) {
        applyToLocation(loc, cfg)
        runCatching { XposedHelpers.callMethod(loc, "setIsFromMockProvider", false) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching { XposedHelpers.callMethod(loc, "setMock", false) }
        }
        runCatching {
            val extras = loc.extras
            if (extras != null && (extras.containsKey("mockLocation") || extras.containsKey("noGPSLocation"))) {
                val copy = Bundle(extras)
                copy.remove("mockLocation")
                copy.remove("noGPSLocation")
                loc.extras = copy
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
                // Suppress real hardware NMEA sentences so AMap/navigation apps don't cross-check against real GPS.
                XposedBridge.hookAllMethods(lmCls, "addNmeaListener", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (cfg.locActive) param.setResult(true)
                    }
                })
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
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.provider.Settings\$Secure",
                cl,
                "getString",
                ContentResolver::class.java,
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val key = param.args.getOrNull(1) as? String ?: return
                        if (key == "mock_location") {
                            val cfg = XposedConfigReader.forPackage(pkg) ?: return
                            if (cfg.locActive) param.setResult("0")
                        }
                    }
                }
            )
        }
    }
}

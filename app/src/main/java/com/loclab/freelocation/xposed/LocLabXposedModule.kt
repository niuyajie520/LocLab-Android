package com.loclab.freelocation.xposed

import android.content.ContentResolver
import android.location.Location
import android.net.wifi.ScanResult
import android.os.Build
import android.os.SystemClock
import android.telephony.TelephonyManager
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
import java.io.File

class LocLabXposedModule : IXposedHookLoadPackage {

    @Volatile private var prefs: XSharedPreferences? = null
    @Volatile private var lastReloadMs: Long = 0L
    @Volatile private var cachedCfg: BridgeConfig = BridgeConfig()

    private data class BridgeConfig(
        val locActive: Boolean = false,
        val lat: Double = 0.0,
        val lng: Double = 0.0,
        val alt: Double = 0.0,
        val accuracy: Float = 1.2f,
        val speed: Float = 0f,
        val bearing: Float = 0f,
        val wifiActive: Boolean = false,
        val wifiSsid: String = "",
        val wifiBssid: String = "",
        val wifiFreq: Int = 2437,
        val wifiLevel: Int = -55,
        val mockGpsSignal: Boolean = false,
        val mockSim: Boolean = false,
        val cellsEnabled: Boolean = false,
        val stepsActive: Boolean = false,
        val mockSteps: Long = 0L,
        val targetedPackages: Set<String> = emptySet()
    )

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName ?: return

        if (pkg == SELF_PACKAGE) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    STATUS_CLASS,
                    lpparam.classLoader,
                    "isModuleActive",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            param.setResult(true)
                        }
                    }
                )
            }
            return
        }

        if (pkg == "android") return

        runCatching { installLocationHooks(pkg, lpparam.classLoader) }
            .onFailure { runCatching { XposedBridge.log("LocLab loc: ${it.message}") } }
        runCatching { installWifiHooks(pkg, lpparam.classLoader) }
            .onFailure { runCatching { XposedBridge.log("LocLab wifi: ${it.message}") } }
        runCatching { installGnssHooks(pkg, lpparam.classLoader) }
            .onFailure { runCatching { XposedBridge.log("LocLab gnss: ${it.message}") } }
        runCatching { installCellAndSimHooks(pkg, lpparam.classLoader) }
            .onFailure { runCatching { XposedBridge.log("LocLab cell: ${it.message}") } }
        runCatching { installStepHooks(pkg, lpparam.classLoader) }
            .onFailure { runCatching { XposedBridge.log("LocLab step: ${it.message}") } }
    }

    private fun readConfig(pkg: String): BridgeConfig? {
        val now = System.currentTimeMillis()
        if (now - lastReloadMs >= 500L) {
            lastReloadMs = now
            val loaded = runCatching { readFromXSharedPrefs() }.getOrNull()
                ?: runCatching { readFromJsonFile() }.getOrNull()
            if (loaded != null) cachedCfg = loaded
        }
        val cfg = cachedCfg
        if (cfg.targetedPackages.isNotEmpty() && pkg !in cfg.targetedPackages) {
            return null
        }
        return cfg
    }

    private fun readFromXSharedPrefs(): BridgeConfig? {
        val p = prefs ?: XSharedPreferences(SELF_PACKAGE, BRIDGE_PREFS_NAME).also { prefs = it }
        p.reload()
        val locActive = p.getBoolean("loc_active", false)
        val wifiActive = p.getBoolean("wifi_active", false)
        val mockSim = p.getBoolean("mock_sim", false)
        val stepsActive = p.getBoolean("steps_active", false)
        if (p.getString("lat", null) == null && !locActive && !wifiActive && !mockSim && !stepsActive) return null
        val targets = p.getString("targeted_packages", "").orEmpty()
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return BridgeConfig(
            locActive = locActive,
            lat = p.getString("lat", "0")?.toDoubleOrNull() ?: 0.0,
            lng = p.getString("lng", "0")?.toDoubleOrNull() ?: 0.0,
            alt = p.getString("alt", "0")?.toDoubleOrNull() ?: 0.0,
            accuracy = p.getFloat("accuracy", 1.2f),
            speed = p.getFloat("speed", 0f),
            bearing = p.getFloat("bearing", 0f),
            wifiActive = wifiActive,
            wifiSsid = p.getString("wifi_ssid", "").orEmpty(),
            wifiBssid = p.getString("wifi_bssid", "").orEmpty(),
            wifiFreq = p.getInt("wifi_freq", 2437),
            wifiLevel = p.getInt("wifi_level", -55),
            mockGpsSignal = p.getBoolean("mock_gps_signal", false),
            mockSim = mockSim,
            cellsEnabled = p.getBoolean("cells_enabled", false),
            stepsActive = stepsActive,
            mockSteps = p.getString("mock_steps", "0")?.toLongOrNull() ?: 0L,
            targetedPackages = targets
        )
    }

    private fun readFromJsonFile(): BridgeConfig? {
        val f = File(ROOT_CONFIG_PATH)
        if (!f.exists() || !f.canRead()) return null
        val root = JSONObject(f.readText(Charsets.UTF_8))
        val loc = root.optJSONObject("location")
        val wifi = root.optJSONObject("wifi")
        val pkgsArr = root.optJSONArray("targetedPackages")
        val pkgs = mutableSetOf<String>()
        if (pkgsArr != null) {
            for (i in 0 until pkgsArr.length()) {
                val p = pkgsArr.optString(i).trim()
                if (p.isNotEmpty()) pkgs += p
            }
        }
        return BridgeConfig(
            locActive = loc?.optBoolean("active", false) ?: false,
            lat = loc?.optDouble("lat", 0.0) ?: 0.0,
            lng = loc?.optDouble("lng", 0.0) ?: 0.0,
            alt = loc?.optDouble("alt", 0.0) ?: 0.0,
            accuracy = root.optDouble("accuracy", 1.2).toFloat(),
            speed = loc?.optDouble("speed", 0.0)?.toFloat() ?: 0f,
            bearing = loc?.optDouble("bearing", 0.0)?.toFloat() ?: 0f,
            wifiActive = wifi?.optBoolean("active", false) ?: false,
            wifiSsid = wifi?.optString("ssid", "").orEmpty(),
            wifiBssid = wifi?.optString("bssid", "").orEmpty(),
            wifiFreq = wifi?.optInt("frequency", 2437) ?: 2437,
            wifiLevel = wifi?.optInt("level", -55) ?: -55,
            mockGpsSignal = root.optBoolean("mockGpsSignal", false),
            mockSim = root.optBoolean("mockSim", false),
            cellsEnabled = root.optBoolean("cellsMockEnabled", false),
            stepsActive = root.optBoolean("stepsActive", false),
            mockSteps = root.optLong("mockSteps", 0L),
            targetedPackages = pkgs
        )
    }

    private fun buildSpoofedLocation(provider: String, cfg: BridgeConfig): Location =
        Location(provider).apply {
            latitude = cfg.lat
            longitude = cfg.lng
            altitude = cfg.alt
            accuracy = cfg.accuracy
            speed = cfg.speed
            bearing = cfg.bearing
            time = System.currentTimeMillis()
            elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
        }

    private fun applyToLocation(loc: Location, cfg: BridgeConfig) {
        loc.latitude = cfg.lat
        loc.longitude = cfg.lng
        loc.altitude = cfg.alt
        loc.accuracy = cfg.accuracy
        loc.speed = cfg.speed
        loc.bearing = cfg.bearing
        loc.time = System.currentTimeMillis()
        loc.elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
    }

    private fun installLocationHooks(pkg: String, cl: ClassLoader) {
        val locCls = "android.location.Location"

        XposedHelpers.findAndHookMethod(locCls, cl, "getLatitude", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.lat)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "getLongitude", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.lng)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "getAltitude", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.alt)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "getAccuracy", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.accuracy)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "getSpeed", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.speed)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "getBearing", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.locActive) param.setResult(cfg.bearing)
            }
        })
        XposedHelpers.findAndHookMethod(locCls, cl, "isFromMockProvider", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.locActive) param.setResult(false)
            }
        })
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                XposedHelpers.findAndHookMethod(locCls, cl, "isMock", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = readConfig(pkg) ?: return
                        if (cfg.locActive) param.setResult(false)
                    }
                })
            }
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.location.LocationManager",
                cl,
                "getLastKnownLocation",
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = readConfig(pkg) ?: return
                        if (!cfg.locActive) return
                        val provider = param.args.getOrNull(0) as? String ?: "gps"
                        val existing = param.getResult() as? Location
                        if (existing == null) {
                            param.setResult(buildSpoofedLocation(provider, cfg))
                        } else {
                            applyToLocation(existing, cfg)
                        }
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
                        val cfg = readConfig(pkg) ?: return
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
                        val cfg = readConfig(pkg) ?: return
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
                "android.provider.Settings\$Secure",
                cl,
                "getString",
                ContentResolver::class.java,
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val key = param.args.getOrNull(1) as? String ?: return
                        if (key == "mock_location") {
                            val cfg = readConfig(pkg) ?: return
                            if (cfg.locActive) param.setResult("0")
                        }
                    }
                }
            )
        }
    }

    private fun installWifiHooks(pkg: String, cl: ClassLoader) {
        val wifiCls = "android.net.wifi.WifiInfo"
        XposedHelpers.findAndHookMethod(wifiCls, cl, "getSSID", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.wifiActive && cfg.wifiSsid.isNotBlank()) param.setResult("\"${cfg.wifiSsid}\"")
            }
        })
        XposedHelpers.findAndHookMethod(wifiCls, cl, "getBSSID", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.wifiActive && cfg.wifiBssid.isNotBlank()) param.setResult(cfg.wifiBssid)
            }
        })
        XposedHelpers.findAndHookMethod(wifiCls, cl, "getFrequency", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.wifiActive) param.setResult(cfg.wifiFreq)
            }
        })
        XposedHelpers.findAndHookMethod(wifiCls, cl, "getRssi", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.wifiActive) param.setResult(cfg.wifiLevel)
            }
        })
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.net.wifi.WifiManager",
                cl,
                "getScanResults",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = readConfig(pkg) ?: return
                        if (!cfg.wifiActive || cfg.wifiSsid.isBlank()) return
                        @Suppress("UNCHECKED_CAST")
                        val results = (param.getResult() as? List<ScanResult>)?.toMutableList() ?: return
                        if (results.isNotEmpty()) {
                            val sr = results[0]
                            runCatching {
                                @Suppress("DEPRECATION")
                                sr.SSID = cfg.wifiSsid
                                sr.BSSID = cfg.wifiBssid.ifBlank { sr.BSSID }
                                sr.frequency = cfg.wifiFreq
                                sr.level = cfg.wifiLevel
                            }
                            param.setResult(listOf(sr))
                        }
                    }
                }
            )
        }
    }

    private fun installGnssHooks(pkg: String, cl: ClassLoader) {
        XposedHelpers.findAndHookMethod(
            "android.location.GnssStatus",
            cl,
            "getSatelliteCount",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = readConfig(pkg) ?: return
                    if (cfg.locActive && cfg.mockGpsSignal) {
                        val cur = (param.getResult() as? Int) ?: 0
                        if (cur < 12) param.setResult(12)
                    }
                }
            }
        )
    }

    private fun installCellAndSimHooks(pkg: String, cl: ClassLoader) {
        val tmCls = "android.telephony.TelephonyManager"
        XposedHelpers.findAndHookMethod(tmCls, cl, "getSimState", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.mockSim) param.setResult(TelephonyManager.SIM_STATE_READY)
            }
        })
        runCatching {
            XposedHelpers.findAndHookMethod(tmCls, cl, "getAllCellInfo", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = readConfig(pkg) ?: return
                    if (cfg.locActive && cfg.cellsEnabled) {
                        param.setResult(emptyList<Any>())
                    }
                }
            })
        }
    }

    private fun installStepHooks(pkg: String, cl: ClassLoader) {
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
                        val cfg = readConfig(pkg) ?: return
                        if (!cfg.stepsActive || cfg.mockSteps <= 0L) return
                        val values = param.args.getOrNull(1) as? FloatArray ?: return
                        if (values.size == 1 && values[0] >= 0f) {
                            values[0] = values[0] + cfg.mockSteps.toFloat()
                        }
                    }
                }
            )
        }
    }

    companion object {
        const val SELF_PACKAGE = "com.loclab.freelocation"
        const val STATUS_CLASS = "com.loclab.freelocation.xposed.LocLabXposedStatus"
        const val BRIDGE_PREFS_NAME = "loclab_xposed_bridge"
        const val ROOT_CONFIG_PATH = "/data/local/tmp/loclab_root_config.json"
    }
}

package com.loclab.freelocation.xposed

import android.content.ContentResolver
import android.hardware.Sensor
import android.location.Location
import android.location.LocationListener
import android.net.wifi.ScanResult
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.telephony.CellIdentityLte
import android.telephony.CellInfoLte
import android.telephony.CellSignalStrengthLte
import android.telephony.TelephonyManager
import android.util.SparseArray
import com.loclab.freelocation.util.CellTowerSynthesizer
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.function.Consumer

class LocLabXposedModule : IXposedHookLoadPackage {

    @Volatile private var prefs: XSharedPreferences? = null
    @Volatile private var lastReloadMs: Long = 0L
    @Volatile private var cachedCfg: BridgeConfig = BridgeConfig()

    private val stepHandleCache = ConcurrentHashMap<Int, Boolean>()
    private val hookedListenerClasses = ConcurrentHashMap.newKeySet<String>()
    private val hookedConsumerClasses = ConcurrentHashMap.newKeySet<String>()
    private val hookedPhoneListenerClasses = ConcurrentHashMap.newKeySet<String>()
    private val hookedTelephonyCallbackClasses = ConcurrentHashMap.newKeySet<String>()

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
        val cellMcc: Int = 0,
        val cellMnc: Int = 0,
        val cellMncStr: String = "",
        val cellIso: String = "",
        val cellOp: String = "",
        val cellTac: Int = 0,
        val cellCi: Int = 0,
        val cellPci: Int = 0,
        val cellEarfcn: Int = 0,
        val cellBand: Int = 0,
        val cellRsrp: Int = -80,
        val cellRsrq: Int = -8,
        val cellTa: Int = 2,
        val cellNeighbors: String = "",
        val stepsActive: Boolean = false,
        val mockSteps: Long = 0L,
        val targetedPackages: Set<String> = emptySet()
    ) {
        val hasMockCell: Boolean get() = locActive && cellsEnabled && cellMcc > 0
        val plmnNumeric: String get() = "$cellMcc$cellMncStr"
    }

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

        if (pkg == "android") {
            runCatching { installSystemServerHooks(lpparam.classLoader) }
                .onFailure { runCatching { XposedBridge.log("LocLab sys: ${it.message}") } }
            return
        }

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

    private fun readRawConfig(): BridgeConfig {
        val now = System.currentTimeMillis()
        if (now - lastReloadMs >= 250L) {
            lastReloadMs = now
            val loaded = runCatching { readFromXSharedPrefs() }.getOrNull()
                ?: runCatching { readFromJsonFile() }.getOrNull()
            if (loaded != null) cachedCfg = loaded
        }
        return cachedCfg
    }

    private fun readConfig(pkg: String): BridgeConfig? {
        val cfg = readRawConfig()
        if (cfg.targetedPackages.isNotEmpty() && pkg !in cfg.targetedPackages) {
            return null
        }
        return cfg
    }

    private fun sanitizeAndApplySystemLocation(loc: Location, cfg: BridgeConfig) {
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

    /**
     * 让 App 能知道系统框架有没有被注入：App 查询一个不存在的定位源 [LocLabXposedStatus.PROBE_PROVIDER]，
     * 原生 system_server 一定回 false，只有装上了本钩子才回 true。其他 App 不会查这个名字，不影响它们。
     */
    private fun installSystemHookProbe(lmsCls: Class<*>) {
        val probe = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (param.args.firstOrNull() == LocLabXposedStatus.PROBE_PROVIDER) param.setResult(true)
            }
        }
        runCatching { XposedBridge.hookAllMethods(lmsCls, "isProviderEnabledForUser", probe) }
        runCatching { XposedBridge.hookAllMethods(lmsCls, "isProviderEnabled", probe) }
    }

    // ---------- 纯 LSPosed 模式的 GPS 补发 ----------
    // 纯 LSPosed 模式不建模拟定位源，只改写真实 GPS 芯片上报的位置。室内没有卫星定位时芯片一条都不报，
    // App 就拿不到 GPS，高德/百度会先用自己的 Wi‑Fi 定位（真实位置），要等芯片碰巧定上位才跳过来。
    // 这里在 system_server 里每秒检查一次：模拟进行中且 GPS 超过 1.5 秒没上报，就以真实 GPS 定位源的身份补报一条。
    // 走 AbstractLocationProvider.reportLocation，和芯片上报是同一条路（同样的加锁和监听检查）；
    // 系统正在用测试定位源时，真实定位源的上报会被系统自己忽略，所以不影响普通模拟定位模式。

    @Volatile private var gpsManager: Any? = null
    @Volatile private var lastGpsReportMs: Long = 0L
    @Volatile private var pumpStarted = false
    @Volatile private var locationResultCreate: java.lang.reflect.Method? = null

    private fun installGpsPump(lpmCls: Class<*>, cl: ClassLoader) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return // LocationResult / 新定位架构从 Android 12 开始
        // LocationResult 是隐藏 API，system_server 不受隐藏 API 限制，直接反射
        val resultCls = XposedHelpers.findClassIfExists("android.location.LocationResult", cl) ?: return
        val createMethod = resultCls.getMethod("create", java.util.List::class.java)
        val abstractCls = XposedHelpers.findClassIfExists(
            "com.android.server.location.provider.AbstractLocationProvider", cl
        ) ?: return
        val reportMethod = abstractCls.getDeclaredMethod("reportLocation", resultCls).apply { isAccessible = true }
        locationResultCreate = createMethod
        XposedBridge.hookAllConstructors(lpmCls, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                runCatching {
                    val name = XposedHelpers.callMethod(param.thisObject, "getName") as? String
                    if (name == "gps") {
                        gpsManager = param.thisObject
                        startGpsPump(reportMethod)
                    }
                }
            }
        })
    }

    private fun startGpsPump(reportMethod: java.lang.reflect.Method) {
        if (pumpStarted) return
        pumpStarted = true
        lastGpsReportMs = SystemClock.elapsedRealtime()
        val exec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "LocLabGpsPump").apply { isDaemon = true }
        }
        exec.scheduleWithFixedDelay({
            runCatching { pumpOnce(reportMethod) }
        }, 3000, 250, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun pumpOnce(reportMethod: java.lang.reflect.Method) {
        // 芯片按 1Hz 正常上报时间隔不会超过 1.1 秒，不会重复补报
        if (SystemClock.elapsedRealtime() - lastGpsReportMs < 1100L) return
        val cfg = readRawConfig()
        if (!cfg.locActive || cfg.targetedPackages.isNotEmpty()) return
        if (cfg.lat == 0.0 && cfg.lng == 0.0) return
        val manager = gpsManager ?: return
        val mockable = XposedHelpers.getObjectField(manager, "mProvider") ?: return
        val real = XposedHelpers.getObjectField(mockable, "mRealProvider") ?: return
        val loc = buildLocation("gps", cfg)
        sanitizeAndApplySystemLocation(loc, cfg)
        // 真实芯片的定位会带卫星数，部分 App 用它判断 GPS 是否可信
        loc.extras = Bundle().apply { putInt("satellites", 12) }
        val result = locationResultCreate?.invoke(null, listOf(loc)) ?: return
        reportMethod.invoke(real, result)
    }

    private fun extractCallingPkg(args: Array<Any?>?): String? {
        args ?: return null
        for (arg in args) {
            val s = arg as? String ?: continue
            if (s.contains('.') &&
                !s.startsWith("android.location.") &&
                s != "gps" && s != "network" && s != "fused" && s != "passive"
            ) {
                return s
            }
        }
        return null
    }

    /**
     * Safe system_server hooks (Android 13–15 compatible):
     * Never hooks Location.getLatitude/getLongitude inside system_server to avoid LocationEventLog
     * assertion crashes; instead rewrites Location objects delivered by LMS / LocationProviderManager.
     */
    private fun installSystemServerHooks(cl: ClassLoader) {
        val lmsCls = XposedHelpers.findClassIfExists("com.android.server.location.LocationManagerService", cl)
        if (lmsCls != null) {
            installSystemHookProbe(lmsCls)
            val lastLocHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = readRawConfig()
                    if (!cfg.locActive) return
                    val callingPkg = extractCallingPkg(param.args)
                    if (callingPkg == SELF_PACKAGE) return
                    if (cfg.targetedPackages.isNotEmpty() && callingPkg != null && callingPkg !in cfg.targetedPackages) {
                        return
                    }
                    val existing = param.getResult() as? Location
                    if (existing != null) {
                        sanitizeAndApplySystemLocation(existing, cfg)
                    } else {
                        val fresh = buildLocation("gps", cfg)
                        sanitizeAndApplySystemLocation(fresh, cfg)
                        param.setResult(fresh)
                    }
                }
            }
            runCatching { XposedBridge.hookAllMethods(lmsCls, "getLastLocation", lastLocHook) }
            runCatching { XposedBridge.hookAllMethods(lmsCls, "getLastKnownLocation", lastLocHook) }

            runCatching {
                XposedBridge.hookAllMethods(lmsCls, "reportLocation", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = readRawConfig()
                        if (!cfg.locActive || cfg.targetedPackages.isNotEmpty()) return
                        val args = param.args ?: return
                        for (arg in args) {
                            when (arg) {
                                is Location -> sanitizeAndApplySystemLocation(arg, cfg)
                                null -> Unit
                                else -> if (arg.javaClass.name == "android.location.LocationResult") {
                                    val list = runCatching { XposedHelpers.callMethod(arg, "asList") as? List<*> }.getOrNull()
                                    list?.filterIsInstance<Location>()?.forEach { sanitizeAndApplySystemLocation(it, cfg) }
                                }
                            }
                        }
                    }
                })
            }
        }

        val lpmCls = XposedHelpers.findClassIfExists(
            "com.android.server.location.provider.LocationProviderManager",
            cl
        )
        if (lpmCls != null) {
            runCatching { installGpsPump(lpmCls, cl) }
                .onFailure { runCatching { XposedBridge.log("LocLab pump: ${it.message}") } }
            runCatching {
                XposedBridge.hookAllMethods(lpmCls, "onReportLocation", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.thisObject === gpsManager) lastGpsReportMs = SystemClock.elapsedRealtime()
                        val cfg = readRawConfig()
                        if (!cfg.locActive || cfg.targetedPackages.isNotEmpty()) return
                        val args = param.args ?: return
                        for (arg in args) {
                            when (arg) {
                                is Location -> sanitizeAndApplySystemLocation(arg, cfg)
                                null -> Unit
                                else -> if (arg.javaClass.name == "android.location.LocationResult") {
                                    val list = runCatching { XposedHelpers.callMethod(arg, "asList") as? List<*> }.getOrNull()
                                    list?.filterIsInstance<Location>()?.forEach { sanitizeAndApplySystemLocation(it, cfg) }
                                }
                            }
                        }
                    }
                })
            }
        }
    }

    private fun readFromXSharedPrefs(): BridgeConfig? {
        val p = prefs ?: XSharedPreferences(SELF_PACKAGE, BRIDGE_PREFS_NAME).also { prefs = it }
        p.reload()
        val locActive = runCatching { p.getBoolean("loc_active", false) }.getOrDefault(false)
        val wifiActive = runCatching { p.getBoolean("wifi_active", false) }.getOrDefault(false)
        val mockSim = runCatching { p.getBoolean("mock_sim", false) }.getOrDefault(false)
        val stepsActive = runCatching { p.getBoolean("steps_active", false) }.getOrDefault(false)
        val latStr = runCatching { p.getString("lat", null) }.getOrNull()
        if (latStr == null && !locActive && !wifiActive && !mockSim && !stepsActive) return null

        val mockSteps = runCatching { p.getLong("mock_steps", 0L) }
            .getOrElse {
                runCatching { p.getString("mock_steps", "0")?.toLongOrNull() }.getOrNull() ?: 0L
            }
        val targets = runCatching { p.getString("targeted_packages", "").orEmpty() }.getOrDefault("")
            .split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()

        return BridgeConfig(
            locActive = locActive,
            lat = latStr?.toDoubleOrNull() ?: 0.0,
            lng = runCatching { p.getString("lng", "0")?.toDoubleOrNull() }.getOrNull() ?: 0.0,
            alt = runCatching { p.getString("alt", "0")?.toDoubleOrNull() }.getOrNull() ?: 0.0,
            accuracy = runCatching { p.getFloat("accuracy", 1.2f) }.getOrDefault(1.2f),
            speed = runCatching { p.getFloat("speed", 0f) }.getOrDefault(0f),
            bearing = runCatching { p.getFloat("bearing", 0f) }.getOrDefault(0f),
            wifiActive = wifiActive,
            wifiSsid = runCatching { p.getString("wifi_ssid", "").orEmpty() }.getOrDefault(""),
            wifiBssid = runCatching { p.getString("wifi_bssid", "").orEmpty() }.getOrDefault(""),
            wifiFreq = runCatching { p.getInt("wifi_freq", 2437) }.getOrDefault(2437),
            wifiLevel = runCatching { p.getInt("wifi_level", -55) }.getOrDefault(-55),
            mockGpsSignal = runCatching { p.getBoolean("mock_gps_signal", false) }.getOrDefault(false),
            mockSim = mockSim,
            cellsEnabled = runCatching { p.getBoolean("cells_enabled", false) }.getOrDefault(false),
            cellMcc = runCatching { p.getInt("cell_mcc", 0) }.getOrDefault(0),
            cellMnc = runCatching { p.getInt("cell_mnc", 0) }.getOrDefault(0),
            cellMncStr = runCatching { p.getString("cell_mnc_str", "").orEmpty() }.getOrDefault(""),
            cellIso = runCatching { p.getString("cell_iso", "").orEmpty() }.getOrDefault(""),
            cellOp = runCatching { p.getString("cell_op", "").orEmpty() }.getOrDefault(""),
            cellTac = runCatching { p.getInt("cell_tac", 0) }.getOrDefault(0),
            cellCi = runCatching { p.getInt("cell_ci", 0) }.getOrDefault(0),
            cellPci = runCatching { p.getInt("cell_pci", 0) }.getOrDefault(0),
            cellEarfcn = runCatching { p.getInt("cell_earfcn", 0) }.getOrDefault(0),
            cellBand = runCatching { p.getInt("cell_band", 0) }.getOrDefault(0),
            cellRsrp = runCatching { p.getInt("cell_rsrp", -80) }.getOrDefault(-80),
            cellRsrq = runCatching { p.getInt("cell_rsrq", -8) }.getOrDefault(-8),
            cellTa = runCatching { p.getInt("cell_ta", 2) }.getOrDefault(2),
            cellNeighbors = runCatching { p.getString("cell_neighbors", "").orEmpty() }.getOrDefault(""),
            stepsActive = stepsActive,
            mockSteps = mockSteps,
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
        val cell = root.optJSONObject("cell")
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
            cellMcc = cell?.optInt("mcc", 0) ?: 0,
            cellMnc = cell?.optInt("mnc", 0) ?: 0,
            cellMncStr = cell?.optString("mncStr", "").orEmpty(),
            cellIso = cell?.optString("iso", "").orEmpty(),
            cellOp = cell?.optString("op", "").orEmpty(),
            cellTac = cell?.optInt("tac", 0) ?: 0,
            cellCi = cell?.optInt("ci", 0) ?: 0,
            cellPci = cell?.optInt("pci", 0) ?: 0,
            cellEarfcn = cell?.optInt("earfcn", 0) ?: 0,
            cellBand = cell?.optInt("band", 0) ?: 0,
            cellRsrp = cell?.optInt("rsrp", -80) ?: -80,
            cellRsrq = cell?.optInt("rsrq", -8) ?: -8,
            cellTa = cell?.optInt("ta", 2) ?: 2,
            cellNeighbors = cell?.optString("neighbors", "").orEmpty(),
            stepsActive = root.optBoolean("stepsActive", false),
            mockSteps = root.optLong("mockSteps", 0L),
            targetedPackages = pkgs
        )
    }

    private fun buildLocation(provider: String, cfg: BridgeConfig): Location =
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

    private fun applyToLocation(loc: Location, cfg: BridgeConfig) {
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

    private fun hookListenerClass(pkg: String, listener: LocationListener) {
        val cls = listener.javaClass
        val name = cls.name ?: return
        if (!hookedListenerClasses.add(name)) return
        runCatching {
            XposedBridge.hookAllMethods(cls, "onLocationChanged", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = readConfig(pkg) ?: return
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
                        val cfg = readConfig(pkg) ?: return
                        if (!cfg.locActive) return
                        val loc = param.args.getOrNull(0) as? Location ?: return
                        applyToLocation(loc, cfg)
                    }
                }
            )
        }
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
            XposedHelpers.findAndHookMethod(locCls, cl, "getExtras", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = readConfig(pkg) ?: return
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
                            val cfg = readConfig(pkg) ?: return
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
                            val cfg = readConfig(pkg) ?: return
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
                        val cfg = readConfig(pkg) ?: return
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
                "android.location.LocationResult",
                cl,
                "asList",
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
            val cbCls = XposedHelpers.findClassIfExists("com.google.android.gms.location.LocationCallback", cl)
            if (cbCls != null) {
                XposedBridge.hookAllMethods(cbCls, "onLocationResult", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = readConfig(pkg) ?: return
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
                if (cfg.wifiActive && cfg.wifiBssid.isNotBlank()) {
                    param.setResult(cfg.wifiBssid)
                } else if (cfg.locActive) {
                    param.setResult("02:00:00:00:00:00")
                }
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
                        if (!cfg.locActive && !cfg.wifiActive) return
                        if (!cfg.wifiActive || cfg.wifiSsid.isBlank()) {
                            // Prevent AMap / DingTalk / Baidu from geolocating via real nearby Wi-Fi APs.
                            param.setResult(emptyList<ScanResult>())
                            return
                        }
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
        // API 29+ NetworkCapabilities.getTransportInfo() also exposes WifiInfo on Android 12+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    "android.net.NetworkCapabilities",
                    cl,
                    "getTransportInfo",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val cfg = readConfig(pkg) ?: return
                            if (!cfg.wifiActive) return
                            // WifiInfo getters are hooked above; this keeps transport lookups aligned.
                            val info = param.getResult() ?: return
                            if (info.javaClass.name == wifiCls) {
                                param.setResult(info)
                            }
                        }
                    }
                )
            }
        }
    }

    private fun installGnssHooks(pkg: String, cl: ClassLoader) {
        val gnssCls = "android.location.GnssStatus"
        XposedHelpers.findAndHookMethod(gnssCls, cl, "getSatelliteCount", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = readConfig(pkg) ?: return
                if (cfg.locActive && cfg.mockGpsSignal) {
                    val cur = (param.getResult() as? Int) ?: 0
                    if (cur < 12) param.setResult(12)
                }
            }
        })
        runCatching {
            XposedHelpers.findAndHookMethod(gnssCls, cl, "getCn0DbHz", Int::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = readConfig(pkg) ?: return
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
                    val cfg = readConfig(pkg) ?: return
                    if (!cfg.locActive || !cfg.mockGpsSignal) return
                    val idx = (param.args.getOrNull(0) as? Int) ?: return
                    if (idx in 0 until 10) param.setResult(true)
                }
            })
        }
        runCatching {
            XposedHelpers.findAndHookMethod(gnssCls, cl, "getConstellationType", Int::class.javaPrimitiveType, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = readConfig(pkg) ?: return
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
                    val cfg = readConfig(pkg) ?: return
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
                    val cfg = readConfig(pkg) ?: return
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

    private fun setFieldIfExists(target: Any, name: String, value: Any?) {
        val field = runCatching { XposedHelpers.findFieldIfExists(target.javaClass, name) }.getOrNull() ?: return
        runCatching {
            when (value) {
                is Int -> XposedHelpers.setIntField(target, name, value)
                is Long -> XposedHelpers.setLongField(target, name, value)
                is Boolean -> XposedHelpers.setBooleanField(target, name, value)
                else -> XposedHelpers.setObjectField(target, name, value)
            }
        }
        @Suppress("UNUSED_VARIABLE")
        val unused = field
    }

    private fun buildSingleCellInfoLte(
        cfg: BridgeConfig,
        tac: Int,
        ci: Int,
        pci: Int,
        rsrp: Int,
        rsrq: Int,
        ta: Int,
        registered: Boolean
    ): Any? = runCatching {
        val mccStr = cfg.cellMcc.toString()
        val mncStr = cfg.cellMncStr.ifBlank { cfg.cellMnc.toString().padStart(2, '0') }
        val identity = XposedHelpers.newInstance(CellIdentityLte::class.java)
        setFieldIfExists(identity, "mMccStr", mccStr)
        setFieldIfExists(identity, "mMncStr", mncStr)
        setFieldIfExists(identity, "mMcc", cfg.cellMcc)
        setFieldIfExists(identity, "mMnc", cfg.cellMnc)
        setFieldIfExists(identity, "mCi", ci)
        setFieldIfExists(identity, "mPci", pci)
        setFieldIfExists(identity, "mTac", tac)
        setFieldIfExists(identity, "mEarfcn", cfg.cellEarfcn)
        setFieldIfExists(identity, "mBands", if (cfg.cellBand > 0) intArrayOf(cfg.cellBand) else intArrayOf(3))
        setFieldIfExists(identity, "mBandwidth", 20000)
        setFieldIfExists(identity, "mAlphaLong", cfg.cellOp)
        setFieldIfExists(identity, "mAlphaShort", cfg.cellOp)

        val level = when {
            rsrp >= -85 -> 4
            rsrp >= -95 -> 3
            rsrp >= -105 -> 2
            rsrp >= -115 -> 1
            else -> 0
        }
        val signal = XposedHelpers.newInstance(CellSignalStrengthLte::class.java)
        setFieldIfExists(signal, "mRssi", (rsrp + 22).coerceIn(-113, -51))
        setFieldIfExists(signal, "mRsrp", rsrp)
        setFieldIfExists(signal, "mRsrq", rsrq)
        setFieldIfExists(signal, "mRssnr", if (registered) 12 else 4)
        setFieldIfExists(signal, "mCqi", if (registered) 12 else 8)
        setFieldIfExists(signal, "mTimingAdvance", ta)
        setFieldIfExists(signal, "mLevel", level)

        val info = XposedHelpers.newInstance(CellInfoLte::class.java)
        setFieldIfExists(info, "mRegistered", registered)
        setFieldIfExists(info, "mTimeStamp", SystemClock.elapsedRealtimeNanos())
        setFieldIfExists(info, "mTimeStampType", 0)
        setFieldIfExists(info, "mCellConnectionStatus", if (registered) 1 else 2)
        setFieldIfExists(info, "mCellIdentityLte", identity)
        setFieldIfExists(info, "mCellSignalStrengthLte", signal)
        info
    }.getOrNull()

    private fun buildCellInfoLteList(cfg: BridgeConfig): List<Any> {
        if (!cfg.hasMockCell) return emptyList()
        val out = ArrayList<Any>(3)
        buildSingleCellInfoLte(
            cfg = cfg,
            tac = cfg.cellTac,
            ci = cfg.cellCi,
            pci = cfg.cellPci,
            rsrp = cfg.cellRsrp,
            rsrq = cfg.cellRsrq,
            ta = cfg.cellTa,
            registered = true
        )?.let { out.add(it) }
        CellTowerSynthesizer.decodeNeighbors(cfg.cellNeighbors).forEachIndexed { idx, n ->
            buildSingleCellInfoLte(
                cfg = cfg,
                tac = n.tac,
                ci = n.ci,
                pci = n.pci,
                rsrp = n.rsrpDbm,
                rsrq = n.rsrqDb,
                ta = cfg.cellTa + idx + 1,
                registered = false
            )?.let { out.add(it) }
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun buildGsmCellLocation(cfg: BridgeConfig): android.telephony.gsm.GsmCellLocation =
        android.telephony.gsm.GsmCellLocation().apply { setLacAndCid(cfg.cellTac, cfg.cellCi) }

    private fun hookPhoneStateListenerClass(pkg: String, listener: Any) {
        val cls = listener.javaClass
        val name = cls.name ?: return
        if (!hookedPhoneListenerClasses.add(name)) return
        runCatching {
            XposedBridge.hookAllMethods(cls, "onCellInfoChanged", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = readConfig(pkg) ?: return
                    if (!cfg.hasMockCell) return
                    if (param.args.isNotEmpty()) {
                        param.args[0] = buildCellInfoLteList(cfg)
                    }
                }
            })
        }
        runCatching {
            XposedBridge.hookAllMethods(cls, "onCellLocationChanged", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = readConfig(pkg) ?: return
                    if (!cfg.hasMockCell) return
                    if (param.args.isNotEmpty()) {
                        param.args[0] = buildGsmCellLocation(cfg)
                    }
                }
            })
        }
    }

    private fun hookTelephonyCallbackClass(pkg: String, callback: Any) {
        val cls = callback.javaClass
        val name = cls.name ?: return
        if (!hookedTelephonyCallbackClasses.add(name)) return
        runCatching {
            XposedBridge.hookAllMethods(cls, "onCellInfoChanged", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = readConfig(pkg) ?: return
                    if (!cfg.hasMockCell) return
                    if (param.args.isNotEmpty()) {
                        param.args[0] = buildCellInfoLteList(cfg)
                    }
                }
            })
        }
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
                    if (cfg.hasMockCell) {
                        val cells = buildCellInfoLteList(cfg)
                        if (cells.isNotEmpty()) param.setResult(cells)
                    }
                }
            })
        }
        runCatching {
            XposedHelpers.findAndHookMethod(tmCls, cl, "getCellLocation", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = readConfig(pkg) ?: return
                    if (cfg.hasMockCell) {
                        param.setResult(buildGsmCellLocation(cfg))
                    }
                }
            })
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val cbCls = XposedHelpers.findClassIfExists("android.telephony.TelephonyManager\$CellInfoCallback", cl)
                if (cbCls != null) {
                    XposedHelpers.findAndHookMethod(
                        tmCls,
                        cl,
                        "requestCellInfoUpdate",
                        Executor::class.java,
                        cbCls,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val cfg = readConfig(pkg) ?: return
                                if (!cfg.hasMockCell) return
                                val executor = param.args.getOrNull(0) as? Executor ?: return
                                val callback = param.args.getOrNull(1) ?: return
                                val cells = buildCellInfoLteList(cfg)
                                executor.execute {
                                    runCatching {
                                        XposedHelpers.callMethod(callback, "onCellInfo", cells)
                                    }
                                }
                                param.setResult(null)
                            }
                        }
                    )
                }
            }
        }

        val tmClass = XposedHelpers.findClassIfExists(tmCls, cl)
        if (tmClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getNetworkOperator", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = readConfig(pkg) ?: return
                        if (cfg.hasMockCell && cfg.plmnNumeric.isNotBlank()) param.setResult(cfg.plmnNumeric)
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getNetworkOperatorName", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = readConfig(pkg) ?: return
                        if (cfg.hasMockCell && cfg.cellOp.isNotBlank()) param.setResult(cfg.cellOp)
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getNetworkCountryIso", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = readConfig(pkg) ?: return
                        if (cfg.hasMockCell && cfg.cellIso.isNotBlank()) param.setResult(cfg.cellIso)
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getSimOperator", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = readConfig(pkg) ?: return
                        if ((cfg.cellsEnabled || cfg.mockSim) && cfg.locActive && cfg.cellMcc > 0 && cfg.plmnNumeric.isNotBlank()) {
                            param.setResult(cfg.plmnNumeric)
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getSimOperatorName", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = readConfig(pkg) ?: return
                        if ((cfg.cellsEnabled || cfg.mockSim) && cfg.locActive && cfg.cellMcc > 0 && cfg.cellOp.isNotBlank()) {
                            param.setResult(cfg.cellOp)
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getSimCountryIso", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = readConfig(pkg) ?: return
                        if ((cfg.cellsEnabled || cfg.mockSim) && cfg.locActive && cfg.cellMcc > 0 && cfg.cellIso.isNotBlank()) {
                            param.setResult(cfg.cellIso)
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "listen", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val listener = param.args.getOrNull(0) ?: return
                        hookPhoneStateListenerClass(pkg, listener)
                    }
                })
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    XposedBridge.hookAllMethods(tmClass, "registerTelephonyCallback", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val args = param.args ?: return
                            val cb = args.lastOrNull() ?: return
                            hookTelephonyCallbackClass(pkg, cb)
                        }
                    })
                }
            }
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

    companion object {
        const val SELF_PACKAGE = "com.loclab.freelocation"
        const val STATUS_CLASS = "com.loclab.freelocation.xposed.LocLabXposedStatus"
        const val BRIDGE_PREFS_NAME = "loclab_xposed_bridge"
        const val ROOT_CONFIG_PATH = "/data/local/tmp/loclab_root_config.json"
    }
}

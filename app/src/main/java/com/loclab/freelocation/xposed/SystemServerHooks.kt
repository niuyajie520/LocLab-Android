package com.loclab.freelocation.xposed

import android.location.Location
import android.net.NetworkCapabilities
import android.os.Binder
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.loclab.freelocation.xposed.vendor.SystemComponent
import com.loclab.freelocation.xposed.vendor.SystemHookVendor
import com.loclab.freelocation.xposed.vendor.SystemServiceHooks
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale

/**
 * system_server（包名 `android`）里的全局 Hook：系统注入探针、LMS/LocationProviderManager 位置改写、
 * 纯 LSPosed 模式的 GPS 补报，以及按调用方包名分流（只对目标 App 生效时）。
 */
internal object SystemServerHooks {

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
    @Volatile private var networkManager: Any? = null
    @Volatile private var lastGpsReportMs: Long = 0L
    @Volatile private var lastNetworkReportMs: Long = 0L
    @Volatile private var pumpStarted = false
    @Volatile private var locationResultCreate: Method? = null
    @Volatile private var wifiServiceHooked = false
    @Volatile private var connServiceHooked = false
    @Volatile private var serviceManagerHooked = false
    @Volatile private var ssmHooked = false
    @Volatile private var telephonyRegistryHooked = false
    @Volatile private var mockGrantHooked = false

    private const val LISTEN_CELL_LOCATION = 0x10
    private const val LISTEN_CELL_INFO = 0x400
    private const val EVENT_CELL_LOCATION_CHANGED = 5
    private const val EVENT_CELL_INFO_CHANGED = 11
    private const val MASKED_BSSID = "02:00:00:00:00:00"

    private val EXTRA_EXEMPT = setOf(
        "com.android.settings",
        "com.android.networkstack",
        "com.google.android.networkstack",
        "com.android.shell",
        "com.android.wifi.resources",
        "com.android.connectivity.resources",
        "com.android.systemui",
        "com.android.phone",
        "com.android.captiveportallogin"
    )

    private fun isExemptSystemPkg(base: String, vendor: SystemHookVendor): Boolean {
        if (base == LocLabXposedModule.SELF_PACKAGE || base in EXTRA_EXEMPT) return true
        if (base.startsWith("com.android.settings") || base.startsWith("com.android.systemui") || base.endsWith(".wirelesssettings")) {
            return true
        }
        return SystemServiceHooks.shouldExempt(base, vendor)
    }

    internal fun shouldSpoofSystemCaller(
        uid: Int,
        callingPkg: String?,
        cfg: BridgeConfig,
        vendor: SystemHookVendor,
        requireWifiOrLoc: Boolean = false
    ): Boolean {
        if (uid in 0..9999) return false
        if (!cfg.locActive && (!requireWifiOrLoc || !cfg.wifiActive)) return false
        val base = callingPkg?.substringBefore(':')?.takeIf { it.isNotBlank() }
        if (base == null) {
            return uid >= 10000 && cfg.targetedPackages.isEmpty()
        }
        if (isExemptSystemPkg(base, vendor)) return false
        if (cfg.targetedPackages.isNotEmpty() && base !in cfg.targetedPackages) return false
        return true
    }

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
                    when (name) {
                        "gps" -> {
                            gpsManager = param.thisObject
                            startGpsPump(reportMethod)
                        }
                        "network" -> {
                            networkManager = param.thisObject
                            startGpsPump(reportMethod)
                        }
                    }
                }
            }
        })
    }

    private fun startGpsPump(reportMethod: java.lang.reflect.Method) {
        if (pumpStarted) return
        pumpStarted = true
        val now = SystemClock.elapsedRealtime()
        lastGpsReportMs = now
        lastNetworkReportMs = now
        val exec = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "LocLabGpsPump").apply { isDaemon = true }
        }
        exec.scheduleWithFixedDelay({
            runCatching { pumpOnce(reportMethod) }
        }, 3000, 250, java.util.concurrent.TimeUnit.MILLISECONDS)
    }

    private fun pumpProvider(
        manager: Any?,
        provider: String,
        cfg: BridgeConfig,
        reportMethod: Method,
        accuracyOverride: Float? = null
    ) {
        if (manager == null) return
        val mockable = XposedHelpers.getObjectField(manager, "mProvider") ?: return
        val real = XposedHelpers.getObjectField(mockable, "mRealProvider") ?: return
        val loc = LocationHooks.buildLocation(provider, cfg)
        applySystemLocation(loc, cfg)
        if (accuracyOverride != null) loc.accuracy = accuracyOverride
        val result = locationResultCreate?.invoke(null, listOf(loc)) ?: return
        reportMethod.invoke(real, result)
    }

    private fun pumpOnce(reportMethod: Method) {
        val now = SystemClock.elapsedRealtime()
        val needGps = now - lastGpsReportMs >= 1100L
        val needNet = now - lastNetworkReportMs >= 1500L
        if (!needGps && !needNet) return
        val cfg = XposedConfigReader.read()
        if (!cfg.locActive || cfg.targetedPackages.isNotEmpty()) return
        if (cfg.lat == 0.0 && cfg.lng == 0.0) return
        if (needGps && gpsManager != null) {
            lastGpsReportMs = now
            pumpProvider(gpsManager, "gps", cfg, reportMethod)
        }
        if (needNet && networkManager != null) {
            lastNetworkReportMs = now
            pumpProvider(networkManager, "network", cfg, reportMethod, accuracyOverride = cfg.accuracy.coerceAtLeast(5.0f))
        }
    }

    private fun applySystemLocation(loc: Location, cfg: BridgeConfig) {
        val networkAcc = if (loc.provider == "network") cfg.accuracy.coerceAtLeast(5.0f) else null
        LocationHooks.sanitizeAndApplySystemLocation(loc, cfg)
        if (networkAcc != null) loc.accuracy = networkAcc
    }

    private fun extractProvider(args: Array<Any?>?): String? {
        args ?: return null
        for (arg in args) {
            val s = arg as? String ?: continue
            if (s == "gps" || s == "network" || s == "fused" || s == "passive") return s
        }
        return null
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
    fun install(cl: ClassLoader) {
        val vendor = SystemServiceHooks.initializeFromBuild()
        runCatching { installMockLocationGrant(cl) }
            .onFailure { runCatching { XposedBridge.log("LocLab mockgrant: ${it.message}") } }
        runCatching { VpnHideHooks.install() }
            .onFailure { runCatching { XposedBridge.log("LocLab sysvpn: ${it.message}") } }

        val lmsCls = SystemServiceHooks.findClass(SystemComponent.LOCATION_MANAGER_SERVICE, cl, vendor)
        if (lmsCls != null) {
            installSystemHookProbe(lmsCls)
            val lastLocHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.read()
                    if (!cfg.locActive) return
                    val callingPkg = extractCallingPkg(param.args)
                    if (callingPkg != null && (callingPkg == LocLabXposedModule.SELF_PACKAGE || SystemServiceHooks.shouldExempt(callingPkg, vendor))) return
                    if (cfg.targetedPackages.isNotEmpty() && callingPkg != null && callingPkg !in cfg.targetedPackages) {
                        return
                    }
                    val existing = param.getResult() as? Location
                    if (existing != null) {
                        applySystemLocation(existing, cfg)
                    } else {
                        val provider = extractProvider(param.args) ?: "gps"
                        val fresh = LocationHooks.buildLocation(provider, cfg)
                        applySystemLocation(fresh, cfg)
                        param.setResult(fresh)
                    }
                }
            }
            runCatching { XposedBridge.hookAllMethods(lmsCls, "getLastLocation", lastLocHook) }
            runCatching { XposedBridge.hookAllMethods(lmsCls, "getLastKnownLocation", lastLocHook) }

            runCatching {
                XposedBridge.hookAllMethods(lmsCls, "reportLocation", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.read()
                        if (!cfg.locActive || cfg.targetedPackages.isNotEmpty()) return
                        val args = param.args ?: return
                        for (arg in args) {
                            when (arg) {
                                is Location -> applySystemLocation(arg, cfg)
                                null -> Unit
                                else -> if (arg.javaClass.name == "android.location.LocationResult") {
                                    val list = runCatching { XposedHelpers.callMethod(arg, "asList") as? List<*> }.getOrNull()
                                    list?.filterIsInstance<Location>()?.forEach { applySystemLocation(it, cfg) }
                                }
                            }
                        }
                    }
                })
            }

            runCatching { installGnssAndNmeaBlock(lmsCls, vendor) }
                .onFailure { runCatching { XposedBridge.log("LocLab sysgnss: ${it.message}") } }
        }

        val lpmCls = SystemServiceHooks.findClass(SystemComponent.LOCATION_PROVIDER_MANAGER, cl, vendor)
        if (lpmCls != null) {
            runCatching { installGpsPump(lpmCls, cl) }
                .onFailure { runCatching { XposedBridge.log("LocLab pump: ${it.message}") } }
            runCatching {
                XposedBridge.hookAllMethods(lpmCls, "onReportLocation", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.thisObject === gpsManager) lastGpsReportMs = SystemClock.elapsedRealtime()
                        if (param.thisObject === networkManager) lastNetworkReportMs = SystemClock.elapsedRealtime()
                        val cfg = XposedConfigReader.read()
                        if (!cfg.locActive || cfg.targetedPackages.isNotEmpty()) return
                        val args = param.args ?: return
                        for (arg in args) {
                            when (arg) {
                                is Location -> applySystemLocation(arg, cfg)
                                null -> Unit
                                else -> if (arg.javaClass.name == "android.location.LocationResult") {
                                    val list = runCatching { XposedHelpers.callMethod(arg, "asList") as? List<*> }.getOrNull()
                                    list?.filterIsInstance<Location>()?.forEach { applySystemLocation(it, cfg) }
                                }
                            }
                        }
                    }
                })
            }
            runCatching { installAcceptLocationChangeHooks(lpmCls, vendor) }
                .onFailure { runCatching { XposedBridge.log("LocLab accept: ${it.message}") } }
            runCatching {
                XposedBridge.hookAllMethods(lpmCls, "sendExtraCommand", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.read()
                        if (!cfg.locActive) return
                        val cmd = param.args.firstOrNull { it is String } as? String
                        val cmd2 = param.args.getOrNull(2) as? String
                        val effective = cmd2 ?: cmd
                        if (effective == "force_xtra_injection" || effective == "CMD_SHOW_GPS_TIPS_CONFIG") {
                            param.setResult(null)
                        }
                    }
                })
            }
        }

        runCatching { installWifiAndConnectivityHooks(cl, vendor) }
            .onFailure { runCatching { XposedBridge.log("LocLab sysnet: ${it.message}") } }

        runCatching { installTelephonyRegistryHooks(cl, vendor) }
            .onFailure { runCatching { XposedBridge.log("LocLab systel: ${it.message}") } }

        runCatching {
            AntiDetectionHooks.installSystemAppOps(
                classLoader = cl,
                isActive = { XposedConfigReader.read().locActive },
                isTargetPkg = { pkg ->
                    val cfg = XposedConfigReader.read()
                    pkg != LocLabXposedModule.SELF_PACKAGE &&
                        (cfg.targetedPackages.isEmpty() || pkg in cfg.targetedPackages)
                }
            )
        }
    }

    private fun installMockLocationGrant(cl: ClassLoader) {
        if (mockGrantHooked) return
        val helperCls = XposedHelpers.findClassIfExists(
            "com.android.server.location.injector.SystemAppOpsHelper", cl
        ) ?: return
        val op = resolveMockOp(cl)
        mockGrantHooked = true
        val grant = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val args = param.args ?: return
                if (args.size < 2 || args[0] != op || args[1] == null) return
                val pkg = runCatching { XposedHelpers.callMethod(args[1], "getPackageName") as? String }.getOrNull()
                if (pkg == LocLabXposedModule.SELF_PACKAGE) param.setResult(true)
            }
        }
        for (m in arrayOf("noteOp", "noteOpNoThrow", "checkOpNoThrow", "startOpNoThrow")) {
            runCatching { XposedBridge.hookAllMethods(helperCls, m, grant) }
        }
    }

    private fun resolveMockOp(cl: ClassLoader): Int {
        val aom = XposedHelpers.findClassIfExists("android.app.AppOpsManager", cl) ?: return 58
        return runCatching {
            aom.getDeclaredField("OP_MOCK_LOCATION").apply { isAccessible = true }.getInt(null)
        }.getOrElse {
            runCatching { XposedHelpers.callStaticMethod(aom, "strOpToOp", "android:mock_location") as? Int }.getOrNull() ?: 58
        }
    }

    private fun installGnssAndNmeaBlock(lmsCls: Class<*>, vendor: SystemHookVendor) {
        val deny = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.read()
                if (!cfg.locActive) return
                val uid = Binder.getCallingUid()
                val pkg = extractCallingPkg(param.args)
                if (!shouldSpoofSystemCaller(uid, pkg, cfg, vendor)) return
                val rt = (runCatching { XposedHelpers.getObjectField(param, "method") as? Method }.getOrNull())?.returnType ?: return
                when (rt) {
                    java.lang.Boolean.TYPE, java.lang.Boolean::class.java -> param.setResult(false)
                    Void.TYPE -> param.setResult(null)
                }
            }
        }
        val methods = arrayOf(
            "addGnssMeasurementsListener",
            "addGnssNavigationMessageListener",
            "addGnssBatchingCallback",
            "startGnssBatch",
            "addGnssAntennaInfoListener",
            "addNmeaListener",
            "registerGnssNmeaCallback"
        )
        for (m in methods) {
            runCatching { XposedBridge.hookAllMethods(lmsCls, m, deny) }
        }
    }

    private fun installAcceptLocationChangeHooks(lpmCls: Class<*>, vendor: SystemHookVendor) {
        val classes = LinkedHashSet<Class<*>>()
        runCatching { classes.addAll(lpmCls.declaredClasses) }
        for (innerName in arrayOf(
            "LocationRegistration",
            "LocationListenerRegistration",
            "LocationPendingIntentRegistration",
            "GetCurrentLocationListenerRegistration"
        )) {
            XposedHelpers.findClassIfExists("${lpmCls.name}\$$innerName", lpmCls.classLoader)?.let { classes.add(it) }
        }
        val acceptHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.read()
                if (!cfg.locActive) return
                val lr = param.args.getOrNull(0) ?: return
                if (lr.javaClass.name != "android.location.LocationResult") return
                val id = runCatching { XposedHelpers.callMethod(param.thisObject, "getIdentity") }.getOrNull() ?: return
                val pkg = runCatching { XposedHelpers.callMethod(id, "getPackageName") as? String }.getOrNull()
                val uid = runCatching { XposedHelpers.callMethod(id, "getUid") as? Int }.getOrNull() ?: -1
                if (!shouldSpoofSystemCaller(uid, pkg, cfg, vendor)) return
                val replaced = rewriteLocationResultCopy(lr, cfg) ?: return
                param.args[0] = replaced
            }
        }
        var count = 0
        for (inner in classes) {
            val hasAccept = runCatching {
                inner.declaredMethods.any { it.name == "acceptLocationChange" && !Modifier.isAbstract(it.modifiers) }
            }.getOrDefault(false)
            if (!hasAccept) continue
            runCatching {
                count += XposedBridge.hookAllMethods(inner, "acceptLocationChange", acceptHook).size
            }
        }
        if (count > 0) runCatching { XposedBridge.log("LocLab accept: hooked $count methods") }
    }

    private fun rewriteLocationResultCopy(lr: Any, cfg: BridgeConfig): Any? = runCatching {
        val origList = XposedHelpers.callMethod(lr, "asList") as? List<*> ?: return null
        val first = origList.firstOrNull() as? Location ?: return null
        val copy = Location(first)
        applySystemLocation(copy, cfg)
        runCatching {
            val create = locationResultCreate ?: lr.javaClass.getMethod("create", java.util.List::class.java).also {
                locationResultCreate = it
            }
            create.invoke(null, listOf(copy))
        }.getOrElse {
            XposedHelpers.callStaticMethod(lr.javaClass, "wrap", arrayOf(copy))
        }
    }.getOrNull()

    /**
     * 在 system_server 里拦截：
     * 1) WifiServiceImpl.getScanResults / getConnectionInfo
     * 2) ConnectivityService 位置脱敏方法（Android 12+ NetworkCapabilities.getTransportInfo() 泄露的 BSSID）
     * 加固银行 App 不能被 LSPosed 注入进程，只能从系统服务层面隔绝真实周边 Wi-Fi MAC，
     * 防止高德/百度 SDK 把真实路由器发给云端覆盖模拟 GPS。
     */
    private fun installWifiAndConnectivityHooks(cl: ClassLoader, vendor: SystemHookVendor) {
        val directWifi = SystemServiceHooks.findClass(SystemComponent.WIFI_SERVICE, cl, vendor)
        if (directWifi != null) hookWifiServiceClass(directWifi, vendor)

        val directConn = XposedHelpers.findClassIfExists("com.android.server.ConnectivityService", cl)
            ?: XposedHelpers.findClassIfExists("android.net.connectivity.com.android.server.ConnectivityService", cl)
        if (directConn != null) hookConnectivityServiceClass(directConn, vendor)

        if (wifiServiceHooked && connServiceHooked) return

        // Android 12+ 的 service-wifi.jar 与 service-connectivity.jar 均在独立 APEX ClassLoader 里加载。
        val smCls = XposedHelpers.findClassIfExists("android.os.ServiceManager", cl)
        if (smCls != null && !serviceManagerHooked) {
            serviceManagerHooked = true
            XposedBridge.hookAllMethods(smCls, "addService", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (wifiServiceHooked && connServiceHooked) return
                    val name = param.args.getOrNull(0) as? String ?: return
                    val service = param.args.getOrNull(1) ?: return
                    when (name) {
                        "wifi" -> if (!wifiServiceHooked) hookWifiServiceClass(service.javaClass, vendor)
                        "connectivity" -> if (!connServiceHooked) hookConnectivityServiceClass(service.javaClass, vendor)
                    }
                }
            })
        }

        // 兜底：部分 ROM 的 ConnectivityService 初始化器类名被 jarjar 改写，从 startService 返回值里按字段名定位。
        val ssmCls = XposedHelpers.findClassIfExists("com.android.server.SystemServiceManager", cl)
        if (ssmCls != null && !ssmHooked) {
            ssmHooked = true
            XposedBridge.hookAllMethods(ssmCls, "startService", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (connServiceHooked) return
                    var svc = param.getResult()
                    if (svc == null || !svc.javaClass.name.contains("ConnectivityServiceInitializer")) {
                        svc = param.args?.firstOrNull {
                            it != null && it.javaClass.name.contains("ConnectivityServiceInitializer")
                        } ?: return
                    }
                    val cs = findFieldBySimpleName(svc, "ConnectivityService") ?: return
                    hookConnectivityServiceClass(cs.javaClass, vendor)
                }
            })
        }
    }

    private fun findFieldBySimpleName(owner: Any, simpleName: String): Any? = runCatching {
        for (f in owner.javaClass.declaredFields) {
            f.isAccessible = true
            val v = runCatching { f.get(owner) }.getOrNull() ?: continue
            if (v.javaClass.simpleName == simpleName) return v
        }
        null
    }.getOrNull()

    private fun hookConnectivityServiceClass(connCls: Class<*>, vendor: SystemHookVendor) {
        if (connServiceHooked) return
        val maskHook = object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.throwable != null) return
                val orig = param.getResult() ?: return
                if (orig !is NetworkCapabilities) return
                val cfg = XposedConfigReader.read()
                if (!cfg.locActive && !cfg.wifiActive && !cfg.hideVpn) return
                val args = param.args ?: return
                var pkg: String? = null
                val ints = ArrayList<Int>(4)
                for (a in args) {
                    when (a) {
                        is String -> if (pkg == null) pkg = a
                        is Int -> ints.add(a)
                    }
                }
                // Android 12+: (nc, includeLocationSensitiveInfo, callerPid, callerUid, callerPkgName, tag)
                // Android 11:  (nc, callerUid, callerPkgName)
                val uid = when {
                    ints.size >= 2 -> ints[1]
                    ints.size == 1 -> ints[0]
                    else -> Binder.getCallingUid()
                }
                var updated: NetworkCapabilities? = null
                if ((cfg.locActive || cfg.wifiActive) &&
                    shouldSpoofSystemCaller(uid, pkg, cfg, vendor, requireWifiOrLoc = true)
                ) {
                    updated = maskNetworkCapabilities(orig, cfg)
                }
                if (VpnHideHooks.shouldHideVpnForUid(uid, cfg, pkg)) {
                    val baseNc = updated ?: orig
                    val vpnCleaned = VpnHideHooks.sanitizeNetworkCapabilities(baseNc)
                    if (vpnCleaned != null) updated = vpnCleaned
                }
                if (updated != null) param.setResult(updated)
            }
        }
        var count = 0
        for (m in arrayOf("createWithLocationInfoSanitizedIfNecessaryWhenParceled", "maybeSanitizeLocationInfoForCaller")) {
            runCatching { count += XposedBridge.hookAllMethods(connCls, m, maskHook).size }
        }
        if (count == 0) {
            runCatching {
                val names = LinkedHashSet<String>()
                for (m in connCls.declaredMethods) {
                    if (!m.name.lowercase(Locale.US).contains("sanitiz")) continue
                    if (!NetworkCapabilities::class.java.isAssignableFrom(m.returnType)) continue
                    if (m.parameterTypes.none { NetworkCapabilities::class.java.isAssignableFrom(it) }) continue
                    names.add(m.name)
                }
                for (name in names) {
                    runCatching {
                        count += XposedBridge.hookAllMethods(connCls, name, maskHook).size
                    }
                }
            }
        }
        if (count > 0) {
            connServiceHooked = true
            runCatching { XposedBridge.log("LocLab sysconn: hooked ${connCls.name} ($count methods)") }
        }
    }

    private fun maskNetworkCapabilities(nc: NetworkCapabilities, cfg: BridgeConfig): NetworkCapabilities? = runCatching {
        val ti = XposedHelpers.callMethod(nc, "getTransportInfo") ?: return null
        if (ti.javaClass.name != "android.net.wifi.WifiInfo") return null
        val fakeBssid = if (cfg.wifiActive) WifiHooks.effectiveBssid(cfg) else MASKED_BSSID
        val curBssid = runCatching { XposedHelpers.callMethod(ti, "getBSSID") as? String }.getOrNull()
        if (curBssid == null || curBssid == fakeBssid) return null
        val wifiCopy = copyWifiInfo(ti) ?: return null
        runCatching { XposedHelpers.callMethod(wifiCopy, "setBSSID", fakeBssid) }
        HookObjects.setFieldIfExists(wifiCopy, "mBSSID", fakeBssid)
        if (cfg.wifiActive) {
            HookObjects.setFieldIfExists(wifiCopy, "mFrequency", cfg.wifiFreq)
            HookObjects.setFieldIfExists(wifiCopy, "mRssi", cfg.wifiLevel)
        }
        val ncCopy = NetworkCapabilities::class.java.getConstructor(NetworkCapabilities::class.java).newInstance(nc)
        XposedHelpers.callMethod(ncCopy, "setTransportInfo", wifiCopy)
        ncCopy
    }.getOrNull()

    private fun installTelephonyRegistryHooks(cl: ClassLoader, vendor: SystemHookVendor) {
        if (telephonyRegistryHooked) return
        val trCls = XposedHelpers.findClassIfExists("com.android.server.TelephonyRegistry", cl) ?: return
        telephonyRegistryHooked = true

        val listenHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.read()
                if (!cfg.locActive) return
                val uid = Binder.getCallingUid()
                val pkg = extractCallingPkg(param.args)
                if (!shouldSpoofSystemCaller(uid, pkg, cfg, vendor)) return
                val args = param.args ?: return
                val idx = args.size - 2
                if (idx < 0) return
                when (val ev = args[idx]) {
                    is Int -> args[idx] = ev and (LISTEN_CELL_LOCATION or LISTEN_CELL_INFO).inv()
                    is IntArray -> args[idx] = ev.filter {
                        it != EVENT_CELL_LOCATION_CHANGED && it != EVENT_CELL_INFO_CHANGED
                    }.toIntArray()
                }
            }
        }
        for (m in arrayOf("listen", "listenForSubscriber", "listenWithEventList")) {
            runCatching { XposedBridge.hookAllMethods(trCls, m, listenHook) }
        }

        val noAccessHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.read()
                if (!cfg.locActive) return
                val record = param.args.getOrNull(0) ?: return
                val pkg = runCatching { XposedHelpers.getObjectField(record, "callingPackage") as? String }.getOrNull()
                val uid = (runCatching { XposedHelpers.getObjectField(record, "callerUid") as? Int }.getOrNull()) ?: -1
                if (shouldSpoofSystemCaller(uid, pkg, cfg, vendor)) {
                    param.setResult(false)
                }
            }
        }
        runCatching { XposedBridge.hookAllMethods(trCls, "checkFineLocationAccess", noAccessHook) }
        runCatching { XposedBridge.hookAllMethods(trCls, "checkCoarseLocationAccess", noAccessHook) }
        runCatching { XposedBridge.log("LocLab systel: hooked TelephonyRegistry") }
    }

    private fun shouldSpoofWifiForCaller(
        callingPkg: String?,
        cfg: BridgeConfig,
        vendor: SystemHookVendor
    ): Boolean = shouldSpoofSystemCaller(
        uid = Binder.getCallingUid(),
        callingPkg = callingPkg,
        cfg = cfg,
        vendor = vendor,
        requireWifiOrLoc = true
    )

    private fun hookWifiServiceClass(
        wifiCls: Class<*>,
        vendor: SystemHookVendor
    ) {
        if (wifiServiceHooked) return
        wifiServiceHooked = true
        runCatching { XposedBridge.log("LocLab syswifi: hooked ${wifiCls.name}") }

        runCatching {
            XposedBridge.hookAllMethods(wifiCls, "getScanResults", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val callingPkg = param.args.getOrNull(0) as? String
                    val cfg = XposedConfigReader.read()
                    if (!shouldSpoofWifiForCaller(callingPkg, cfg, vendor)) return
                    val orig = param.getResult() ?: return
                    if (orig is List<*>) {
                        param.setResult(WifiHooks.mockScanResults(cfg, orig))
                        return
                    }
                    // Android 12–15: com.android.wifi.x.com.android.modules.utils.ParceledListSlice
                    val getList = runCatching { orig.javaClass.getMethod("getList") }.getOrNull() ?: return
                    val origList = runCatching { getList.invoke(orig) }.getOrNull()
                    val mocked = WifiHooks.mockScanResults(cfg, origList)
                    val ctor = runCatching { orig.javaClass.getConstructor(java.util.List::class.java) }.getOrNull() ?: return
                    runCatching { param.setResult(ctor.newInstance(mocked)) }
                }
            })
        }

        runCatching {
            XposedBridge.hookAllMethods(wifiCls, "getConnectionInfo", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val callingPkg = param.args.getOrNull(0) as? String
                    val cfg = XposedConfigReader.read()
                    if (!shouldSpoofWifiForCaller(callingPkg, cfg, vendor)) return
                    val orig = param.getResult() ?: return
                    // 复制一份再改，绝不污染 system_server 里的共享 WifiInfo 对象。
                    val copy = copyWifiInfo(orig) ?: return
                    val fakeBssid = if (cfg.wifiActive) {
                        WifiHooks.effectiveBssid(cfg)
                    } else {
                        "02:00:00:00:00:00"
                    }
                    HookObjects.setFieldIfExists(copy, "mBSSID", fakeBssid)
                    if (cfg.wifiActive) {
                        HookObjects.setFieldIfExists(copy, "mFrequency", cfg.wifiFreq)
                        HookObjects.setFieldIfExists(copy, "mRssi", cfg.wifiLevel)
                    }
                    param.setResult(copy)
                }
            })
        }
    }

    private fun copyWifiInfo(orig: Any): Any? = runCatching {
        val ctor = orig.javaClass.getConstructor(orig.javaClass)
        ctor.newInstance(orig)
    }.getOrElse {
        runCatching {
            val p = android.os.Parcel.obtain()
            try {
                XposedHelpers.callMethod(orig, "writeToParcel", p, 0)
                p.setDataPosition(0)
                val creator = orig.javaClass.getField("CREATOR").get(null) as android.os.Parcelable.Creator<*>
                creator.createFromParcel(p)
            } finally {
                p.recycle()
            }
        }.getOrNull()
    }
}

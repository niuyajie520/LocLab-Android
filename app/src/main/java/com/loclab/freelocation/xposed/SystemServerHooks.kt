package com.loclab.freelocation.xposed

import android.location.Location
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import com.loclab.freelocation.xposed.vendor.SystemComponent
import com.loclab.freelocation.xposed.vendor.SystemServiceHooks
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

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
        val cfg = XposedConfigReader.read()
        if (!cfg.locActive || cfg.targetedPackages.isNotEmpty()) return
        if (cfg.lat == 0.0 && cfg.lng == 0.0) return
        val manager = gpsManager ?: return
        val mockable = XposedHelpers.getObjectField(manager, "mProvider") ?: return
        val real = XposedHelpers.getObjectField(mockable, "mRealProvider") ?: return
        val loc = LocationHooks.buildLocation("gps", cfg)
        LocationHooks.sanitizeAndApplySystemLocation(loc, cfg)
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
    fun install(cl: ClassLoader) {
        val vendor = SystemServiceHooks.initializeFromBuild()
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
                        LocationHooks.sanitizeAndApplySystemLocation(existing, cfg)
                    } else {
                        val fresh = LocationHooks.buildLocation("gps", cfg)
                        LocationHooks.sanitizeAndApplySystemLocation(fresh, cfg)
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
                                is Location -> LocationHooks.sanitizeAndApplySystemLocation(arg, cfg)
                                null -> Unit
                                else -> if (arg.javaClass.name == "android.location.LocationResult") {
                                    val list = runCatching { XposedHelpers.callMethod(arg, "asList") as? List<*> }.getOrNull()
                                    list?.filterIsInstance<Location>()?.forEach { LocationHooks.sanitizeAndApplySystemLocation(it, cfg) }
                                }
                            }
                        }
                    }
                })
            }
        }

        val lpmCls = SystemServiceHooks.findClass(SystemComponent.LOCATION_PROVIDER_MANAGER, cl, vendor)
        if (lpmCls != null) {
            runCatching { installGpsPump(lpmCls, cl) }
                .onFailure { runCatching { XposedBridge.log("LocLab pump: ${it.message}") } }
            runCatching {
                XposedBridge.hookAllMethods(lpmCls, "onReportLocation", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (param.thisObject === gpsManager) lastGpsReportMs = SystemClock.elapsedRealtime()
                        val cfg = XposedConfigReader.read()
                        if (!cfg.locActive || cfg.targetedPackages.isNotEmpty()) return
                        val args = param.args ?: return
                        for (arg in args) {
                            when (arg) {
                                is Location -> LocationHooks.sanitizeAndApplySystemLocation(arg, cfg)
                                null -> Unit
                                else -> if (arg.javaClass.name == "android.location.LocationResult") {
                                    val list = runCatching { XposedHelpers.callMethod(arg, "asList") as? List<*> }.getOrNull()
                                    list?.filterIsInstance<Location>()?.forEach { LocationHooks.sanitizeAndApplySystemLocation(it, cfg) }
                                }
                            }
                        }
                    }
                })
            }
        }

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
}

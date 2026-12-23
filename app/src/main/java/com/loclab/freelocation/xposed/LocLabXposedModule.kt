package com.loclab.freelocation.xposed

import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * LSPosed / Vector 模块入口（见 assets/xposed_init）。只负责按进程分发：
 * - 本 App：让 [LocLabXposedStatus.isModuleActive] 返回 true；
 * - system_server（`android`）：[SystemServerHooks]；
 * - 其他作用域 App：定位、Wi‑Fi、GNSS、基站/SIM、传感器、蓝牙各组 Hook，彼此独立，一组失败不影响其他组。
 */
class LocLabXposedModule : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName ?: return
        val cl = lpparam.classLoader

        if (pkg == SELF_PACKAGE) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    STATUS_CLASS,
                    cl,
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

        if (pkg == "android" || pkg == "system") {
            inCoreProcess = true
            guarded("sys") { SystemServerHooks.install(cl) }
            return
        }

        if (pkg == "com.android.phone") {
            inCoreProcess = true
            guarded("phone") { PhoneServiceHooks.install(cl) }
            return
        }

        // 系统核心进程里的其他包（com.android.location.fused 等）：不装任何普通 App 的 Hook
        if (inCoreProcess || InjectionPolicy.isCoreProcess(lpparam.processName)) return

        // 会自检闪退的 App：进程内什么都不装，只靠系统框架那一层
        if (!InjectionPolicy.allowsInProcessHooks(pkg)) return

        guarded("model") { DeviceModelHooks.install(pkg) }
        guarded("loc") { LocationHooks.install(pkg, cl) }
        guarded("wifi") { WifiHooks.install(pkg, cl) }
        guarded("gnss") { GnssAndSensorHooks.installGnss(pkg, cl) }
        guarded("cell") { CellAndSimHooks.install(pkg, cl) }
        guarded("step") { GnssAndSensorHooks.installSensors(pkg, cl) }
        guarded("pump") { StepEventPump.install(pkg, cl) }
        guarded("bt") { BluetoothHooks.install(pkg, cl) }
        guarded("antidetect") {
            AntiDetectionHooks.installAppLevel(cl) {
                XposedConfigReader.forPackage(pkg)?.locActive == true
            }
        }
        guarded("mapsdk") {
            val state: () -> ChinaMapSdkHooks.MapSdkSpoofState? = state@{
                val cfg = XposedConfigReader.forPackage(pkg) ?: return@state null
                ChinaMapSdkHooks.MapSdkSpoofState(
                    active = cfg.locActive,
                    wgsLat = cfg.lat,
                    wgsLng = cfg.lng,
                    altitude = cfg.alt,
                    accuracy = cfg.accuracy,
                    speedMps = cfg.speed,
                    bearingDeg = cfg.bearing
                )
            }
            ChinaMapSdkHooks.installAll(cl, state)
            // 加固 App 的地图 SDK 类此时还没释放，等 Application 启动后补装
            LateClassLoaderHook.install { late -> ChinaMapSdkHooks.installAll(late, state) }
        }
    }

    /** 当前进程是 system_server 或 com.android.phone；每个进程各有一份模块实例。 */
    @Volatile private var inCoreProcess = false

    private inline fun guarded(tag: String, block: () -> Unit) {
        runCatching(block).onFailure { e -> runCatching { XposedBridge.log("LocLab $tag: ${e.message}") } }
    }

    companion object {
        const val SELF_PACKAGE = "com.loclab.freelocation"
        const val STATUS_CLASS = "com.loclab.freelocation.xposed.LocLabXposedStatus"
    }
}

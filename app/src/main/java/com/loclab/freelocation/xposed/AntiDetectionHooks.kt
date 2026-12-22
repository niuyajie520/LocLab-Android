package com.loclab.freelocation.xposed

import android.content.ContentResolver
import com.loclab.freelocation.xposed.vendor.SystemComponent
import com.loclab.freelocation.xposed.vendor.SystemServiceHooks
import com.loclab.freelocation.xposed.vendor.VendorRegistry
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers

/**
 * ART-safe anti-detection hooks (Xposed API 82).
 *
 * Intentionally avoids hooking `ClassLoader.loadClass`, `Class.forName`, or
 * `Throwable.getStackTrace` which cause deadlocks/ANRs on Android 14–16 ART.
 */
object AntiDetectionHooks {

    private const val OP_MOCK_LOCATION_CODE = 58
    private const val MODE_IGNORED = 1

    private val APPOPS_METHODS = arrayOf(
        "checkOp",
        "checkOpNoThrow",
        "unsafeCheckOpNoThrow",
        "noteOp",
        "noteOpNoThrow",
        "noteProxyOp",
        "noteProxyOpNoThrow"
    )

    private val MOCK_OP_NAMES = setOf("android:mock_location", "mock_location")
    private val MOCK_SETTING_KEYS = setOf("mock_location", "allow_mock_location")

    fun installAppLevel(classLoader: ClassLoader, isActive: () -> Boolean) {
        installAppOpsManager(classLoader, isActive)
        installSettingsSecure(classLoader, isActive)
    }

    private fun installAppOpsManager(classLoader: ClassLoader, isActive: () -> Boolean) {
        val cls = XposedHelpers.findClassIfExists("android.app.AppOpsManager", classLoader) ?: return
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isActive()) return
                val opArg = param.args.getOrNull(0)
                if (isMockOp(opArg)) {
                    param.setResult(MODE_IGNORED)
                }
            }
        }
        for (method in APPOPS_METHODS) {
            runCatching { XposedBridge.hookAllMethods(cls, method, hook) }
        }
    }

    private fun installSettingsSecure(classLoader: ClassLoader, isActive: () -> Boolean) {
        val clsName = "android.provider.Settings\$Secure"
        runCatching {
            XposedHelpers.findAndHookMethod(
                clsName,
                classLoader,
                "getInt",
                ContentResolver::class.java,
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isActive()) return
                        val key = param.args.getOrNull(1) as? String ?: return
                        if (key in MOCK_SETTING_KEYS) param.setResult(0)
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                clsName,
                classLoader,
                "getInt",
                ContentResolver::class.java,
                String::class.java,
                Int::class.javaPrimitiveType,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isActive()) return
                        val key = param.args.getOrNull(1) as? String ?: return
                        if (key in MOCK_SETTING_KEYS) param.setResult(0)
                    }
                }
            )
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                clsName,
                classLoader,
                "getString",
                ContentResolver::class.java,
                String::class.java,
                object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!isActive()) return
                        val key = param.args.getOrNull(1) as? String ?: return
                        if (key in MOCK_SETTING_KEYS) param.setResult("0")
                    }
                }
            )
        }
    }

    /**
     * Installs `AppOpsService` hook inside `system_server` to hide `OP_MOCK_LOCATION`
     * only for explicit targeted (non-exempt) packages. Calls without a package argument
     * (e.g. uid-only system / `addTestProvider` checks) are left untouched.
     */
    fun installSystemAppOps(
        classLoader: ClassLoader,
        isActive: () -> Boolean,
        isTargetPkg: (String) -> Boolean
    ): Boolean {
        val vendor = VendorRegistry.active
        val serviceClass = SystemServiceHooks.findClass(SystemComponent.APPOPS_SERVICE, classLoader, vendor)
            ?: return false
        val exempt = VendorRegistry.exemptPackages(vendor)
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!isActive()) return
                val opArg = param.args.getOrNull(0)
                if (!isMockOp(opArg)) return
                val pkgArg = param.args.firstOrNull {
                    it is String && it.contains('.') && it !in MOCK_OP_NAMES
                } as? String ?: return
                if (pkgArg == LocLabXposedModule.SELF_PACKAGE || pkgArg in exempt || !isTargetPkg(pkgArg)) {
                    return
                }
                param.setResult(MODE_IGNORED)
            }
        }
        for (method in APPOPS_METHODS) {
            runCatching { XposedBridge.hookAllMethods(serviceClass, method, hook) }
        }
        return true
    }

    private fun isMockOp(opArg: Any?): Boolean = when (opArg) {
        OP_MOCK_LOCATION_CODE -> true
        is String -> opArg in MOCK_OP_NAMES
        else -> false
    }
}

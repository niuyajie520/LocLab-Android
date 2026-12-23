package com.loclab.freelocation.xposed

import android.os.Build
import android.provider.Settings
import com.loclab.freelocation.device.DevicePolicy
import com.loclab.freelocation.device.DeviceProfile
import com.loclab.freelocation.device.DeviceProfileStore
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge

/**
 * 机型伪装：进程启动时把 [Build] 里的型号、品牌换掉，并让 SystemProperties 读到一致的值。
 * 只在启动时读一次配置，换机型后要重开目标 App。
 */
internal object DeviceModelHooks {

    private const val SETTINGS_PACKAGE = "com.android.settings"

    fun install(pkg: String) {
        if (!DevicePolicy.canSpoof(pkg)) return
        val prefs = XSharedPreferences(LocLabXposedModule.SELF_PACKAGE, DeviceProfileStore.PREFS_NAME)
        val saved = DeviceProfileStore.read { prefs.getString(it, null) } ?: return
        val inSettings = pkg == SETTINGS_PACKAGE
        // 「关于手机」只会显示 Build.MODEL，给它市场名才看得懂；别的 App 要的是型号代码
        val profile = if (inSettings) saved.copy(model = saved.name) else saved

        if (inSettings) hookDeviceName(realModel = Build.MODEL, shown = profile.name)
        setBuildFields(profile)
        hookSystemProperties(profile.systemProperties())
    }

    private fun setBuildFields(p: DeviceProfile) {
        mapOf(
            "MODEL" to p.model,
            "BRAND" to p.brand,
            "MANUFACTURER" to p.manufacturer,
            "DEVICE" to p.device,
            "PRODUCT" to p.device,
        ).forEach { (field, value) ->
            runCatching {
                Build::class.java.getDeclaredField(field).apply { isAccessible = true }.set(null, value)
            }.onFailure { XposedBridge.log("LocLab model: Build.$field ${it.message}") }
        }
    }

    private fun hookSystemProperties(values: Map<String, String>) {
        val hook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val key = param.args.getOrNull(0) as? String ?: return
                val v = values[key] ?: return
                // 空值表示这个品牌没有这个属性，按没设置处理
                param.setResult(v.ifEmpty { param.args.getOrNull(1) as? String ?: "" })
            }
        }
        XposedBridge.hookAllMethods(Class.forName("android.os.SystemProperties"), "get", hook)
    }

    /** 「关于手机」顶上的设备名存在系统设置里，默认就是真实型号；用户自己起过名字的不动。 */
    private fun hookDeviceName(realModel: String?, shown: String) {
        XposedBridge.hookAllMethods(Settings.Global::class.java, "getString", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                if (param.args.getOrNull(1) == Settings.Global.DEVICE_NAME && param.getResult() == realModel) param.setResult(shown)
            }
        })
    }
}

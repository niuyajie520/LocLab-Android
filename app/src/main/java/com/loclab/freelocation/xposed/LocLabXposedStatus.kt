package com.loclab.freelocation.xposed

import android.content.Context
import android.location.LocationManager

object LocLabXposedStatus {
    const val BRIDGE_PREFS_NAME = "loclab_xposed_bridge"
    const val ROOT_CONFIG_PATH = "/data/local/tmp/loclab_root_config.json"

    /** 不存在的定位源名字；只有 system_server 里装了 LocLab 钩子，查询它才会得到 true。 */
    const val PROBE_PROVIDER = "loclab_probe"

    // Non-constant backing field prevents R8 from constant-folding isModuleActive() to false.
    @Volatile
    private var defaultActive: Boolean = false

    /** 模块是否加载进了 LocLab 自己的进程（只说明 LSPosed/Vector 认到了模块，不代表作用域配好了）。 */
    @JvmStatic
    fun isModuleActive(): Boolean = defaultActive

    /**
     * 系统框架（system_server）是否已注入 LocLab。作用域里没勾「系统框架」时为 false，
     * 这时高德、钉钉等会忽略模拟位置、改用自己的 Wi‑Fi/基站定位。
     */
    @JvmStatic
    fun isSystemHookActive(context: Context): Boolean = runCatching {
        val lm = context.applicationContext.getSystemService(LocationManager::class.java)
        lm?.isProviderEnabled(PROBE_PROVIDER) == true
    }.getOrDefault(false)
}

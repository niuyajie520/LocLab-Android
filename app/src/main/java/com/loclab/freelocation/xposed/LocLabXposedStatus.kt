package com.loclab.freelocation.xposed

object LocLabXposedStatus {
    const val BRIDGE_PREFS_NAME = "loclab_xposed_bridge"
    const val ROOT_CONFIG_PATH = "/data/local/tmp/loclab_root_config.json"

    // Non-constant backing field prevents R8 from constant-folding isModuleActive() to false.
    @Volatile
    private var defaultActive: Boolean = false

    @JvmStatic
    fun isModuleActive(): Boolean = defaultActive
}

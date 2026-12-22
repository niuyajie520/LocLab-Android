package com.loclab.freelocation.xposed

import de.robv.android.xposed.XSharedPreferences
import org.json.JSONObject
import java.io.File

/**
 * Xposed 侧读取 App 写下的模拟配置：优先 LSPosed 的 XSharedPreferences，读不到再读 root 模式写的 JSON。
 * 每个进程一份缓存，250 ms 内重复读取直接用缓存，避免在高频 Hook 里反复读文件。
 */
internal data class BridgeConfig(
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

internal object XposedConfigReader {

    @Volatile private var prefs: XSharedPreferences? = null
    @Volatile private var lastReloadMs: Long = 0L
    @Volatile private var cachedCfg: BridgeConfig = BridgeConfig()

    /** 当前配置（不考虑目标 App 过滤）。 */
    fun read(): BridgeConfig {
        val now = System.currentTimeMillis()
        if (now - lastReloadMs >= 250L) {
            lastReloadMs = now
            val loaded = runCatching { readFromXSharedPrefs() }.getOrNull()
                ?: runCatching { readFromJsonFile() }.getOrNull()
            if (loaded != null) cachedCfg = loaded
        }
        return cachedCfg
    }

    /** 当前进程 [pkg] 应该生效的配置；设置了目标 App 且不包含它时返回 null。 */
    fun forPackage(pkg: String): BridgeConfig? {
        val cfg = read()
        if (cfg.targetedPackages.isNotEmpty() && pkg !in cfg.targetedPackages) {
            return null
        }
        return cfg
    }

    private fun readFromXSharedPrefs(): BridgeConfig? {
        val p = prefs ?: XSharedPreferences(LocLabXposedModule.SELF_PACKAGE, LocLabXposedStatus.BRIDGE_PREFS_NAME).also { prefs = it }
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
        val f = File(LocLabXposedStatus.ROOT_CONFIG_PATH)
        if (!f.exists() || !f.canRead()) return null
        return RootConfigCodec.parse(f.readText(Charsets.UTF_8))
    }
}

/** root 模式下 App 写给 Xposed 的 `loclab_root_config.json`。纯 JVM，不依赖 Xposed 类，便于单测。 */
internal object RootConfigCodec {

    fun parse(text: String): BridgeConfig {
        val root = JSONObject(text)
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
}

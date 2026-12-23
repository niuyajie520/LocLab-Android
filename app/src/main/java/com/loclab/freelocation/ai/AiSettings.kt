package com.loclab.freelocation.ai

import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.R
import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.util.DiagnosticLogger
import com.loclab.freelocation.util.LocaleContext
import java.util.Locale

/** 一个 AI 能看到的设置项。标题和选项文字直接用设置页的资源，两边不会对不上。 */
class SettingSpec(
    val key: String,
    @StringRes val title: Int,
    val type: Type,
    val default: String,
    val risk: ToolRisk = ToolRisk.SAFE,
    @ArrayRes val entries: Int = 0,
    @ArrayRes val values: Int = 0,
    val range: ClosedFloatingPointRange<Double>? = null,
    /** 给模型看的补充说明，标题说不清时才写。 */
    val hint: String = "",
) {
    enum class Type { BOOL, CHOICE, NUMBER, TEXT, SECRET }

    /** 把模型给的值校验成要存的字符串；不合法抛 IllegalArgumentException，说明允许什么。 */
    fun parse(raw: String, choices: List<String>): String {
        val v = raw.trim()
        return when (type) {
            Type.BOOL -> when (v.lowercase(Locale.ROOT)) {
                "true", "on", "1" -> "true"
                "false", "off", "0" -> "false"
                else -> throw IllegalArgumentException("$key 只能是 true 或 false")
            }
            Type.CHOICE -> choices.firstOrNull { it.equals(v, ignoreCase = true) }
                ?: throw IllegalArgumentException("$key 只能是 ${choices.joinToString(" / ")}")
            Type.NUMBER -> {
                val n = v.toDoubleOrNull()?.takeIf { it.isFinite() } ?: throw IllegalArgumentException("$key 要填数字")
                range?.let { require(n in it) { "$key 的范围是 ${num(it.start)}–${num(it.endInclusive)}" } }
                num(n)
            }
            Type.TEXT, Type.SECRET -> v
        }
    }

    companion object {
        /** 整数不带小数点：很多设置按整数解析，"500.0" 会读不出来。 */
        fun num(n: Double): String = if (n == Math.floor(n)) n.toLong().toString() else n.toString()
    }
}

/** 设置项注册表 + 读写。改动后的联动和设置页一致。 */
object AiSettings {

    const val ROUTE_SPEED = "route_speed_kmh"
    const val JOYSTICK_SPEED = "joystick_speed_kmh"

    private fun bool(key: String, title: Int, default: Boolean, risk: ToolRisk = ToolRisk.SAFE, hint: String = "") =
        SettingSpec(key, title, SettingSpec.Type.BOOL, default.toString(), risk, hint = hint)

    private fun choice(key: String, title: Int, default: String, entries: Int, values: Int, hint: String = "") =
        SettingSpec(key, title, SettingSpec.Type.CHOICE, default, entries = entries, values = values, hint = hint)

    private fun number(key: String, title: Int, default: String, range: ClosedFloatingPointRange<Double>, risk: ToolRisk = ToolRisk.SAFE, hint: String = "") =
        SettingSpec(key, title, SettingSpec.Type.NUMBER, default, risk, range = range, hint = hint)

    val all: List<SettingSpec> = listOf(
        choice(LocLabPrefs.KEY_LANGUAGE, R.string.pref_language, "auto", R.array.language_entries, R.array.language_values),
        choice(LocLabPrefs.KEY_THEME_MODE, R.string.pref_theme, "system", R.array.theme_entries, R.array.theme_values),
        choice(LocLabPrefs.KEY_APP_SKIN, R.string.pref_skin, LocLabPrefs.SKIN_CLASSIC, R.array.skin_entries, R.array.skin_values),
        // 调小以后，下次存位置时超出的旧记录会被直接清掉
        number(LocLabPrefs.KEY_HISTORY_SIZE, R.string.pref_history_size, "100", 1.0..300.0, ToolRisk.RISKY, "调小后超出的旧记录会被清掉"),
        choice(LocLabPrefs.KEY_DEFAULT_MAP, R.string.pref_default_map, LocLabPrefs.MAP_AUTO, R.array.map_entries, R.array.map_values),
        SettingSpec(LocLabPrefs.KEY_CUSTOM_TILE_URL, R.string.pref_custom_tile, SettingSpec.Type.TEXT, "", ToolRisk.RISKY,
            hint = "default_map=custom 时使用；看地图时会访问这个网址"),
        choice(LocLabPrefs.KEY_COORD_SYSTEM, R.string.pref_coord_system, "wgs84", R.array.coord_entries, R.array.coord_values, "手动输入坐标时的默认坐标系"),
        SettingSpec(LocLabPrefs.KEY_AMAP_WEB_KEY, R.string.pref_amap_web_key, SettingSpec.Type.SECRET, "", ToolRisk.RISKY),
        number(LocLabPrefs.KEY_MOCK_INTERVAL, R.string.pref_interval, "500", 100.0..5000.0, hint = "毫秒"),
        number(LocLabPrefs.KEY_MOCK_ACCURACY, R.string.pref_accuracy, "1.2", 0.5..100.0, hint = "米"),
        bool(LocLabPrefs.KEY_MOCK_DRIFT, R.string.pref_drift, true),
        bool(LocLabPrefs.KEY_MOCK_GPS_SIGNAL_ROOT, R.string.pref_gps_signal_root, true),
        bool(LocLabPrefs.KEY_ALLOW_GPS_SEARCH_NOROOT, R.string.pref_allow_gps_search, false),
        bool(LocLabPrefs.KEY_BOOT_AUTO_RESTORE, R.string.pref_boot_restore, false),
        bool(LocLabPrefs.KEY_EXTERNAL_API, R.string.pref_external_api, false, ToolRisk.RISKY, "打开后别的 App 也能控制模拟"),
        choice(LocLabPrefs.KEY_CHINA_CELL_CARRIER, R.string.pref_china_carrier, "cmcc", R.array.china_carrier_entries, R.array.china_carrier_values),
        bool(LocLabPrefs.KEY_MOCK_SIM_ROOT, R.string.pref_mock_sim_root, false, ToolRisk.RISKY),
        bool(LocLabPrefs.KEY_MOCK_BAROMETER, R.string.pref_mock_barometer, false),
        bool(LocLabPrefs.KEY_MOCK_ACCEL, R.string.pref_mock_accel, false),
        choice(LocLabPrefs.KEY_ACCEL_POSE, R.string.pref_accel_pose, "handheld", R.array.accel_pose_entries, R.array.accel_pose_values),
        bool(LocLabPrefs.KEY_MOCK_BLUETOOTH, R.string.pref_mock_bluetooth, false),
        bool(LocLabPrefs.KEY_HIDE_VPN, R.string.pref_hide_vpn, false, ToolRisk.RISKY),
        bool(LocLabPrefs.KEY_STEPS_DAILY_RESET, R.string.pref_steps_reset, false),
        number(LocLabPrefs.KEY_SYS_READY_TIME, R.string.pref_sys_ready_time, "180000", 0.0..600000.0, ToolRisk.RISKY, "毫秒"),
        bool(LocLabPrefs.KEY_SELINUX_AUTO_ENFORCING, R.string.pref_selinux_auto, true, ToolRisk.RISKY),
        bool(LocLabPrefs.KEY_PURE_LSP_STEALTH, R.string.pref_pure_lsp, true, ToolRisk.RISKY),
        bool(LocLabPrefs.KEY_XPOSED_COMPAT, R.string.pref_xposed_compat, false, ToolRisk.RISKY),
        bool(LocLabPrefs.KEY_LOGCAT_ENABLED, R.string.pref_logcat, false),
        bool(LocLabPrefs.KEY_X86_ABI_ROOT, R.string.pref_x86_abi, false, ToolRisk.RISKY),
        bool(LocLabPrefs.KEY_AUTO_UPDATE_CHECK, R.string.pref_auto_update, true),
        // 这三项不在设置页，在路线页和摇杆上
        number(ROUTE_SPEED, R.string.ai_setting_route_speed, "18", 1.8..360.0, hint = "km/h"),
        number(JOYSTICK_SPEED, R.string.ai_setting_joystick_speed, "18", 1.8..180.0, hint = "km/h"),
        bool(LocLabPrefs.KEY_ROUTE_REPEAT, R.string.ai_setting_route_repeat, false),
    )

    private val byKey = all.associateBy { it.key }

    fun find(key: String): SettingSpec? = byKey[key]

    fun title(app: LocLabApp, spec: SettingSpec): String = LocaleContext.wrap(app).getString(spec.title)

    fun choices(app: LocLabApp, spec: SettingSpec): List<String> =
        if (spec.values == 0) emptyList() else app.resources.getStringArray(spec.values).toList()

    /** 当前值。密钥类只说填没填，内容不给模型。 */
    fun current(app: LocLabApp, spec: SettingSpec): String {
        val p = app.prefs
        return when (spec.key) {
            LocLabPrefs.KEY_LANGUAGE -> app.currentLanguage()
            LocLabPrefs.KEY_DEFAULT_MAP -> p.defaultMapSetting
            ROUTE_SPEED -> SettingSpec.num(Math.round(p.routeSpeedMps * 36.0) / 10.0)
            JOYSTICK_SPEED -> SettingSpec.num(Math.round(p.joystickSpeedMps * 36.0) / 10.0)
            else -> when (spec.type) {
                SettingSpec.Type.BOOL -> p.raw.getBoolean(spec.key, spec.default.toBoolean()).toString()
                SettingSpec.Type.SECRET -> if (p.raw.getString(spec.key, "").isNullOrBlank()) "未填写" else "已填写"
                else -> p.raw.getString(spec.key, spec.default) ?: spec.default
            }
        }
    }

    /** 真正存着的值，用来撤销；不给模型看。 */
    fun stored(app: LocLabApp, spec: SettingSpec): String =
        if (spec.type == SettingSpec.Type.SECRET) app.prefs.raw.getString(spec.key, "").orEmpty() else current(app, spec)

    /** 密钥只露最后 4 位，够用户核对就行。 */
    fun mask(secret: String): String = when {
        secret.isBlank() -> "未填写"
        secret.length < 8 -> "••••"
        else -> "••••" + secret.takeLast(4)
    }

    /** 给人看的值：深色、开 / 关，而不是 dark、true。 */
    fun display(app: LocLabApp, spec: SettingSpec, value: String): String = when (spec.type) {
        SettingSpec.Type.BOOL -> if (value == "true") "开" else "关"
        SettingSpec.Type.CHOICE -> {
            val i = choices(app, spec).indexOf(value)
            LocaleContext.wrap(app).resources.getStringArray(spec.entries).getOrNull(i) ?: value
        }
        SettingSpec.Type.SECRET -> mask(value)
        else -> value.ifBlank { "空" }
    }

    /** 写入并做和设置页一样的联动；要在主线程调用。返回 true 表示界面需要重建才能看到效果。 */
    fun apply(app: LocLabApp, spec: SettingSpec, value: String): Boolean {
        val p = app.prefs
        when (spec.key) {
            LocLabPrefs.KEY_LANGUAGE -> app.applyLanguage(value)
            LocLabPrefs.KEY_THEME_MODE -> { p.themeMode = value; app.applyTheme(value) }
            LocLabPrefs.KEY_APP_SKIN -> { p.appSkin = value; return true }
            LocLabPrefs.KEY_DEFAULT_MAP -> p.defaultMapSetting = value
            ROUTE_SPEED -> p.routeSpeedMps = (value.toDouble() / 3.6).toFloat()
            JOYSTICK_SPEED -> p.joystickSpeedMps = (value.toDouble() / 3.6).toFloat()
            else -> {
                val e = p.raw.edit()
                if (spec.type == SettingSpec.Type.BOOL) e.putBoolean(spec.key, value.toBoolean()) else e.putString(spec.key, value)
                e.apply()
            }
        }
        when (spec.key) {
            LocLabPrefs.KEY_MOCK_BAROMETER, LocLabPrefs.KEY_MOCK_BLUETOOTH, LocLabPrefs.KEY_MOCK_ACCEL,
            LocLabPrefs.KEY_HIDE_VPN, LocLabPrefs.KEY_ACCEL_POSE, LocLabPrefs.KEY_CHINA_CELL_CARRIER -> app.controller.onCellConfigChanged()
            LocLabPrefs.KEY_LOGCAT_ENABLED -> if (value.toBoolean()) DiagnosticLogger.start(app) else DiagnosticLogger.stop()
        }
        return false
    }
}

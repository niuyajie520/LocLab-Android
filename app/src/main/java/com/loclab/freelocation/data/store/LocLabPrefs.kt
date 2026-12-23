package com.loclab.freelocation.data.store

import android.content.Context
import android.content.SharedPreferences
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.run.CampusRunPlan
import com.loclab.freelocation.util.CoordSystem

class LocLabPrefs(context: Context) {

    private val appContext: Context = context.applicationContext

    val raw: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var runMode: RunMode?
        get() = RunMode.fromPref(raw.getString(KEY_RUN_MODE, null))
        set(value) {
            raw.edit().putString(KEY_RUN_MODE, value?.prefValue).apply()
        }

    var authRememberedNoRoot: Boolean
        get() = raw.getBoolean(KEY_AUTH_REMEMBERED_NOROOT, false)
        set(value) = raw.edit().putBoolean(KEY_AUTH_REMEMBERED_NOROOT, value).apply()

    var defaultLanguage: String
        get() = raw.getString(KEY_LANGUAGE, "auto") ?: "auto"
        set(value) = raw.edit().putString(KEY_LANGUAGE, value).apply()

    /** 语言已交给 AppCompat 保存（2.0 迁移标记）。 */
    var languageMigrated: Boolean
        get() = raw.getBoolean(KEY_LANGUAGE_MIGRATED, false)
        set(value) = raw.edit().putBoolean(KEY_LANGUAGE_MIGRATED, value).apply()

    var themeMode: String
        get() = raw.getString(KEY_THEME_MODE, "system") ?: "system"
        set(value) = raw.edit().putString(KEY_THEME_MODE, value).apply()

    var appSkin: String
        get() = raw.getString(KEY_APP_SKIN, SKIN_CLASSIC) ?: SKIN_CLASSIC
        set(value) = raw.edit().putString(KEY_APP_SKIN, value).apply()

    /** 设置里选的值，可能是 "auto"（国内高德、国外谷歌）。设置页和图层选择用它。 */
    var defaultMapSetting: String
        get() {
            // 一次性迁移：老版本默认存的是 google_vec，改成智能默认
            if (!raw.getBoolean(KEY_MAP_AUTO_MIGRATED, false)) {
                val old = raw.getString(KEY_DEFAULT_MAP, null)
                raw.edit().apply {
                    if (old == null || old == "google_vec") putString(KEY_DEFAULT_MAP, MAP_AUTO)
                    putBoolean(KEY_MAP_AUTO_MIGRATED, true)
                }.apply()
            }
            return when (val v = raw.getString(KEY_DEFAULT_MAP, null)) {
                null -> MAP_AUTO
                "carto_voyager" -> "esri_sat"
                else -> v
            }
        }
        set(value) = raw.edit().putString(KEY_DEFAULT_MAP, value).putBoolean(KEY_MAP_AUTO_MIGRATED, true).apply()

    /** 实际使用的图层：auto 时中国大陆用高德矢量，其他地区用谷歌。 */
    var defaultMap: String
        get() {
            val v = defaultMapSetting
            return if (v == MAP_AUTO) (if (MapRegion.isMainlandChina(appContext)) "amap_vec" else "google_vec") else v
        }
        set(value) { defaultMapSetting = value }

    var customTileUrl: String
        get() = raw.getString(KEY_CUSTOM_TILE_URL, "") ?: ""
        set(value) = raw.edit().putString(KEY_CUSTOM_TILE_URL, value.trim()).apply()

    var amapWebKey: String
        get() = raw.getString(KEY_AMAP_WEB_KEY, "") ?: ""
        set(value) = raw.edit().putString(KEY_AMAP_WEB_KEY, value.trim()).apply()

    var coordSystem: CoordSystem
        get() = CoordSystem.fromPref(raw.getString(KEY_COORD_SYSTEM, "wgs84"))
        set(value) = raw.edit().putString(KEY_COORD_SYSTEM, value.prefValue).apply()

    var pureLspStealth: Boolean
        get() = raw.getBoolean(KEY_PURE_LSP_STEALTH, true)
        set(value) = raw.edit().putBoolean(KEY_PURE_LSP_STEALTH, value).apply()

    var mockIntervalMs: Long
        get() {
            val v = raw.getString(KEY_MOCK_INTERVAL, "500")?.toLongOrNull() ?: 500L
            return v.coerceIn(100L, 5000L)
        }
        set(value) = raw.edit().putString(KEY_MOCK_INTERVAL, value.coerceIn(100L, 5000L).toString()).apply()

    var mockGpsAccuracy: Float
        get() {
            val v = raw.getString(KEY_MOCK_ACCURACY, "1.2")?.toFloatOrNull() ?: 1.2f
            return v.coerceIn(0.5f, 100f)
        }
        set(value) = raw.edit().putString(KEY_MOCK_ACCURACY, value.toString()).apply()

    var mockGpsDrift: Boolean
        get() = raw.getBoolean(KEY_MOCK_DRIFT, true)
        set(value) = raw.edit().putBoolean(KEY_MOCK_DRIFT, value).apply()

    /** 模拟气压计：按模拟位置的海拔给出气压（ISA），默认关。 */
    var mockBarometer: Boolean
        get() = raw.getBoolean(KEY_MOCK_BAROMETER, false)
        set(value) = raw.edit().putBoolean(KEY_MOCK_BAROMETER, value).apply()

    /** 加速度计步态：移动时给真实加速度读数叠加走路/跑步的颠簸，默认关。 */
    var mockAccel: Boolean
        get() = raw.getBoolean(KEY_MOCK_ACCEL, false)
        set(value) = raw.edit().putBoolean(KEY_MOCK_ACCEL, value).apply()

    /** 校园跑设定（JSON） */
    var campusRunPlan: CampusRunPlan
        get() = CampusRunPlan.fromJsonString(raw.getString(KEY_CAMPUS_RUN_PLAN, null))
        set(value) = raw.edit().putString(KEY_CAMPUS_RUN_PLAN, value.sanitized().toJson().toString()).apply()

    /** 用户改过校园跑设定没有（备份只带改过的方案，免得用默认值占住别处的设定） */
    val hasCampusRunPlan: Boolean get() = raw.contains(KEY_CAMPUS_RUN_PLAN)

    /** 给备份用的设置读写 */
    val backupExtras: BackupExtrasStore = object : BackupExtrasStore {
        override fun read(): BackupExtras =
            BackupExtras.portable(if (hasCampusRunPlan) campusRunPlan else null, gaitTemplate)

        override fun fillMissing(incoming: BackupExtras): Int {
            var n = 0
            if (incoming.campusRunPlan.isNotEmpty() && !hasCampusRunPlan) {
                campusRunPlan = CampusRunPlan.fromJsonString(incoming.campusRunPlan); n++
            }
            if (incoming.gaitTemplate.isNotEmpty() && gaitTemplate.isEmpty()) {
                gaitTemplate = incoming.gaitTemplate; n++
            }
            return n
        }
    }

    /** 录制的个人步态模板（GaitTemplate.encode()），空 = 用内置波形 */
    var gaitTemplate: String
        get() = raw.getString(KEY_GAIT_TEMPLATE, "").orEmpty()
        set(value) = raw.edit().putString(KEY_GAIT_TEMPLATE, value).apply()

    /** 步态的手机姿态：handheld / pocket / flat。 */
    var accelPose: String
        get() = raw.getString(KEY_ACCEL_POSE, "handheld") ?: "handheld"
        set(value) = raw.edit().putString(KEY_ACCEL_POSE, value).apply()

    /** 蓝牙模拟：模拟期间挡住真实 BLE 扫描结果，套用了快照时回放快照里的 BLE 设备，默认关。 */
    var mockBluetooth: Boolean
        get() = raw.getBoolean(KEY_MOCK_BLUETOOTH, false)
        set(value) = raw.edit().putBoolean(KEY_MOCK_BLUETOOTH, value).apply()

    /** 系统层隐藏 VPN（Binder 过滤），默认关，不向目标 App 进程注入。 */
    var hideVpn: Boolean
        get() = raw.getBoolean(KEY_HIDE_VPN, false)
        set(value) = raw.edit().putBoolean(KEY_HIDE_VPN, value).apply()

    var mockGpsSignalRoot: Boolean
        get() = raw.getBoolean(KEY_MOCK_GPS_SIGNAL_ROOT, true)
        set(value) = raw.edit().putBoolean(KEY_MOCK_GPS_SIGNAL_ROOT, value).apply()

    var allowGpsSearchNoRoot: Boolean
        get() = raw.getBoolean(KEY_ALLOW_GPS_SEARCH_NOROOT, false)
        set(value) = raw.edit().putBoolean(KEY_ALLOW_GPS_SEARCH_NOROOT, value).apply()

    var externalApiEnabled: Boolean
        get() = raw.getBoolean(KEY_EXTERNAL_API, false)
        set(value) = raw.edit().putBoolean(KEY_EXTERNAL_API, value).apply()

    var mockSimRoot: Boolean
        get() = raw.getBoolean(KEY_MOCK_SIM_ROOT, false)
        set(value) = raw.edit().putBoolean(KEY_MOCK_SIM_ROOT, value).apply()

    var chinaCellCarrier: String
        get() = raw.getString(KEY_CHINA_CELL_CARRIER, "cmcc") ?: "cmcc"
        set(value) = raw.edit().putString(KEY_CHINA_CELL_CARRIER, value).apply()

    var stepsDailyReset: Boolean
        get() = raw.getBoolean(KEY_STEPS_DAILY_RESET, false)
        set(value) = raw.edit().putBoolean(KEY_STEPS_DAILY_RESET, value).apply()

    var x86AbiRoot: Boolean
        get() = raw.getBoolean(KEY_X86_ABI_ROOT, false)
        set(value) = raw.edit().putBoolean(KEY_X86_ABI_ROOT, value).apply()

    var sysReadyTimeMs: Long
        get() = raw.getString(KEY_SYS_READY_TIME, "180000")?.toLongOrNull() ?: 180000L
        set(value) = raw.edit().putString(KEY_SYS_READY_TIME, value.toString()).apply()

    var selinuxAutoEnforcing: Boolean
        get() = raw.getBoolean(KEY_SELINUX_AUTO_ENFORCING, true)
        set(value) = raw.edit().putBoolean(KEY_SELINUX_AUTO_ENFORCING, value).apply()

    var xposedCompat: Boolean
        get() = raw.getBoolean(KEY_XPOSED_COMPAT, false)
        set(value) = raw.edit().putBoolean(KEY_XPOSED_COMPAT, value).apply()

    var logcatEnabled: Boolean
        get() = raw.getBoolean(KEY_LOGCAT_ENABLED, false)
        set(value) = raw.edit().putBoolean(KEY_LOGCAT_ENABLED, value).apply()

    var historySize: Int
        get() {
            val v = raw.getString(KEY_HISTORY_SIZE, "100")?.toIntOrNull() ?: 100
            return v.coerceIn(1, 300)
        }
        set(value) = raw.edit().putString(KEY_HISTORY_SIZE, value.coerceIn(1, 300).toString()).apply()

    var cellsEnabled: Boolean
        get() = raw.getBoolean(KEY_CELLS_ENABLED, false)
        set(value) = raw.edit().putBoolean(KEY_CELLS_ENABLED, value).apply()

    var joystickEnabled: Boolean
        get() = raw.getBoolean(KEY_JOYSTICK_ENABLED, false)
        set(value) = raw.edit().putBoolean(KEY_JOYSTICK_ENABLED, value).apply()

    var selectedLocationId: Long
        get() = raw.getLong(KEY_SELECTED_LOCATION_ID, -1L)
        set(value) = raw.edit().putLong(KEY_SELECTED_LOCATION_ID, value).apply()

    var selectedRouteId: Long
        get() = raw.getLong(KEY_SELECTED_ROUTE_ID, -1L)
        set(value) = raw.edit().putLong(KEY_SELECTED_ROUTE_ID, value).apply()

    var selectedWifiId: Long
        get() = raw.getLong(KEY_SELECTED_WIFI_ID, -1L)
        set(value) = raw.edit().putLong(KEY_SELECTED_WIFI_ID, value).apply()

    /** 正在套用的环境快照 id；-1 表示没有套用，Wi‑Fi/基站按原来的方式处理。 */
    var activeSnapshotId: Long
        get() = raw.getLong(KEY_ACTIVE_SNAPSHOT_ID, -1L)
        set(value) = raw.edit().putLong(KEY_ACTIVE_SNAPSHOT_ID, value).apply()

    var routeSpeedMps: Float
        get() = raw.getFloat(KEY_ROUTE_SPEED_MPS, 5.0f).coerceIn(0.5f, 100f)
        set(value) = raw.edit().putFloat(KEY_ROUTE_SPEED_MPS, value.coerceIn(0.5f, 100f)).apply()

    var routeRepeat: Boolean
        get() = raw.getBoolean(KEY_ROUTE_REPEAT, false)
        set(value) = raw.edit().putBoolean(KEY_ROUTE_REPEAT, value).apply()

    var joystickSpeedMps: Float
        get() = raw.getFloat(KEY_JOYSTICK_SPEED_MPS, 5.0f).coerceIn(0.5f, 50f)
        set(value) = raw.edit().putFloat(KEY_JOYSTICK_SPEED_MPS, value.coerceIn(0.5f, 50f)).apply()

    var usageAccessAsked: Boolean
        get() = raw.getBoolean(KEY_USAGE_ACCESS_ASKED, false)
        set(value) = raw.edit().putBoolean(KEY_USAGE_ACCESS_ASKED, value).apply()

    /** 设置向导是否看过（首次启动自动弹一次）。 */
    var setupGuideDone: Boolean
        get() = raw.getBoolean(KEY_SETUP_GUIDE_DONE, false)
        set(value) = raw.edit().putBoolean(KEY_SETUP_GUIDE_DONE, value).apply()

    /** 启动时自动检查 GitHub 新版本（一天最多一次）。 */
    var autoUpdateCheck: Boolean
        get() = raw.getBoolean(KEY_AUTO_UPDATE_CHECK, true)
        set(value) = raw.edit().putBoolean(KEY_AUTO_UPDATE_CHECK, value).apply()

    var lastUpdateCheckMs: Long
        get() = raw.getLong(KEY_LAST_UPDATE_CHECK, 0L)
        set(value) = raw.edit().putLong(KEY_LAST_UPDATE_CHECK, value).apply()

    /** 用户点了「跳过此版本」的版本号，自动检查时不再提示它。 */
    var skippedUpdateVersion: String?
        get() = raw.getString(KEY_SKIPPED_UPDATE_VERSION, null)
        set(value) = raw.edit().putString(KEY_SKIPPED_UPDATE_VERSION, value).apply()

    /** 去开「安装未知应用」前记下的已下载 APK，回到前台时继续安装。 */
    var pendingUpdateApk: String?
        get() = raw.getString(KEY_PENDING_UPDATE_APK, null)
        set(value) = raw.edit().putString(KEY_PENDING_UPDATE_APK, value).apply()

    /** 上次运行的 versionCode，用来判断刚升级过（0 表示首次安装）。 */
    var lastRunVersionCode: Int
        get() = raw.getInt(KEY_LAST_RUN_VERSION_CODE, 0)
        set(value) = raw.edit().putInt(KEY_LAST_RUN_VERSION_CODE, value).apply()

    var batteryTipShown: Boolean
        get() = raw.getBoolean(KEY_BATTERY_TIP_SHOWN, false)
        set(value) = raw.edit().putBoolean(KEY_BATTERY_TIP_SHOWN, value).apply()

    var bootAutoRestore: Boolean
        get() = raw.getBoolean(KEY_BOOT_AUTO_RESTORE, false)
        set(value) = raw.edit().putBoolean(KEY_BOOT_AUTO_RESTORE, value).apply()

    var lastActiveKind: String?
        get() = raw.getString(KEY_LAST_ACTIVE_KIND, null)
        set(value) = raw.edit().putString(KEY_LAST_ACTIVE_KIND, value).apply()

    var lastActiveLat: String?
        get() = raw.getString(KEY_LAST_ACTIVE_LAT, null)
        set(value) = raw.edit().putString(KEY_LAST_ACTIVE_LAT, value).apply()

    var lastActiveLng: String?
        get() = raw.getString(KEY_LAST_ACTIVE_LNG, null)
        set(value) = raw.edit().putString(KEY_LAST_ACTIVE_LNG, value).apply()

    var lastActiveAlt: String?
        get() = raw.getString(KEY_LAST_ACTIVE_ALT, "0.0")
        set(value) = raw.edit().putString(KEY_LAST_ACTIVE_ALT, value).apply()

    var lastActiveName: String?
        get() = raw.getString(KEY_LAST_ACTIVE_NAME, "")
        set(value) = raw.edit().putString(KEY_LAST_ACTIVE_NAME, value).apply()

    var lastActiveRouteId: Long
        get() = raw.getLong(KEY_LAST_ACTIVE_ROUTE_ID, -1L)
        set(value) = raw.edit().putLong(KEY_LAST_ACTIVE_ROUTE_ID, value).apply()

    var dailyStepsCount: Long
        get() {
            resetStepsIfNewDay()
            return raw.getLong(KEY_DAILY_STEPS_COUNT, 0L)
        }
        set(value) {
            raw.edit()
                .putLong(KEY_DAILY_STEPS_COUNT, value.coerceAtLeast(0L))
                .putString(KEY_DAILY_STEPS_DAY, todayKey())
                .apply()
        }

    fun addSimulatedSteps(delta: Long): Long {
        if (delta <= 0L) return dailyStepsCount
        val next = dailyStepsCount + delta
        dailyStepsCount = next
        return next
    }

    fun clearSelectionIds() {
        raw.edit()
            .remove(KEY_SELECTED_LOCATION_ID)
            .remove(KEY_SELECTED_ROUTE_ID)
            .remove(KEY_SELECTED_WIFI_ID)
            .apply()
    }

    /** 清空前的使用痕迹，撤销时用。 */
    fun usageTraces(): Map<String, Any?> = raw.all.filterKeys { it in USAGE_TRACE_KEYS }

    fun restoreUsageTraces(old: Map<String, Any?>) {
        val e = raw.edit()
        old.forEach { (k, v) ->
            when (v) {
                is String -> e.putString(k, v)
                is Long -> e.putLong(k, v)
                is Int -> e.putInt(k, v)
                is Float -> e.putFloat(k, v)
                is Boolean -> e.putBoolean(k, v)
            }
        }
        e.apply()
    }

    fun clearUsageTraces() {
        raw.edit().apply { USAGE_TRACE_KEYS.forEach { remove(it) } }.commit()
    }

    private fun resetStepsIfNewDay() {
        if (!stepsDailyReset) return
        val today = todayKey()
        if (raw.getString(KEY_DAILY_STEPS_DAY, null) != today) {
            raw.edit()
                .putLong(KEY_DAILY_STEPS_COUNT, 0L)
                .putString(KEY_DAILY_STEPS_DAY, today)
                .apply()
        }
    }

    private fun todayKey(): String {
        val cal = java.util.Calendar.getInstance()
        return "${cal.get(java.util.Calendar.YEAR)}-${cal.get(java.util.Calendar.DAY_OF_YEAR)}"
    }

    companion object {
        const val PREFS_NAME = "loclab_prefs"
        const val KEY_RUN_MODE = "run_mode"
        const val KEY_AUTH_REMEMBERED_NOROOT = "is_remember_auth_mock_loc_noroot"
        const val KEY_LANGUAGE = "default_language"
        const val KEY_LANGUAGE_MIGRATED = "language_migrated_v2"
        const val KEY_THEME_MODE = "theme_mode"
        const val KEY_APP_SKIN = "app_skin"
        const val SKIN_CLASSIC = "classic"
        const val SKIN_PIXEL = "pixel"
        const val SKIN_PIXEL_DYNAMIC = "pixel_dynamic"
        const val KEY_DEFAULT_MAP = "default_map"
        const val KEY_MAP_AUTO_MIGRATED = "default_map_auto_migrated"
        const val MAP_AUTO = "auto"
        const val KEY_CUSTOM_TILE_URL = "custom_tile_url"
        const val KEY_AMAP_WEB_KEY = "amap_web_key"
        const val KEY_COORD_SYSTEM = "coord_system"
        const val KEY_PURE_LSP_STEALTH = "pure_lsp_stealth"
        const val KEY_MOCK_INTERVAL = "mock_interval_timeout"
        const val KEY_MOCK_ACCURACY = "mock_gps_accuracy"
        const val KEY_MOCK_DRIFT = "mock_gps_float_enable"
        const val KEY_MOCK_GPS_SIGNAL_ROOT = "mock_gps_status_enable"
        const val KEY_MOCK_BAROMETER = "mock_barometer_enable"
        const val KEY_MOCK_ACCEL = "mock_accel_enable"
        const val KEY_CAMPUS_RUN_PLAN = "campus_run_plan"
        const val KEY_GAIT_TEMPLATE = "gait_template"
        const val KEY_ACCEL_POSE = "mock_accel_pose"
        const val KEY_MOCK_BLUETOOTH = "mock_bluetooth_enable"
        const val KEY_HIDE_VPN = "hide_vpn_enable"
        const val KEY_ALLOW_GPS_SEARCH_NOROOT = "mock_allow_search_gps_enable"
        const val KEY_EXTERNAL_API = "is_mock_api_enabled"
        const val KEY_MOCK_SIM_ROOT = "mock_siminfo_enable"
        const val KEY_CHINA_CELL_CARRIER = "china_cell_carrier"
        const val KEY_STEPS_DAILY_RESET = "mock_steps_day_reset_enable"
        const val KEY_X86_ABI_ROOT = "abi_x86_enable"
        const val KEY_SYS_READY_TIME = "sysready_time"
        const val KEY_SELINUX_AUTO_ENFORCING = "selinux_auto_enforcing"
        const val KEY_XPOSED_COMPAT = "xposed_mode"
        const val KEY_LOGCAT_ENABLED = "is_logcat_enabled"
        const val KEY_HISTORY_SIZE = "history_size"
        const val KEY_CELLS_ENABLED = "cells_enabled"
        const val KEY_JOYSTICK_ENABLED = "joystick_enabled"
        const val KEY_SELECTED_LOCATION_ID = "selected_location_id"
        const val KEY_SELECTED_ROUTE_ID = "selected_route_id"
        const val KEY_SELECTED_WIFI_ID = "selected_wifi_id"
        const val KEY_ACTIVE_SNAPSHOT_ID = "active_snapshot_id"
        const val KEY_ROUTE_SPEED_MPS = "route_speed_mps"
        const val KEY_ROUTE_REPEAT = "route_repeat"
        const val KEY_JOYSTICK_SPEED_MPS = "joystick_speed_mps"
        const val KEY_USAGE_ACCESS_ASKED = "usage_access_asked"
        const val KEY_BATTERY_TIP_SHOWN = "battery_tip_shown"
        const val KEY_BOOT_AUTO_RESTORE = "boot_auto_restore"
        const val KEY_LAST_ACTIVE_KIND = "last_active_kind"
        const val KEY_LAST_ACTIVE_LAT = "last_active_lat"
        const val KEY_LAST_ACTIVE_LNG = "last_active_lng"
        const val KEY_LAST_ACTIVE_ALT = "last_active_alt"
        const val KEY_LAST_ACTIVE_NAME = "last_active_name"
        const val KEY_LAST_ACTIVE_ROUTE_ID = "last_active_route_id"
        const val KEY_DAILY_STEPS_COUNT = "daily_steps_count"
        const val KEY_DAILY_STEPS_DAY = "daily_steps_day"
        const val KEY_SETUP_GUIDE_DONE = "setup_guide_done"
        const val KEY_AUTO_UPDATE_CHECK = "auto_update_check"
        const val KEY_LAST_UPDATE_CHECK = "last_update_check_ms"
        const val KEY_SKIPPED_UPDATE_VERSION = "skipped_update_version"
        const val KEY_LAST_RUN_VERSION_CODE = "last_run_version_code"
        const val KEY_PENDING_UPDATE_APK = "pending_update_apk"

        private val USAGE_TRACE_KEYS = setOf(
            KEY_LAST_ACTIVE_KIND,
            KEY_LAST_ACTIVE_LAT,
            KEY_LAST_ACTIVE_LNG,
            KEY_LAST_ACTIVE_ALT,
            KEY_LAST_ACTIVE_NAME,
            KEY_LAST_ACTIVE_ROUTE_ID,
            KEY_SELECTED_LOCATION_ID,
            KEY_SELECTED_ROUTE_ID,
            KEY_SELECTED_WIFI_ID,
            KEY_DAILY_STEPS_COUNT,
            KEY_DAILY_STEPS_DAY,
            KEY_JOYSTICK_ENABLED,
            KEY_USAGE_ACCESS_ASKED,
            KEY_BATTERY_TIP_SHOWN,
        )
    }
}

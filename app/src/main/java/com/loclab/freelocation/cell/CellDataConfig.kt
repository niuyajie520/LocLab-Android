package com.loclab.freelocation.cell

import android.content.Context
import com.loclab.freelocation.util.KeyStoreCipher

/**
 * 基站数据源配置。单独的私有文件，不进 `loclab_prefs`，也不会写进 Xposed 能读的桥接配置；
 * OpenCelliD Key 用 Keystore 加密。
 */
class CellDataConfig(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cipher = KeyStoreCipher.addons

    var openCellIdEnabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, false)
        set(value) = sp.edit().putBoolean(KEY_ENABLED, value).apply()

    var openCellIdKey: String
        get() = cipher.decryptOrEmpty(sp.getString(KEY_API_KEY, null))
        set(value) {
            val v = value.trim()
            if (v.isEmpty()) sp.edit().remove(KEY_API_KEY).apply()
            else sp.edit().putString(KEY_API_KEY, cipher.encrypt(v)).apply()
        }

    val hasOpenCellIdKey: Boolean get() = sp.contains(KEY_API_KEY)

    /** 导入 CSV 时只保留这些 MCC（逗号分隔），空 = 全部。默认 460（中国大陆）。 */
    var mccFilter: String
        get() = sp.getString(KEY_MCC_FILTER, "460").orEmpty()
        set(value) = sp.edit().putString(KEY_MCC_FILTER, value.trim()).apply()

    fun parsedMccFilter(): Set<Int> = parseMcc(mccFilter)

    /** 离线库条数，导入/清空后更新，免得每次都查库。 */
    var offlineCount: Long
        get() = sp.getLong(KEY_OFFLINE_COUNT, 0L)
        set(value) = sp.edit().putLong(KEY_OFFLINE_COUNT, value).apply()

    companion object {
        const val PREFS_NAME = "loclab_cell_data_private"
        private const val KEY_ENABLED = "opencellid_enabled"
        private const val KEY_API_KEY = "opencellid_api_key_enc"
        private const val KEY_MCC_FILTER = "mcc_filter"
        private const val KEY_OFFLINE_COUNT = "offline_count"

        fun parseMcc(text: String): Set<Int> =
            text.split(',', ';', ' ', '，').mapNotNull { it.trim().toIntOrNull() }.filter { it in 100..999 }.toSet()
    }
}

package com.loclab.freelocation.device

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/** 当前伪装的机型，存在单独一个 Xposed 可读的文件里，和定位配置互不影响。 */
object DeviceProfileStore {

    const val PREFS_NAME = "loclab_device_profile"

    /** LSPosed 会把这个文件放到各 App 读得到的地方；没装 LSPosed 时系统不允许全局可读，退回私有。 */
    @Suppress("DEPRECATION")
    @SuppressLint("WorldReadableFiles")
    private fun prefs(context: Context): SharedPreferences {
        val app = context.applicationContext
        return try {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_WORLD_READABLE)
        } catch (_: SecurityException) {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    fun current(context: Context): DeviceProfile? = prefs(context).let { p -> read { p.getString(it, null) } }

    /** 传 null 恢复真实机型。写失败返回 false。 */
    fun save(context: Context, profile: DeviceProfile?): Boolean {
        val e = prefs(context).edit().clear()
        if (profile != null) {
            e.putString("name", profile.name)
                .putString("brand", profile.brand)
                .putString("manufacturer", profile.manufacturer)
                .putString("model", profile.model)
                .putString("device", profile.device)
        }
        return e.commit()
    }

    // ---------------- 查到过的机型 ----------------

    private const val LEARNED_PREFS = "loclab_device_models"
    private const val LEARNED_KEY = "models"
    private const val MAX_LEARNED = 50

    /** 内置之外、以前查到或填过的机型，新的在前。 */
    fun learned(context: Context): List<DeviceProfile> =
        decode(context.getSharedPreferences(LEARNED_PREFS, Context.MODE_PRIVATE).getString(LEARNED_KEY, null))

    /** 记下来，下次不用再查；同名或同型号的用新的替换。 */
    fun remember(context: Context, profile: DeviceProfile) {
        if (profile in DevicePresets.all) return
        val next = (listOf(profile) + learned(context).filter { it.model != profile.model && it.name != profile.name }).take(MAX_LEARNED)
        context.getSharedPreferences(LEARNED_PREFS, Context.MODE_PRIVATE).edit().putString(LEARNED_KEY, encode(next)).apply()
    }

    internal fun encode(list: List<DeviceProfile>): String = JSONArray().apply {
        list.forEach {
            put(JSONObject().put("name", it.name).put("brand", it.brand).put("manufacturer", it.manufacturer)
                .put("model", it.model).put("device", it.device))
        }
    }.toString()

    internal fun decode(text: String?): List<DeviceProfile> {
        val arr = runCatching { JSONArray(text.orEmpty()) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let { o -> read { key -> o.optString(key).ifEmpty { null } } }
        }
    }

    /** App 和 Xposed 两侧共用（两边的 prefs 类型不同，只传取值函数）。没设置或内容不完整返回 null。 */
    fun read(get: (String) -> String?): DeviceProfile? {
        val model = get("model") ?: return null
        val brand = get("brand") ?: return null
        return runCatching {
            DeviceProfile.custom(
                name = get("name").orEmpty(),
                brand = brand,
                model = model,
                manufacturer = get("manufacturer").orEmpty(),
                device = get("device").orEmpty(),
            )
        }.getOrNull()
    }
}

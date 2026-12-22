package com.loclab.freelocation.sync

import android.content.Context
import com.loclab.freelocation.util.KeyStoreCipher
import org.json.JSONArray
import org.json.JSONObject

/**
 * 云同步配置。单独的私有文件，不进 `loclab_prefs`，也不会写进 Xposed 能读的桥接配置；
 * WebDAV 密码和 GitHub Token 再用 Keystore 加密。
 */
class CloudSyncConfig(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val cipher = KeyStoreCipher.addons

    var safUri: String
        get() = sp.getString(KEY_SAF_URI, "").orEmpty()
        set(value) = sp.edit().putString(KEY_SAF_URI, value.trim()).apply()

    var safIsFolder: Boolean
        get() = sp.getBoolean(KEY_SAF_IS_FOLDER, false)
        set(value) = sp.edit().putBoolean(KEY_SAF_IS_FOLDER, value).apply()

    var safDisplayName: String
        get() = sp.getString(KEY_SAF_NAME, "").orEmpty()
        set(value) = sp.edit().putString(KEY_SAF_NAME, value.trim()).apply()

    var webDavUrl: String
        get() = sp.getString(KEY_WEBDAV_URL, "").orEmpty()
        set(value) = sp.edit().putString(KEY_WEBDAV_URL, value.trim()).apply()

    var webDavUser: String
        get() = sp.getString(KEY_WEBDAV_USER, "").orEmpty()
        set(value) = sp.edit().putString(KEY_WEBDAV_USER, value.trim()).apply()

    var webDavPassword: String
        get() = cipher.decryptOrEmpty(sp.getString(KEY_WEBDAV_PASS, null))
        set(value) = writeSecret(KEY_WEBDAV_PASS, value)

    var githubToken: String
        get() = cipher.decryptOrEmpty(sp.getString(KEY_GITHUB_TOKEN, null))
        set(value) = writeSecret(KEY_GITHUB_TOKEN, value)

    var gistId: String
        get() = sp.getString(KEY_GIST_ID, "").orEmpty()
        set(value) = sp.edit().putString(KEY_GIST_ID, value.trim()).apply()

    /** 云端保留几个历史版本（文件夹 / WebDAV），0 表示只保留最新。 */
    var historyLimit: Int
        get() = sp.getInt(KEY_HISTORY_LIMIT, 7).coerceIn(0, 30)
        set(value) = sp.edit().putInt(KEY_HISTORY_LIMIT, value.coerceIn(0, 30)).apply()

    val hasSaf: Boolean get() = safUri.isNotBlank()
    val hasWebDav: Boolean get() = webDavUrl.isNotBlank()
    val hasGist: Boolean get() = sp.contains(KEY_GITHUB_TOKEN)

    private fun writeSecret(key: String, plain: String) {
        val v = plain.trim()
        if (v.isEmpty()) sp.edit().remove(key).apply()
        else sp.edit().putString(key, cipher.encrypt(v)).apply()
    }

    // ---- 本地同步记录 ----

    data class LogEntry(
        val at: Long,
        val backend: SyncBackend,
        val ok: Boolean,
        val added: Int,
        val total: Int,
        val error: SyncErrorCode?,
        val detail: String
    )

    fun log(): List<LogEntry> {
        val arr = runCatching { JSONArray(sp.getString(KEY_LOG, "[]")) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            LogEntry(
                at = o.optLong("at"),
                backend = SyncBackend.fromId(o.optString("b")) ?: return@mapNotNull null,
                ok = o.optBoolean("ok"),
                added = o.optInt("added"),
                total = o.optInt("total"),
                error = o.optString("err").takeIf { it.isNotEmpty() }?.let { code ->
                    SyncErrorCode.entries.firstOrNull { it.name == code }
                },
                detail = o.optString("detail")
            )
        }
    }

    fun appendLog(backend: SyncBackend, outcome: SyncOutcome, now: Long = System.currentTimeMillis()) {
        val o = JSONObject().put("at", now).put("b", backend.id)
        when (outcome) {
            is SyncOutcome.Success -> o.put("ok", true).put("added", outcome.addedLocally).put("total", outcome.mergedTotal)
            is SyncOutcome.Failure -> o.put("ok", false).put("added", outcome.addedLocally)
                .put("err", outcome.error.code.name).put("detail", outcome.error.detail)
        }
        val old = runCatching { JSONArray(sp.getString(KEY_LOG, "[]")) }.getOrDefault(JSONArray())
        val next = JSONArray().put(o)
        for (i in 0 until minOf(old.length(), MAX_LOG - 1)) next.put(old.opt(i))
        sp.edit().putString(KEY_LOG, next.toString()).apply()
    }

    fun clearLog() = sp.edit().remove(KEY_LOG).apply()

    companion object {
        const val PREFS_NAME = "loclab_cloud_sync_private"
        private const val KEY_SAF_URI = "saf_uri"
        private const val KEY_SAF_IS_FOLDER = "saf_is_folder"
        private const val KEY_SAF_NAME = "saf_display_name"
        private const val KEY_WEBDAV_URL = "webdav_url"
        private const val KEY_WEBDAV_USER = "webdav_user"
        private const val KEY_WEBDAV_PASS = "webdav_pass_enc"
        private const val KEY_GITHUB_TOKEN = "github_token_enc"
        private const val KEY_GIST_ID = "gist_id"
        private const val KEY_HISTORY_LIMIT = "history_limit"
        private const val KEY_LOG = "sync_log"
        private const val MAX_LOG = 20
    }
}

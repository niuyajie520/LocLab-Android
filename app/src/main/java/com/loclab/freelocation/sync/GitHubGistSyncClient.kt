package com.loclab.freelocation.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * 同步到 GitHub 的 secret Gist（不公开列出，但知道链接的人能看，界面上要提示）。
 * Token 只需要 `gist` 权限。Gist 自带修订历史，历史版本直接用它的 commits。
 */
class GitHubGistSyncClient(
    private val token: String,
    gistId: String,
    private val onGistIdChanged: (String) -> Unit = {},
    private val apiBase: String = "https://api.github.com",
    private val client: OkHttpClient = defaultClient
) : CloudSyncBackend {

    override val kind = SyncBackend.GITHUB_GIST

    @Volatile
    var gistId: String = gistId.trim()
        private set

    private val base = apiBase.trimEnd('/')

    private fun request(url: String): Request.Builder = Request.Builder()
        .url(url)
        .header("Accept", "application/vnd.github+json")
        .header("Authorization", "Bearer $token")
        .header("X-GitHub-Api-Version", "2022-11-28")

    override suspend fun test(): SyncError? = withContext(Dispatchers.IO) {
        if (token.isBlank()) return@withContext SyncError(SyncErrorCode.NOT_CONFIGURED)
        try {
            val url = if (gistId.isNotBlank()) "$base/gists/$gistId" else "$base/gists?per_page=1"
            client.newCall(request(url).get().build()).execute().use { resp ->
                if (resp.isSuccessful) null else CloudSyncEngine.httpError(resp.code)
            }
        } catch (e: IOException) {
            CloudSyncEngine.networkError(e)
        }
    }

    override suspend fun pull(): PullResult = withContext(Dispatchers.IO) {
        if (token.isBlank()) return@withContext PullResult.Failed(SyncError(SyncErrorCode.NOT_CONFIGURED))
        if (gistId.isBlank()) return@withContext PullResult.Empty
        try {
            client.newCall(request("$base/gists/$gistId").get().build()).execute().use { resp ->
                if (resp.code == 404) return@use PullResult.Empty // Gist 被删了：当首次同步，推送时会新建
                if (!resp.isSuccessful) return@use PullResult.Failed(CloudSyncEngine.httpError(resp.code))
                val file = JSONObject(resp.body?.string().orEmpty()).optJSONObject("files")?.optJSONObject(FILE_NAME)
                    ?: return@use PullResult.Empty
                // 超过 1 MB 时 API 只给截断的内容，要去 raw_url 取全文
                val content = if (file.optBoolean("truncated")) fetchRaw(file.optString("raw_url")) else file.optString("content")
                if (content.isBlank()) PullResult.Empty else PullResult.Found(content)
            }
        } catch (e: IOException) {
            PullResult.Failed(CloudSyncEngine.networkError(e))
        } catch (e: JSONException) {
            PullResult.Failed(SyncError(SyncErrorCode.HTTP, e.javaClass.simpleName))
        }
    }

    private fun fetchRaw(url: String): String {
        if (url.isBlank()) throw IOException("missing raw_url")
        return client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
            if (!resp.isSuccessful) throw IOException("raw HTTP ${resp.code}")
            resp.body?.string().orEmpty()
        }
    }

    override suspend fun push(json: String, keepHistoryCount: Int): PushResult = withContext(Dispatchers.IO) {
        if (token.isBlank()) return@withContext PushResult.Failed(SyncError(SyncErrorCode.NOT_CONFIGURED))
        try {
            val payload = JSONObject()
                .put("description", "LocLab backup")
                .put("public", false)
                .put("files", JSONObject().put(FILE_NAME, JSONObject().put("content", json)))
                .toString()
            var code = if (gistId.isNotBlank()) send(request("$base/gists/$gistId").patch(payload.toRequestBody(JSON_TYPE))) else 404
            if (code == 404) code = send(request("$base/gists").post(payload.toRequestBody(JSON_TYPE)))
            if (code !in 200..299) PushResult.Failed(CloudSyncEngine.httpError(code)) else PushResult.Ok(historyCount = 1)
        } catch (e: IOException) {
            PushResult.Failed(CloudSyncEngine.networkError(e))
        }
    }

    /** 发请求，成功时记下返回的 Gist ID（新建时会变）。 */
    private fun send(builder: Request.Builder): Int =
        client.newCall(builder.build()).execute().use { resp ->
            if (resp.isSuccessful) {
                val id = runCatching { JSONObject(resp.body?.string().orEmpty()).optString("id") }.getOrDefault("").trim()
                if (id.isNotEmpty() && id != gistId) {
                    gistId = id
                    onGistIdChanged(id)
                }
            }
            resp.code
        }

    override suspend fun listHistory(): Result<List<CloudFileMeta>> = withContext(Dispatchers.IO) {
        runCatching {
            if (gistId.isBlank()) return@runCatching emptyList()
            client.newCall(request("$base/gists/$gistId/commits?per_page=30").get().build()).execute().use { resp ->
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                val arr = org.json.JSONArray(resp.body?.string().orEmpty())
                (0 until arr.length()).mapNotNull { i ->
                    val o = arr.optJSONObject(i) ?: return@mapNotNull null
                    CloudFileMeta(
                        name = o.optString("version").take(7),
                        updatedAt = parseIso(o.optString("committed_at")),
                        sizeBytes = -1L
                    )
                }
            }
        }
    }

    companion object {
        const val FILE_NAME = "loclab_backup.json"
        private val JSON_TYPE = "application/json; charset=utf-8".toMediaType()

        internal fun parseIso(text: String): Long = runCatching {
            SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
                .apply { timeZone = TimeZone.getTimeZone("UTC") }
                .parse(text)?.time ?: 0L
        }.getOrDefault(0L)

        private val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }
}

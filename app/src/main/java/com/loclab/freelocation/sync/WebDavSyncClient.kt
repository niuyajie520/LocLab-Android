package com.loclab.freelocation.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * WebDAV 同步（坚果云、Nextcloud、Alist、群晖等）。目录里放 `loclab_latest.json` + 带时间戳的历史版本。
 * 只接受 https；http 只允许局域网/本机地址，避免 Basic 认证明文出网。
 */
class WebDavSyncClient(
    private val base: HttpUrl,
    username: String,
    password: String,
    private val client: OkHttpClient = defaultClient
) : CloudSyncBackend {

    override val kind = SyncBackend.WEBDAV

    private val authHeader: String? =
        if (username.isNotBlank() || password.isNotBlank()) Credentials.basic(username, password, Charsets.UTF_8) else null

    private fun fileUrl(name: String): HttpUrl = base.newBuilder().addPathSegment(name).build()

    private fun request(url: HttpUrl): Request.Builder =
        Request.Builder().url(url).also { b -> authHeader?.let { b.header("Authorization", it) } }

    override suspend fun test(): SyncError? = withContext(Dispatchers.IO) {
        try {
            val req = request(base).method("PROPFIND", PROPFIND_BODY.toRequestBody(XML)).header("Depth", "0").build()
            client.newCall(req).execute().use { resp ->
                if (resp.code == 207 || resp.isSuccessful) null else CloudSyncEngine.httpError(resp.code)
            }
        } catch (e: IOException) {
            CloudSyncEngine.networkError(e)
        }
    }

    override suspend fun pull(): PullResult = withContext(Dispatchers.IO) {
        try {
            client.newCall(request(fileUrl(LATEST_FILE)).get().build()).execute().use { resp ->
                when {
                    resp.code == 404 -> PullResult.Empty
                    !resp.isSuccessful -> PullResult.Failed(CloudSyncEngine.httpError(resp.code))
                    else -> {
                        val text = resp.body?.string().orEmpty()
                        if (text.isBlank()) PullResult.Empty else PullResult.Found(text)
                    }
                }
            }
        } catch (e: IOException) {
            PullResult.Failed(CloudSyncEngine.networkError(e))
        }
    }

    override suspend fun push(json: String, keepHistoryCount: Int): PushResult = withContext(Dispatchers.IO) {
        try {
            var code = put(LATEST_FILE, json)
            if (code == 404 || code == 409) {
                // 目录还不存在：建一次再传
                client.newCall(request(base).method("MKCOL", null).build()).execute().close()
                code = put(LATEST_FILE, json)
            }
            if (code !in 200..299) return@withContext PushResult.Failed(CloudSyncEngine.httpError(code))

            var kept = 0
            if (keepHistoryCount > 0) {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                put("$HISTORY_PREFIX$stamp$HISTORY_SUFFIX", json)
                val hist = runCatching { listInternal() }.getOrDefault(emptyList())
                hist.drop(keepHistoryCount).forEach { old ->
                    runCatching { client.newCall(request(fileUrl(old.name)).delete().build()).execute().close() }
                }
                kept = hist.size.coerceAtMost(keepHistoryCount)
            }
            PushResult.Ok(kept)
        } catch (e: IOException) {
            PushResult.Failed(CloudSyncEngine.networkError(e))
        }
    }

    override suspend fun listHistory(): Result<List<CloudFileMeta>> = withContext(Dispatchers.IO) {
        runCatching { listInternal() }
    }

    private fun put(name: String, json: String): Int =
        client.newCall(request(fileUrl(name)).put(json.toRequestBody(JSON)).build()).execute().use { it.code }

    private fun listInternal(): List<CloudFileMeta> {
        val req = request(base).method("PROPFIND", PROPFIND_BODY.toRequestBody(XML)).header("Depth", "1").build()
        return client.newCall(req).execute().use { resp ->
            if (resp.code != 207 && !resp.isSuccessful) throw IOException("PROPFIND HTTP ${resp.code}")
            parseMultiStatus(resp.body?.string().orEmpty())
        }
    }

    companion object {
        const val LATEST_FILE = "loclab_latest.json"
        internal const val HISTORY_PREFIX = "loclab_history_"
        internal const val HISTORY_SUFFIX = ".json"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val XML = "application/xml; charset=utf-8".toMediaType()

        private val PROPFIND_BODY = """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:"><d:prop><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>
        """.trimIndent()

        /**
         * 校验地址：返回规范化后的目录 URL（末尾补 /），或 null + 原因。
         * http 只给 10.x / 172.16-31.x / 192.168.x / 127.x / localhost / *.local。
         */
        fun parseBaseUrl(raw: String): Pair<HttpUrl?, SyncErrorCode?> {
            val text = raw.trim()
            if (text.isEmpty()) return null to SyncErrorCode.NOT_CONFIGURED
            val url = text.toHttpUrlOrNull() ?: return null to SyncErrorCode.NOT_CONFIGURED
            if (!url.isHttps && !isLocalHost(url.host)) return null to SyncErrorCode.INSECURE_URL
            val normalized = if (url.encodedPath.endsWith("/")) url
            else url.newBuilder().addPathSegment("").build()
            return normalized to null
        }

        internal fun isLocalHost(host: String): Boolean {
            val h = host.lowercase(Locale.US)
            if (h == "localhost" || h.endsWith(".local")) return true
            val parts = h.split('.').mapNotNull { it.toIntOrNull() }
            if (parts.size != 4 || h.count { it == '.' } != 3) return false
            val (a, b) = parts
            return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
        }

        private val RESPONSE_RE = Regex(
            "<(?:[a-zA-Z0-9]+:)?response[^>]*>(.*?)</(?:[a-zA-Z0-9]+:)?response>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        private val HREF_RE = Regex(
            "<(?:[a-zA-Z0-9]+:)?href[^>]*>(.*?)</(?:[a-zA-Z0-9]+:)?href>",
            setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
        )
        private val LENGTH_RE = Regex(
            "<(?:[a-zA-Z0-9]+:)?getcontentlength[^>]*>\\s*(\\d+)\\s*</(?:[a-zA-Z0-9]+:)?getcontentlength>",
            RegexOption.IGNORE_CASE
        )

        /** 从 PROPFIND 207 里挑出历史版本文件，新的在前。 */
        internal fun parseMultiStatus(xml: String): List<CloudFileMeta> {
            val out = mutableListOf<CloudFileMeta>()
            for (match in RESPONSE_RE.findAll(xml)) {
                val block = match.groupValues[1]
                val href = HREF_RE.find(block)?.groupValues?.get(1)?.trim() ?: continue
                if (href.endsWith("/")) continue
                val rawName = href.substringAfterLast('/')
                val name = runCatching { URLDecoder.decode(rawName, "UTF-8") }.getOrDefault(rawName)
                if (!name.startsWith(HISTORY_PREFIX) || !name.endsWith(HISTORY_SUFFIX)) continue
                val len = LENGTH_RE.find(block)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                out += CloudFileMeta(name = name, updatedAt = stampOf(name), sizeBytes = len)
            }
            return out.sortedByDescending { it.name }
        }

        /** 文件名里的 yyyyMMdd_HHmmss → 毫秒；解析不了给 0。 */
        internal fun stampOf(name: String): Long {
            val core = name.removePrefix(HISTORY_PREFIX).removeSuffix(HISTORY_SUFFIX)
            return runCatching { SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse(core)?.time ?: 0L }.getOrDefault(0L)
        }

        private val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(8, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }
}

package com.loclab.freelocation.ai

import com.loclab.freelocation.util.TileHttp
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Lightweight keyless web search helper so the AI assistant can look up exact Chinese residential
 * addresses, street numbers, landmarks, and walking/sightseeing routes when geocoding is coarse.
 */
object WebSearchHelper {

    data class SearchResult(
        val title: String,
        val snippet: String,
        val url: String,
        val engine: String
    )

    private const val TIMEOUT_MS = 10_000L
    private const val MAX_SNIPPET_LEN = 300
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private const val UA_MOBILE =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val DDG_LINK_RE = Regex(
        """class="result__a"[^>]*href="([^"]*)"[^>]*>([\s\S]*?)</a>""",
        RegexOption.IGNORE_CASE
    )
    private val DDG_SNIPPET_RE = Regex(
        """class="result__snippet"[^>]*>([\s\S]*?)</(?:a|div)>""",
        RegexOption.IGNORE_CASE
    )
    private val BING_BLOCK_RE = Regex("""<li class="b_algo"[\s\S]*?</li>""", RegexOption.IGNORE_CASE)
    private val H2_LINK_RE = Regex("""<h2[^>]*>[\s\S]*?<a[^>]*href="([^"]*)"[^>]*>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
    private val P_RE = Regex("""<p[^>]*>([\s\S]*?)</p>""", RegexOption.IGNORE_CASE)
    private val TAG_RE = Regex("""<[^>]+>""")
    private val WS_RE = Regex("""\s+""")

    fun search(query: String, limit: Int = 5, deepSeekApiKey: String? = null): List<SearchResult> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val capped = limit.coerceIn(1, 8)

        if (!deepSeekApiKey.isNullOrBlank()) {
            searchDeepSeek(q, capped, deepSeekApiKey.trim()).let { res ->
                if (res.isNotEmpty()) return res
            }
        }

        val enc = URLEncoder.encode(q, "UTF-8")

        fetchHtml("https://html.duckduckgo.com/html/?q=$enc")?.let { html ->
            val res = parseDuckDuckGoHtml(html, capped)
            if (res.isNotEmpty()) return res
        }
        fetchHtml("https://cn.bing.com/search?q=$enc&setlang=zh-CN")?.let { html ->
            val res = parseBingHtml(html, capped)
            if (res.isNotEmpty()) return res
        }
        fetchHtml("https://lite.duckduckgo.com/lite/?q=$enc")?.let { html ->
            val res = parseDuckDuckGoHtml(html, capped, engine = "ddg_lite")
            if (res.isNotEmpty()) return res
        }
        return emptyList()
    }

    private fun searchDeepSeek(query: String, limit: Int, apiKey: String): List<SearchResult> = runCatching {
        val payload = JSONObject()
            .put("query", query)
            .put("count", limit)
            .put("need_content", false)
            .toString()
        val req = Request.Builder()
            .url("https://api.deepseek.com/v1/tools/search")
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        val body = TileHttp.client.newBuilder()
            .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
            .newCall(req)
            .execute()
            .use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
            ?: return emptyList()
        val arr = JSONObject(body).optJSONArray("results") ?: return emptyList()
        val out = ArrayList<SearchResult>(minOf(arr.length(), limit))
        for (i in 0 until minOf(arr.length(), limit)) {
            val item = arr.optJSONObject(i) ?: continue
            val title = item.optString("title").trim()
            val url = item.optString("url").trim()
            val summary = item.optString("summary").trim()
                .ifBlank { item.optString("snippet").trim() }
                .take(MAX_SNIPPET_LEN)
            if (title.isNotEmpty() || summary.isNotEmpty()) {
                out.add(SearchResult(title.ifBlank { url }, summary, url, "deepseek_search"))
            }
        }
        out
    }.getOrDefault(emptyList())

    private fun fetchHtml(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA_MOBILE)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .get()
            .build()
        TileHttp.client.newBuilder()
            .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .build()
            .newCall(req)
            .execute()
            .use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
    }.getOrNull()

    internal fun parseDuckDuckGoHtml(
        html: String,
        limit: Int = 5,
        engine: String = "duckduckgo"
    ): List<SearchResult> {
        val links = DDG_LINK_RE.findAll(html).toList()
        val snippets = DDG_SNIPPET_RE.findAll(html).toList()
        val out = ArrayList<SearchResult>(minOf(links.size, limit))
        for (i in 0 until minOf(links.size, limit)) {
            val rawHref = decodeHtml(links[i].groupValues[1])
            val url = unwrapDdgUrl(rawHref)
            val title = cleanText(links[i].groupValues[2])
            val snippet = snippets.getOrNull(i)?.let { cleanText(it.groupValues[1]) }.orEmpty()
                .take(MAX_SNIPPET_LEN)
            if (title.isNotEmpty()) {
                out.add(SearchResult(title, snippet, url, engine))
            }
        }
        return out
    }

    internal fun parseBingHtml(html: String, limit: Int = 5): List<SearchResult> {
        val blocks = BING_BLOCK_RE.findAll(html).toList()
        val out = ArrayList<SearchResult>(minOf(blocks.size, limit))
        for (blk in blocks) {
            if (out.size >= limit) break
            val content = blk.value
            val linkMatch = H2_LINK_RE.find(content) ?: continue
            val url = decodeHtml(linkMatch.groupValues[1])
            val title = cleanText(linkMatch.groupValues[2])
            val snippet = P_RE.find(content)?.let { cleanText(it.groupValues[1]) }.orEmpty()
                .take(MAX_SNIPPET_LEN)
            if (title.isNotEmpty()) {
                out.add(SearchResult(title, snippet, url, "bing_cn"))
            }
        }
        return out
    }

    internal fun unwrapDdgUrl(href: String): String {
        val idx = href.indexOf("uddg=")
        if (idx < 0) return href
        val encoded = href.substring(idx + 5).substringBefore('&')
        return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(href)
    }

    private fun cleanText(raw: String): String =
        WS_RE.replace(decodeHtml(TAG_RE.replace(raw, " ")), " ").trim()

    private fun decodeHtml(s: String): String {
        var out = s
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&nbsp;", " ")
        out = Regex("&#x([0-9a-fA-F]+);").replace(out) { m ->
            m.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: m.value
        }
        out = Regex("&#([0-9]+);").replace(out) { m ->
            m.groupValues[1].toIntOrNull()?.toChar()?.toString() ?: m.value
        }
        return out
    }
}

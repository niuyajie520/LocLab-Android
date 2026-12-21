package com.loclab.freelocation.ai

import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.TileHttp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * AI 助手的联网搜索和网页读取。
 *
 * - 有 DeepSeek Key 时优先用 DeepSeek 官方 Search API（`POST /v1/tools/search`，按次计费、结果已重排序、
 *   带摘要/正文/日期/站点名）；余额不足、Key 无效或限流时自动冷却，改走免 Key 引擎。
 * - 免 Key 引擎（cn.bing.com、DuckDuckGo）并行查询，合并去重后按与查询词的相关度重排，
 *   国内连不上 DuckDuckGo 时不再白等 10 秒；连续失败的引擎会冷却一段时间。
 * - [fetchPage] 读网页正文（DeepSeek Fetch API 或本地抽取），可只返回含关键词的片段；
 *   只允许公网 http(s) 地址，防止模型借此访问手机所在局域网。
 */
object WebSearchHelper {

    data class SearchResult(
        val title: String,
        val snippet: String,
        val url: String,
        val engine: String,
        val site: String = "",
        val date: String = "",
        /** 网页正文片段（只有要求 withContent 且引擎提供时才有）。 */
        val content: String = "",
        val score: Double = 0.0,
    )

    data class SearchResponse(
        val results: List<SearchResult>,
        /** 实际出结果的引擎，按结果数从多到少。 */
        val engines: List<String>,
        /** 给模型/用户看的提示，比如 DeepSeek 余额不足已改用 Bing。 */
        val notice: String? = null,
        val cached: Boolean = false,
    )

    data class PageText(
        val url: String,
        val title: String,
        val text: String,
        val source: String,
        val truncated: Boolean,
        /** 带 find 时：是否找到了任何关键词。 */
        val matched: Boolean = true,
    )

    private const val TIMEOUT_MS = 8_000L
    private const val MAX_SNIPPET_LEN = 400
    private const val MAX_CONTENT_LEN = 1_200
    private const val MAX_PAGE_BYTES = 2 * 1024 * 1024
    private const val PAGE_TEXT_LIMIT = 3_000
    private const val CACHE_TTL_MS = 10 * 60_000L
    private const val CACHE_MAX = 40
    private const val ENGINE_COOLDOWN_MS = 10 * 60_000L

    const val ENGINE_DEEPSEEK = "deepseek_search"
    const val ENGINE_BING = "bing_cn"
    const val ENGINE_DDG = "duckduckgo"
    const val ENGINE_DDG_LITE = "ddg_lite"

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private const val UA_MOBILE =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val http: OkHttpClient by lazy {
        TileHttp.client.newBuilder()
            .connectTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(TIMEOUT_MS + 2_000, TimeUnit.MILLISECONDS)
            .build()
    }

    /** 读网页用：重定向自己跟，每一跳都重新检查是不是公网地址。 */
    private val pageHttp: OkHttpClient by lazy {
        http.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }

    private val DDG_LINK_RE = Regex(
        """class="result__a"[^>]*href="([^"]*)"[^>]*>([\s\S]*?)</a>""",
        RegexOption.IGNORE_CASE
    )
    private val DDG_SNIPPET_RE = Regex(
        """class="result__snippet"[^>]*>([\s\S]*?)</(?:a|div|td)>""",
        RegexOption.IGNORE_CASE
    )
    private val BING_BLOCK_RE = Regex("""<li class="b_algo"[\s\S]*?</li>""", RegexOption.IGNORE_CASE)
    private val H2_LINK_RE = Regex("""<h2[^>]*>[\s\S]*?<a[^>]*href="([^"]*)"[^>]*>([\s\S]*?)</a>""", RegexOption.IGNORE_CASE)
    private val P_RE = Regex("""<p[^>]*>([\s\S]*?)</p>""", RegexOption.IGNORE_CASE)
    private val TAG_RE = Regex("""<[^>]+>""")
    private val WS_RE = Regex("""[ \t\u00a0\u3000]+""")
    private val ANY_WS_RE = Regex("""\s+""")
    private val TITLE_RE = Regex("""<title[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
    private val DROP_BLOCK_RE = Regex(
        """<(script|style|noscript|svg|template|iframe|head|nav|footer|form)\b[^>]*>[\s\S]*?</\1\s*>""",
        RegexOption.IGNORE_CASE
    )
    private val COMMENT_RE = Regex("""<!--[\s\S]*?-->""")
    private val BLOCK_END_RE = Regex(
        """<(?:br\s*/?|/p|/div|/li|/h[1-6]|/tr|/section|/article|/dd|/dt|/table)\s*>""",
        RegexOption.IGNORE_CASE
    )
    private val META_CHARSET_RE = Regex("""<meta[^>]+charset\s*=\s*["']?([A-Za-z0-9_\-]+)""", RegexOption.IGNORE_CASE)

    /**
     * 中文门牌地址：可选的省/市/区/县/镇前缀 + 路/街/巷名 + 门牌号。
     * 例："浙江省杭州市西湖区示范西路16号"、"黄山区仙源路12-1号"。
     */
    private val ADDRESS_RE = Regex(
        """(?:[\u4e00-\u9fff]{2,7}(?:省|自治区|市|自治州|地区|盟|区|县|旗|镇|乡|街道)){0,4}""" +
            """[\u4e00-\u9fff0-9A-Za-z]{1,12}(?:大道|大街|路|街|巷|弄|胡同|道)""" +
            """(?:[0-9一二三四五六七八九十]+段)?[0-9]{1,5}(?:[-之][0-9]{1,4})?号"""
    )
    private val ADDRESS_LEADS = listOf("地址", "位于", "坐落于", "坐落在", "地处", "在", "于", "是")
    private val CJK_RUN_RE = Regex("""[\u4e00-\u9fff]+""")
    private val LATIN_RUN_RE = Regex("""[a-z0-9]+""")

    /** 查询里表达“意图”而不是“对象”的词，网页里通常不出现，不参与相关度。 */
    private val INTENT_TOKENS = setOf(
        "具体", "体地", "地址", "址街", "街道", "道门", "门牌", "在哪", "哪里", "哪儿", "怎么", "么走",
        "什么", "攻略", "推荐", "附近", "周边",
    )
    private val ADDRESS_INTENT = listOf("地址", "在哪", "门牌", "位置", "小区", "店", "楼", "坐标")
    private val POI_SITES = listOf(
        "amap.com", "map.baidu.com", "map.qq.com", "dianping.com", "meituan.com", "anjuke.com",
        "lianjia.com", "ke.com", "fang.com", "58.com", "baike.baidu.com", "baike.sogou.com", "poi86.com",
        "openstreetmap.org", "google.com/maps",
    )

    // ---------------- 缓存与冷却 ----------------

    private class CacheEntry(val at: Long, val response: SearchResponse)

    private val cache = object : LinkedHashMap<String, CacheEntry>(CACHE_MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?) = size > CACHE_MAX
    }

    private val cooldownUntil = HashMap<String, Long>()
    private val failures = HashMap<String, Int>()
    @Volatile private var deepSeekNotice: String? = null

    private fun now() = System.currentTimeMillis()

    @Synchronized
    private fun inCooldown(engine: String) = (cooldownUntil[engine] ?: 0L) > now()

    @Synchronized
    private fun markOk(engine: String) {
        failures.remove(engine)
        cooldownUntil.remove(engine)
    }

    /** 连续失败 [threshold] 次后冷却 [ms]；threshold=1 表示立刻冷却（Key 无效、余额不足）。 */
    @Synchronized
    private fun markFail(engine: String, ms: Long = ENGINE_COOLDOWN_MS, threshold: Int = 2) {
        val n = (failures[engine] ?: 0) + 1
        failures[engine] = n
        if (n >= threshold) {
            cooldownUntil[engine] = now() + ms
            failures.remove(engine)
        }
    }

    /** 测试用。 */
    @Synchronized
    internal fun resetState() {
        cache.clear(); cooldownUntil.clear(); failures.clear(); deepSeekNotice = null
    }

    // ---------------- 搜索 ----------------

    suspend fun search(
        query: String,
        limit: Int = 5,
        deepSeekApiKey: String? = null,
        withContent: Boolean = false,
    ): SearchResponse {
        val q = ANY_WS_RE.replace(query, " ").trim()
        if (q.isEmpty()) return SearchResponse(emptyList(), emptyList())
        val capped = limit.coerceIn(1, 8)
        val dsKey = deepSeekApiKey?.trim()?.ifBlank { null }
        val cacheKey = "${q.lowercase()}|$capped|$withContent|${dsKey != null}"
        synchronized(cache) {
            cache[cacheKey]?.let { e ->
                if (now() - e.at < CACHE_TTL_MS) return e.response.copy(cached = true)
                cache.remove(cacheKey)
            }
        }

        var notice: String? = null
        if (dsKey != null) {
            if (!inCooldown(ENGINE_DEEPSEEK)) {
                val ds = runInterruptibleIo { searchDeepSeek(q, capped, dsKey, withContent) }
                if (!ds.isNullOrEmpty()) {
                    val resp = SearchResponse(rank(q, listOf(ds)).take(capped), listOf(ENGINE_DEEPSEEK))
                    remember(cacheKey, resp)
                    return resp
                }
            }
            notice = deepSeekNotice
        }

        val enc = URLEncoder.encode(q, "UTF-8")
        val free = mutableListOf(
            ENGINE_BING to "https://cn.bing.com/search?q=$enc&setlang=zh-CN&ensearch=0",
            ENGINE_DDG to "https://html.duckduckgo.com/html/?q=$enc",
        )
        val usable = free.filterNot { inCooldown(it.first) }.ifEmpty { free }
        val lists = coroutineScope {
            usable.map { (engine, url) ->
                async(AppDispatchers.io) {
                    withTimeoutOrNull(TIMEOUT_MS + 3_000) { fetchEngine(engine, url, capped + 3) }.orEmpty()
                }
            }.awaitAll()
        }.filter { it.isNotEmpty() }.toMutableList()

        if (lists.isEmpty() && !inCooldown(ENGINE_DDG_LITE)) {
            val lite = runInterruptibleIo {
                fetchEngine(ENGINE_DDG_LITE, "https://lite.duckduckgo.com/lite/?q=$enc", capped + 3)
            }
            if (!lite.isNullOrEmpty()) lists += lite
        }
        if (lists.isEmpty()) return SearchResponse(emptyList(), emptyList(), notice)

        val ranked = rank(q, lists).take(capped)
        val engines = ranked.flatMap { it.engine.split('+') }.groupingBy { it }.eachCount()
            .entries.sortedByDescending { it.value }.map { it.key }
        val resp = SearchResponse(ranked, engines, notice)
        remember(cacheKey, resp)
        return resp
    }

    private fun remember(key: String, resp: SearchResponse) {
        synchronized(cache) { cache[key] = CacheEntry(now(), resp) }
    }

    private suspend fun <T> runInterruptibleIo(block: () -> T): T? =
        kotlinx.coroutines.withContext(AppDispatchers.io) { runCatching(block).getOrNull() }

    private fun fetchEngine(engine: String, url: String, limit: Int): List<SearchResult> {
        val html = fetchHtml(url)
        if (html == null) {
            markFail(engine)
            return emptyList()
        }
        val res = when (engine) {
            ENGINE_BING -> parseBingHtml(html, limit)
            ENGINE_DDG_LITE -> parseDuckDuckGoHtml(html, limit, engine = ENGINE_DDG_LITE)
            else -> parseDuckDuckGoHtml(html, limit)
        }
        // 页面拿到了但一条结果都解析不出：多半是验证码/改版页，也按失败计
        if (res.isEmpty()) markFail(engine) else markOk(engine)
        return res
    }

    private fun searchDeepSeek(query: String, limit: Int, apiKey: String, withContent: Boolean): List<SearchResult> {
        val payload = JSONObject()
            .put("query", query)
            // 按次计费，多要几条用来重排不额外花钱
            .put("count", (limit + 4).coerceAtMost(20))
            .put("need_content", withContent)
            .toString()
        val req = Request.Builder()
            .url("https://api.deepseek.com/v1/tools/search")
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .header("User-Agent", AiClient.USER_AGENT)
            .post(payload.toRequestBody(JSON_MEDIA))
            .build()
        val body = try {
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    when (resp.code) {
                        401, 403 -> {
                            deepSeekNotice = "DeepSeek 搜索 Key 无效或无权限，已改用免 Key 搜索"
                            markFail(ENGINE_DEEPSEEK, 30 * 60_000L, threshold = 1)
                        }
                        402 -> {
                            deepSeekNotice = "DeepSeek 账户余额不足，搜索已改用免 Key 引擎"
                            markFail(ENGINE_DEEPSEEK, 30 * 60_000L, threshold = 1)
                        }
                        429 -> {
                            deepSeekNotice = "DeepSeek 搜索被限流，本次改用免 Key 引擎"
                            markFail(ENGINE_DEEPSEEK, 30_000L, threshold = 1)
                        }
                        else -> {
                            deepSeekNotice = "DeepSeek 搜索暂时不可用（HTTP ${resp.code}），已改用免 Key 引擎"
                            markFail(ENGINE_DEEPSEEK, 2 * 60_000L)
                        }
                    }
                    return emptyList()
                }
                resp.body?.string()
            }
        } catch (e: IOException) {
            deepSeekNotice = "DeepSeek 搜索连接失败，已改用免 Key 引擎"
            markFail(ENGINE_DEEPSEEK, 2 * 60_000L)
            return emptyList()
        } ?: return emptyList()
        markOk(ENGINE_DEEPSEEK)
        deepSeekNotice = null
        return parseDeepSeekSearch(body)
    }

    internal fun parseDeepSeekSearch(body: String): List<SearchResult> {
        val arr = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull() ?: return emptyList()
        val out = ArrayList<SearchResult>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            val url = item.optString("url").trim()
            val title = cleanText(item.optString("title"))
            val summary = cleanText(item.optString("summary")).ifBlank { cleanText(item.optString("snippet")) }
            if (title.isEmpty() && summary.isEmpty()) continue
            out += SearchResult(
                title = title.ifBlank { url },
                snippet = summary.take(MAX_SNIPPET_LEN),
                url = url,
                engine = ENGINE_DEEPSEEK,
                site = item.optString("site_name").trim().ifBlank { siteOf(url) },
                date = item.optString("date").trim().take(20),
                content = cleanText(item.optString("content")).take(MAX_CONTENT_LEN),
            )
        }
        return out
    }

    private fun fetchHtml(url: String): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA_MOBILE)
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            .get()
            .build()
        http.newCall(req).execute().use { resp -> if (resp.isSuccessful) resp.body?.string() else null }
    }.getOrNull()

    // ---------------- 重排 ----------------

    /** 查询词切成可匹配的小单元：中文按二元组，英文/数字按词。 */
    internal fun queryTokens(query: String): Set<String> {
        val lower = query.lowercase()
        val out = LinkedHashSet<String>()
        CJK_RUN_RE.findAll(lower).forEach { m ->
            val run = m.value
            if (run.length == 1) out += run
            else for (i in 0 until run.length - 1) out += run.substring(i, i + 2)
        }
        LATIN_RUN_RE.findAll(lower).forEach { m -> if (m.value.length >= 2 || m.value.all { it.isDigit() }) out += m.value }
        val meaningful = out - INTENT_TOKENS
        return meaningful.ifEmpty { out }
    }

    internal fun relevance(tokens: Set<String>, text: String): Double {
        if (tokens.isEmpty() || text.isEmpty()) return 0.0
        val t = text.lowercase()
        return tokens.count { t.contains(it) }.toDouble() / tokens.size
    }

    /**
     * 合并多个引擎的结果：同一网页去重（多引擎都搜到的加分），再按
     * 标题/摘要与查询词的重合度 + 原始排名 + 地址类网站加成 排序。
     */
    internal fun rank(query: String, lists: List<List<SearchResult>>): List<SearchResult> {
        val tokens = queryTokens(query)
        val addressIntent = ADDRESS_INTENT.any { query.contains(it) }
        val merged = LinkedHashMap<String, SearchResult>()
        val hits = HashMap<String, Int>()
        val bestRank = HashMap<String, Int>()
        for (list in lists) {
            list.forEachIndexed { idx, r ->
                val key = normalizeUrl(r.url).ifBlank { r.title }
                val prev = merged[key]
                hits[key] = (hits[key] ?: 0) + 1
                bestRank[key] = minOf(bestRank[key] ?: idx, idx)
                merged[key] = if (prev == null) r else prev.copy(
                    snippet = if (r.snippet.length > prev.snippet.length) r.snippet else prev.snippet,
                    content = prev.content.ifBlank { r.content },
                    date = prev.date.ifBlank { r.date },
                    engine = if (prev.engine.split('+').contains(r.engine)) prev.engine else "${prev.engine}+${r.engine}",
                )
            }
        }
        return merged.map { (key, r) ->
            val lowUrl = r.url.lowercase()
            var score = 0.5 * relevance(tokens, r.title) +
                0.3 * relevance(tokens, r.snippet + " " + r.content) +
                0.2 / (1 + (bestRank[key] ?: 0))
            if ((hits[key] ?: 1) > 1) score += 0.1
            if (addressIntent && POI_SITES.any { lowUrl.contains(it) }) score += 0.1
            if (addressIntent && extractAddresses(r.title + " " + r.snippet).isNotEmpty()) score += 0.1
            r.copy(score = score, site = r.site.ifBlank { siteOf(r.url) })
        }.sortedByDescending { it.score }
    }

    internal fun normalizeUrl(url: String): String {
        val u = url.trim().toHttpUrlOrNull() ?: return url.trim().lowercase()
        val host = u.host.lowercase().removePrefix("www.").removePrefix("m.")
        val path = u.encodedPath.trimEnd('/')
        val query = (0 until u.querySize)
            .map { u.queryParameterName(it) to u.queryParameterValue(it) }
            .filterNot { (k, _) -> k.startsWith("utm_") || k == "spm" || k == "from" || k == "ref" }
            .joinToString("&") { (k, v) -> "$k=${v.orEmpty()}" }
        return host + path + if (query.isEmpty()) "" else "?$query"
    }

    internal fun siteOf(url: String): String =
        url.trim().toHttpUrlOrNull()?.host?.lowercase()?.removePrefix("www.").orEmpty()

    // ---------------- 地址抽取 ----------------

    /** 从网页文字里抽出带门牌号的中文地址，按出现顺序去重，最多 [max] 条。 */
    fun extractAddresses(text: String, max: Int = 5): List<String> {
        if (text.isEmpty()) return emptyList()
        val src = if (text.length > 20_000) text.substring(0, 20_000) else text
        val out = LinkedHashSet<String>()
        for (m in ADDRESS_RE.findAll(src)) {
            val a = trimAddressLead(m.value)
            if (a.length >= 5) out += a
            if (out.size >= max) break
        }
        return out.toList()
    }

    /**
     * 正则是贪婪的，会把“XX小区位于”“南门在”之类的前文一起吞进来。
     * 在匹配里找最后一个引导词，切掉它之前的部分——前提是剩下的仍然是一条完整地址。
     */
    private fun trimAddressLead(raw: String): String {
        var a = raw
        while (true) {
            var cut = -1
            for (lead in ADDRESS_LEADS) {
                var i = a.lastIndexOf(lead)
                while (i >= 0) {
                    val rest = a.substring(i + lead.length).trimStart(':', '：', ' ')
                    if (rest.length >= 5 && ADDRESS_RE.matches(rest)) {
                        cut = maxOf(cut, a.length - rest.length)
                        break
                    }
                    i = if (i == 0) -1 else a.lastIndexOf(lead, i - 1)
                }
            }
            if (cut <= 0) return a
            a = a.substring(cut)
        }
    }

    // ---------------- 读网页 ----------------

    /**
     * 读一个网页的正文。[find] 给了就只返回含这些关键词（空格分隔，任一命中）的前后片段。
     * 有 DeepSeek Key 时先用 DeepSeek Fetch API（能处理需要渲染的页面），失败再本地抓取。
     */
    fun fetchPage(url: String, find: String? = null, deepSeekApiKey: String? = null): PageText {
        val start = url.trim().toHttpUrlOrNull()
            ?: throw IOException("不是合法的网址: $url")
        requirePublic(start)
        val dsKey = deepSeekApiKey?.trim()?.ifBlank { null }
        var page: Triple<String, String, String>? = null // title, text, source
        if (dsKey != null && !inCooldown("deepseek_fetch")) {
            page = runCatching { fetchViaDeepSeek(start.toString(), dsKey) }.getOrNull()
        }
        if (page == null) page = fetchDirect(start)
        val (title, text, source) = page
        val keywords = find?.split(Regex("""[\s,，、;；|]+"""))?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (keywords.isNotEmpty()) {
            val excerpts = excerpts(text, keywords)
            if (excerpts.isNotEmpty()) {
                return PageText(start.toString(), title, excerpts, source, truncated = true, matched = true)
            }
            val head = text.take(1_500)
            return PageText(start.toString(), title, head, source, truncated = text.length > head.length, matched = false)
        }
        val body = text.take(PAGE_TEXT_LIMIT)
        return PageText(start.toString(), title, body, source, truncated = text.length > body.length)
    }

    private fun fetchViaDeepSeek(url: String, apiKey: String): Triple<String, String, String>? {
        val req = Request.Builder()
            .url("https://api.deepseek.com/v1/tools/fetch")
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .header("User-Agent", AiClient.USER_AGENT)
            .post(JSONObject().put("url", url).toString().toRequestBody(JSON_MEDIA))
            .build()
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                if (resp.code in setOf(401, 402, 403)) markFail("deepseek_fetch", 30 * 60_000L, threshold = 1)
                return null
            }
            val o = JSONObject(resp.body?.string().orEmpty())
            val content = o.optString("content").trim()
            if (content.isEmpty()) return null
            return Triple(cleanText(o.optString("title")), tidyText(content), "deepseek_fetch")
        }
    }

    private fun fetchDirect(start: HttpUrl): Triple<String, String, String> {
        var url = start
        repeat(5) {
            requirePublic(url)
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA_MOBILE)
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .header("Accept", "text/html,application/xhtml+xml,text/plain;q=0.9,*/*;q=0.5")
                .get()
                .build()
            pageHttp.newCall(req).execute().use { resp ->
                if (resp.isRedirect) {
                    val next = resp.header("Location")?.let { url.resolve(it) }
                        ?: throw IOException("网页重定向地址无效")
                    url = next
                    return@repeat
                }
                if (!resp.isSuccessful) throw IOException("网页打不开（HTTP ${resp.code}）")
                val body = resp.body ?: throw IOException("网页内容为空")
                val type = body.contentType()
                if (type != null && type.type != "text" && !type.subtype.contains("html") && !type.subtype.contains("xml")) {
                    throw IOException("不是网页（${type.type}/${type.subtype}），无法读取")
                }
                val bytes = readLimited(body.byteStream(), MAX_PAGE_BYTES)
                val html = decodeBytes(bytes, type?.charset())
                val (title, text) = htmlToText(html)
                if (text.isBlank()) throw IOException("网页没有可读的正文（可能需要登录或由脚本渲染）")
                return Triple(title, text, "direct")
            }
        }
        throw IOException("网页重定向次数过多")
    }

    private fun readLimited(input: java.io.InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < max) {
            val n = input.read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    internal fun decodeBytes(bytes: ByteArray, headerCharset: Charset?): String {
        val sniffed = META_CHARSET_RE.find(String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1))
            ?.groupValues?.get(1)
        val name = headerCharset?.name() ?: sniffed
        val cs = when (name?.lowercase()) {
            null -> Charsets.UTF_8
            "gb2312", "gbk", "gb18030", "x-gbk" -> runCatching { Charset.forName("GB18030") }.getOrDefault(Charsets.UTF_8)
            else -> runCatching { Charset.forName(name) }.getOrDefault(Charsets.UTF_8)
        }
        return String(bytes, cs)
    }

    /** 粗略的正文抽取：去掉脚本/样式/导航/页脚，块级标签换行，返回 (标题, 正文)。 */
    internal fun htmlToText(html: String): Pair<String, String> {
        val title = TITLE_RE.find(html)?.let { cleanText(it.groupValues[1]) }.orEmpty()
        var s = COMMENT_RE.replace(html, " ")
        s = DROP_BLOCK_RE.replace(s, " ")
        s = BLOCK_END_RE.replace(s, "\n")
        s = TAG_RE.replace(s, " ")
        return title to tidyText(decodeHtml(s))
    }

    private fun tidyText(s: String): String =
        s.lineSequence()
            .map { WS_RE.replace(it, " ").trim() }
            .filter { it.length >= 2 }
            .joinToString("\n")

    /** 关键词前后各取一段，重叠的合并，最多 6 段、约 2500 字。 */
    internal fun excerpts(text: String, keywords: List<String>, radius: Int = 120): String {
        val lower = text.lowercase()
        val ranges = mutableListOf<IntRange>()
        for (k in keywords) {
            val kl = k.lowercase()
            var from = 0
            var found = 0
            while (found < 4) {
                val i = lower.indexOf(kl, from)
                if (i < 0) break
                ranges += maxOf(0, i - radius)..minOf(text.length - 1, i + kl.length + radius)
                from = i + kl.length
                found++
            }
        }
        if (ranges.isEmpty()) return ""
        ranges.sortBy { it.first }
        val merged = mutableListOf<IntRange>()
        for (r in ranges) {
            val last = merged.lastOrNull()
            if (last != null && r.first <= last.last + 1) {
                merged[merged.size - 1] = last.first..maxOf(last.last, r.last)
            } else merged += r
        }
        val sb = StringBuilder()
        for (r in merged.take(6)) {
            if (sb.length > 2_500) break
            if (sb.isNotEmpty()) sb.append("\n…\n")
            sb.append(text.substring(r.first, r.last + 1).replace('\n', ' ').trim())
        }
        return sb.toString()
    }

    private fun requirePublic(url: HttpUrl) {
        if (url.scheme != "http" && url.scheme != "https") throw IOException("只能读取 http/https 网页")
        val host = url.host.lowercase()
        if (isBlockedHostName(host)) throw IOException("不允许读取本机或局域网地址")
        val addrs = try {
            InetAddress.getAllByName(host)
        } catch (e: Exception) {
            throw IOException("无法解析网址的域名: $host")
        }
        if (addrs.any { isPrivateAddress(it) }) throw IOException("不允许读取本机或局域网地址")
    }

    internal fun isBlockedHostName(host: String): Boolean {
        val h = host.lowercase().trim('.', '[', ']')
        if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".lan") ||
            h.endsWith(".internal") || h.endsWith(".home") || h.endsWith(".arpa")
        ) return true
        // IP 字面量直接判断，不必解析
        val isIpLiteral = h.contains(':') || Regex("""^\d{1,3}(\.\d{1,3}){3}$""").matches(h)
        if (!isIpLiteral) return false
        val addr = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return true
        return isPrivateAddress(addr)
    }

    private fun isPrivateAddress(a: InetAddress): Boolean {
        if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress ||
            a.isSiteLocalAddress || a.isMulticastAddress
        ) return true
        val b = a.address
        if (b.size == 4) {
            val b0 = b[0].toInt() and 0xff
            val b1 = b[1].toInt() and 0xff
            if (b0 == 0) return true
            if (b0 == 100 && b1 in 64..127) return true // CGNAT
            if (b0 == 198 && (b1 == 18 || b1 == 19)) return true
        }
        if (a is Inet6Address && b.size == 16) {
            val b0 = b[0].toInt() and 0xff
            if (b0 and 0xfe == 0xfc) return true // fc00::/7 ULA
            // IPv4 映射地址 ::ffff:a.b.c.d
            if ((0 until 10).all { b[it].toInt() == 0 } && b[10].toInt() and 0xff == 0xff && b[11].toInt() and 0xff == 0xff) {
                return isPrivateAddress(InetAddress.getByAddress(b.copyOfRange(12, 16)))
            }
        }
        return false
    }

    // ---------------- 结果页解析 ----------------

    internal fun parseDuckDuckGoHtml(
        html: String,
        limit: Int = 5,
        engine: String = ENGINE_DDG
    ): List<SearchResult> {
        val links = DDG_LINK_RE.findAll(html).toList()
        val snippets = DDG_SNIPPET_RE.findAll(html).toList()
        val out = ArrayList<SearchResult>(minOf(links.size, limit))
        for (i in links.indices) {
            if (out.size >= limit) break
            val rawHref = decodeHtml(links[i].groupValues[1])
            val url = unwrapDdgUrl(rawHref).let { if (it.startsWith("//")) "https:$it" else it }
            // 广告位
            if (url.contains("duckduckgo.com/y.js")) continue
            val title = cleanText(links[i].groupValues[2])
            val snippet = snippets.getOrNull(i)?.let { cleanText(it.groupValues[1]) }.orEmpty()
                .take(MAX_SNIPPET_LEN)
            if (title.isNotEmpty()) out.add(SearchResult(title, snippet, url, engine, site = siteOf(url)))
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
            val url = unwrapBingUrl(decodeHtml(linkMatch.groupValues[1]))
            val title = cleanText(linkMatch.groupValues[2])
            val snippet = P_RE.find(content)?.let { cleanText(it.groupValues[1]) }.orEmpty()
                .take(MAX_SNIPPET_LEN)
            if (title.isNotEmpty()) out.add(SearchResult(title, snippet, url, ENGINE_BING, site = siteOf(url)))
        }
        return out
    }

    internal fun unwrapDdgUrl(href: String): String {
        val idx = href.indexOf("uddg=")
        if (idx < 0) return href
        val encoded = href.substring(idx + 5).substringBefore('&')
        return runCatching { URLDecoder.decode(encoded, "UTF-8") }.getOrDefault(href)
    }

    /** Bing 的跳转链接 `bing.com/ck/a?...&u=a1<base64url>` 还原成真实网址。 */
    internal fun unwrapBingUrl(href: String): String {
        if (!href.contains("bing.com/ck/a")) return href
        val u = Regex("""[?&]u=a1([A-Za-z0-9_\-]+)""").find(href)?.groupValues?.get(1) ?: return href
        val decoded = base64UrlDecode(u)?.let { String(it, Charsets.UTF_8) } ?: return href
        return if (decoded.startsWith("http://") || decoded.startsWith("https://")) decoded else href
    }

    /** java.util.Base64 要 API 26，这里自己解 base64url（可无填充）。 */
    internal fun base64UrlDecode(s: String): ByteArray? {
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        val out = ByteArrayOutputStream()
        var buffer = 0
        var bits = 0
        for (c in s) {
            if (c == '=') break
            val v = alphabet.indexOf(if (c == '+') '-' else if (c == '/') '_' else c)
            if (v < 0) return null
            buffer = (buffer shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.write((buffer shr bits) and 0xff)
            }
        }
        return out.toByteArray()
    }

    private fun cleanText(raw: String): String =
        ANY_WS_RE.replace(decodeHtml(TAG_RE.replace(raw, " ")), " ").trim()

    private val NAMED_ENTITIES = mapOf(
        "&amp;" to "&", "&lt;" to "<", "&gt;" to ">", "&quot;" to "\"", "&#39;" to "'", "&apos;" to "'",
        "&nbsp;" to " ", "&middot;" to "·", "&mdash;" to "—", "&ndash;" to "–", "&hellip;" to "…",
        "&rarr;" to "→", "&larr;" to "←", "&yen;" to "¥", "&copy;" to "©", "&ensp;" to " ", "&emsp;" to " ",
        "&ldquo;" to "“", "&rdquo;" to "”", "&lsquo;" to "‘", "&rsquo;" to "’", "&times;" to "×",
    )

    private fun decodeHtml(s: String): String {
        if (!s.contains('&')) return s
        var out = Regex("&#[xX]([0-9a-fA-F]{1,6});").replace(s) { m ->
            m.groupValues[1].toIntOrNull(16)?.let(::codePointString) ?: m.value
        }
        out = Regex("&#([0-9]{1,7});").replace(out) { m ->
            m.groupValues[1].toIntOrNull()?.let(::codePointString) ?: m.value
        }
        // &amp; 最后替换，避免 “&amp;lt;” 被解两次
        for ((k, v) in NAMED_ENTITIES) if (k != "&amp;") out = out.replace(k, v)
        return out.replace("&amp;", "&")
    }

    private fun codePointString(cp: Int): String? =
        if (Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else null
}

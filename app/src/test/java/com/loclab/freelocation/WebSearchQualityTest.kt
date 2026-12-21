package com.loclab.freelocation

import com.loclab.freelocation.ai.AiClient
import com.loclab.freelocation.ai.WebSearchHelper
import com.loclab.freelocation.ai.WebSearchHelper.SearchResult
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.charset.Charset

class WebSearchQualityTest {

    @Test
    fun extractsChineseStreetAddresses() {
        val text = "示例花园小区位于浙江省杭州市西湖区示范西路16号，另有南门在人民西路3-1号。联系电话 0571-1234567"
        val found = WebSearchHelper.extractAddresses(text)
        assertTrue(found.toString(), found.any { it.endsWith("示范西路16号") && it.startsWith("浙江省") })
        assertTrue(found.toString(), found.any { it.endsWith("人民西路3-1号") })
        assertFalse(found.any { it.startsWith("位于") })
    }

    @Test
    fun unwrapsBingRedirectUrls() {
        // "https://example.com/a?b=1" 的 base64url
        val href = "https://www.bing.com/ck/a?!&&p=abc&u=a1aHR0cHM6Ly9leGFtcGxlLmNvbS9hP2I9MQ&ntb=1"
        assertEquals("https://example.com/a?b=1", WebSearchHelper.unwrapBingUrl(href))
        assertEquals("https://plain.example/x", WebSearchHelper.unwrapBingUrl("https://plain.example/x"))
    }

    @Test
    fun ranksAndDedupesAcrossEngines() {
        val bing = listOf(
            SearchResult("无关新闻", "今天天气不错", "https://news.example/1", "bing_cn"),
            SearchResult("示例花园小区地址", "杭州西湖区示范西路16号", "https://m.example.com/p?utm_source=x", "bing_cn"),
        )
        val ddg = listOf(
            SearchResult("示例花园小区地址", "杭州 示例花园", "https://www.example.com/p", "duckduckgo"),
        )
        val ranked = WebSearchHelper.rank("杭州 示例花园 地址", listOf(bing, ddg))
        assertEquals(2, ranked.size)
        assertTrue(ranked[0].title.contains("示例花园"))
        assertTrue(ranked[0].engine.contains("+"))
        assertEquals(
            WebSearchHelper.normalizeUrl("https://www.example.com/p"),
            WebSearchHelper.normalizeUrl("https://m.example.com/p?utm_source=x&spm=1")
        )
    }

    @Test
    fun blocksLocalHosts() {
        listOf("localhost", "127.0.0.1", "10.0.0.2", "192.168.1.1", "printer.local", "[::1]", "169.254.1.1")
            .forEach { assertTrue(it, WebSearchHelper.isBlockedHostName(it)) }
        listOf("example.com", "8.8.8.8", "map.baidu.com")
            .forEach { assertFalse(it, WebSearchHelper.isBlockedHostName(it)) }
    }

    @Test
    fun extractsPageTextAndExcerpts() {
        val html = """
            <html><head><title>黄山 &middot; 攻略</title><script>var x = "开放时间 假的";</script></head>
            <body><nav>首页 导航</nav><p>黄山景区开放时间为 7:00-18:00，旺季延长。</p>
            <div>门票 80 元。</div><footer>版权所有</footer></body></html>
        """.trimIndent()
        val (title, text) = WebSearchHelper.htmlToText(html)
        assertEquals("黄山 · 攻略", title)
        assertTrue(text.contains("7:00-18:00"))
        assertFalse(text.contains("假的"))
        assertFalse(text.contains("版权所有"))
        val ex = WebSearchHelper.excerpts(text, listOf("开放时间"), radius = 10)
        assertTrue(ex, ex.contains("开放时间"))
        assertEquals("", WebSearchHelper.excerpts(text, listOf("停车场")))
    }

    @Test
    fun decodesGbkPagesFromMetaCharset() {
        val html = "<meta charset=\"gbk\"><p>杭州西湖区</p>"
        val bytes = html.toByteArray(Charset.forName("GB18030"))
        assertTrue(WebSearchHelper.decodeBytes(bytes, null).contains("杭州西湖区"))
    }

    @Test
    fun parsesDeepSeekSearchResponse() {
        val body = JSONObject()
            .put("results", JSONArray()
                .put(JSONObject()
                    .put("title", "示例花园")
                    .put("url", "https://example.com/a")
                    .put("snippet", "短摘要")
                    .put("summary", "更完整的摘要：西湖区示范西路16号")
                    .put("site_name", "示例网")
                    .put("date", "2026-11-01")
                    .put("rerank_score", 0.9)))
            .toString()
        val res = WebSearchHelper.parseDeepSeekSearch(body)
        assertEquals(1, res.size)
        assertEquals("示例网", res[0].site)
        assertTrue(res[0].snippet.contains("示范西路"))
        assertEquals("deepseek_search", res[0].engine)
    }

    @Test
    fun parsesNativeSearchSourcesAndQueries() {
        val steps = JSONArray().put(JSONObject()
            .put("index", 0)
            .put("calls", JSONArray().put(JSONObject()
                .put("id", "c1")
                .put("type", "deepseek_web_search")
                .put("action", JSONObject().put("query", "黄山 开放时间"))
                .put("sources", JSONArray().put(JSONObject()
                    .put("title", "黄山景区官网").put("url", "https://huangshan.example/"))))))
        val msg = JSONObject()
            .put("content", "开放时间 7:00-18:00")
            .put("server_tool_calls", steps)
            .put("annotations", JSONArray().put(JSONObject()
                .put("type", "url_citation")
                .put("url_citation", JSONObject().put("url", "https://huangshan.example/").put("title", "黄山景区官网"))))
        val sources = AiClient.parseWebSources(msg)
        assertEquals(1, sources.size)
        assertEquals("黄山景区官网", sources[0].title)
        assertEquals(listOf("黄山 开放时间"), AiClient.parseNativeQueries(steps))
    }
}

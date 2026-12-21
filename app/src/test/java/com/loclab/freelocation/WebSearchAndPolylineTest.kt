package com.loclab.freelocation

import com.loclab.freelocation.ai.AiClient
import com.loclab.freelocation.ai.WebSearchHelper
import com.loclab.freelocation.util.OsrmRouteHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchAndPolylineTest {

    @Test
    fun decodesValhallaPrecision6Polyline() {
        // Encode (30.286520, 120.119860) -> (30.286459, 120.119051) at 1e6
        fun encVal(v: Long): String {
            var n = if (v < 0) (v shl 1).inv() else (v shl 1)
            val sb = StringBuilder()
            while (n >= 0x20) {
                sb.append((((0x20L or (n and 0x1fL)) + 63L).toInt()).toChar())
                n = n shr 5
            }
            sb.append(((n + 63L).toInt()).toChar())
            return sb.toString()
        }
        val encoded = encVal(30286520) + encVal(120119860) + encVal(-61) + encVal(-809)
        val pts = OsrmRouteHelper.decodePolyline6(encoded)
        assertEquals(2, pts.size)
        assertEquals(30.286520, pts[0].latitude, 1e-6)
        assertEquals(120.119860, pts[0].longitude, 1e-6)
        assertEquals(30.286459, pts[1].latitude, 1e-6)
        assertEquals(120.119051, pts[1].longitude, 1e-6)
    }

    @Test
    fun parsesDuckDuckGoAndBingHtmlSnippets() {
        val ddg = """
            <a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fa&amp;rut=1">示例花园 &amp; 杭州</a>
            <a class="result__snippet">位于西湖区<b>示范西路</b>16号&#39;小区</a>
        """.trimIndent()
        val ddgRes = WebSearchHelper.parseDuckDuckGoHtml(ddg, limit = 5)
        assertEquals(1, ddgRes.size)
        assertEquals("https://example.com/a", ddgRes[0].url)
        assertEquals("示例花园 & 杭州", ddgRes[0].title)
        assertTrue(ddgRes[0].snippet.contains("示范西路"))

        val bing = """
            <li class="b_algo"><h2><a href="https://example.com/b">黄山步行路线</a></h2><p>游客中心 &rarr; <b>光明顶</b></p></li>
        """.trimIndent()
        val bingRes = WebSearchHelper.parseBingHtml(bing, limit = 5)
        assertEquals(1, bingRes.size)
        assertEquals("https://example.com/b", bingRes[0].url)
        assertEquals("黄山步行路线", bingRes[0].title)
        assertTrue(bingRes[0].snippet.contains("光明顶"))
    }

    @Test
    fun detectsProviderNativeWebSearchKind() {
        assertEquals(
            AiClient.NativeSearchKind.QWEN,
            AiClient.detectNativeSearchKind("https://dashscope.aliyuncs.com/compatible-mode/v1")
        )
        assertEquals(
            AiClient.NativeSearchKind.QWEN,
            AiClient.detectNativeSearchKind("https://dashscope-intl.aliyuncs.com/compatible-mode/v1")
        )
        assertEquals(
            AiClient.NativeSearchKind.ZHIPU,
            AiClient.detectNativeSearchKind("https://open.bigmodel.cn/api/paas/v4")
        )
        assertEquals(
            AiClient.NativeSearchKind.MOONSHOT,
            AiClient.detectNativeSearchKind("https://api.moonshot.cn/v1")
        )
        assertEquals(
            AiClient.NativeSearchKind.MOONSHOT,
            AiClient.detectNativeSearchKind("https://api.moonshot.ai/v1")
        )
        assertEquals(
            AiClient.NativeSearchKind.OPENROUTER,
            AiClient.detectNativeSearchKind("https://openrouter.ai/api/v1")
        )
        assertEquals(
            AiClient.NativeSearchKind.DEEPSEEK,
            AiClient.detectNativeSearchKind("https://api.deepseek.com")
        )
        assertEquals(
            AiClient.NativeSearchKind.NONE,
            AiClient.detectNativeSearchKind("https://opencode.ai/inference/go/openai/v1")
        )
        assertEquals(
            AiClient.NativeSearchKind.NONE,
            AiClient.detectNativeSearchKind("https://api.openai.com/v1")
        )
        assertEquals(
            AiClient.NativeSearchKind.NONE,
            AiClient.detectNativeSearchKind("https://relay.example.com/v1")
        )
    }
}

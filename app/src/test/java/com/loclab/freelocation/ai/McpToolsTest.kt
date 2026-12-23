package com.loclab.freelocation.ai

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class McpToolsTest {

    private val web = MockWebServer()
    private val auth = CopyOnWriteArrayList<String?>()

    /** 一个最小的 MCP 服务器：工具分两页，要令牌。 */
    private fun start(status: Int = 200): McpServer {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                auth.add(request.headers["Authorization"])
                if (status != 200) return MockResponse.Builder().code(status).addHeader("Location", "https://example.com/").build()
                if (request.method != "POST") return MockResponse.Builder().code(405).build()
                val m = JSONObject(request.body!!.utf8())
                if (!m.has("id")) return MockResponse.Builder().code(202).build()
                val p = m.optJSONObject("params") ?: JSONObject()
                val result = when (m.getString("method")) {
                    "initialize" -> """{"protocolVersion":"2025-06-18","capabilities":{"tools":{}},"serverInfo":{"name":"t","version":"1"}}"""
                    "tools/list" -> if (p.optString("cursor").isEmpty())
                        """{"tools":[{"name":"look","description":"看","inputSchema":{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]},"annotations":{"readOnlyHint":true}}],"nextCursor":"2"}"""
                    else """{"tools":[{"name":"write","inputSchema":{"type":"object"}}]}"""
                    else -> if (p.getString("name") == "look")
                        """{"content":[{"type":"text","text":"找到 ${p.getJSONObject("arguments").getString("q")}"}]}"""
                    else """{"content":[{"type":"text","text":"没有权限"}],"isError":true}"""
                }
                return MockResponse.Builder().addHeader("Content-Type", "application/json")
                    .body("""{"jsonrpc":"2.0","id":${m.get("id").let { if (it is String) JSONObject.quote(it) else it }},"result":$result}""").build()
            }
        }
        web.start()
        return McpStore.parse(web.url("/mcp").toString(), "测试", "abc").single()
    }

    @After
    fun stop() = web.close()

    @Test
    fun listsAllPagesAndCallsTools() = runBlocking {
        val link = McpLink.open(start())
        val tools = link.tools()
        assertEquals(listOf("look" to true, "write" to false), tools.map { it.name to it.readOnly })
        assertEquals("q", JSONObject(tools[0].schema).getJSONArray("required").getString(0))

        val ok = JSONObject(link.call("look", JsonObject(mapOf("q" to JsonPrimitive("外滩")))))
        assertTrue(ok.getBoolean("ok"))
        assertEquals("找到 外滩", ok.getString("result"))
        val bad = JSONObject(link.call("write", JsonObject(emptyMap())))
        assertFalse(bad.getBoolean("ok"))
        assertEquals("没有权限", bad.getString("error"))
        link.close()
        assertTrue(auth.toString(), auth.isNotEmpty() && auth.all { it == "Bearer abc" })
    }

    @Test
    fun explainsWhyItCannotConnect() {
        fun why(status: Int): String {
            val s = start(status)
            return McpLink.explain(runCatching { runBlocking { McpLink.probe(s) } }.exceptionOrNull()!!)
        }
        assertTrue(why(401).contains("令牌"))
        assertEquals("连不上，确认服务器开着、手机能访问到",
            McpLink.explain(runCatching { runBlocking { McpLink.probe(McpServer("x", "x", "http://127.0.0.1:1/mcp")) } }.exceptionOrNull()!!))
    }

    /** 跳转不能跟：请求头里有令牌。 */
    @Test
    fun doesNotFollowRedirects() {
        val s = start(307)
        val e = runCatching { runBlocking { McpLink.probe(s) } }.exceptionOrNull()!!
        assertTrue(McpLink.explain(e), McpLink.explain(e).contains("跳转"))
    }

    @Test
    fun readsUrlsAndSharedJsonConfig() {
        val s = McpStore.parse(""" {"mcpServers":{"a":{"url":"https://a.com/mcp","headers":{"X-Key":"k"}},"b":{"httpUrl":"http://10.0.0.2:3000/mcp"}}} """)
        assertEquals(listOf("a", "b"), s.map { it.name })
        assertEquals(mapOf("X-Key" to "k"), s[0].headers)
        assertEquals("example.com", McpStore.parse("https://example.com/mcp").single().name)
        for (bad in listOf("", "example.com", "{", "{}", """{"mcpServers":{"a":{"command":"npx"}}}"""))
            assertThrows(bad, IllegalArgumentException::class.java) { McpStore.parse(bad) }
    }

    @Test
    fun gitHubOnlyGetsTheToolsetsWeNeed() {
        val gh = McpStore.parse(McpStore.GITHUB_URL, "GitHub", "t").single()
        assertEquals("repos,pull_requests,actions", gh.headers["X-MCP-Toolsets"])
        assertNull(McpStore.parse("https://example.com/mcp").single().headers["X-MCP-Toolsets"])
    }

    @Test
    fun toolNamesAreValidAndUnique() {
        val s = McpServer("ab12", "我的服务器", "https://x")
        val taken = HashSet<String>()
        for (t in listOf("get.file", "get/file", "x".repeat(100), "x".repeat(101))) {
            val n = McpSession.toolName(s, t, taken)
            assertTrue(n, Regex("[a-zA-Z0-9_-]{1,64}").matches(n) && taken.add(n))
        }
        assertTrue(taken.first().startsWith("mcp_ab12_"))
    }
}

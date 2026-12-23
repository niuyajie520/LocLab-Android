package com.loclab.freelocation.ai

import android.content.Context
import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.util.KeyStoreCipher
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.sse.SSE
import io.ktor.client.request.HttpRequestBuilder
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpError
import io.modelcontextprotocol.kotlin.sdk.client.mcpStreamableHttpTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsRequest
import io.modelcontextprotocol.kotlin.sdk.types.PaginatedRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 外部工具服务器上的一个工具。[readOnly] 是服务器自己声明的「只读」。 */
data class McpToolInfo(val name: String, val description: String, val schema: String, val readOnly: Boolean) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("description", description).put("schema", schema).put("read_only", readOnly)

    companion object {
        fun fromJson(o: JSONObject) = McpToolInfo(o.getString("name"), o.optString("description"), o.optString("schema", "{}"), o.optBoolean("read_only"))
    }
}

/** 一个外部工具服务器（MCP）。[tools] 是上次连上时拿到的清单，这样平时聊天不用先连一遍。 */
data class McpServer(
    val id: String,
    val name: String,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val enabled: Boolean = true,
    val tools: List<McpToolInfo> = emptyList(),
)

/** 外部工具服务器的清单。和 AI 配置放在同一个私有文件（Xposed 读不到），请求头里有令牌，加密存。 */
class McpStore(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences(AiConfig.PREFS_NAME, Context.MODE_PRIVATE)
    private val cipher = KeyStoreCipher(AiConfig.KEY_ALIAS)

    fun all(): List<McpServer> {
        val arr = runCatching { JSONArray(sp.getString(KEY, "[]")) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }.map { o ->
            val headers = runCatching { JSONObject(cipher.decryptOrEmpty(o.optString("headers"))) }.getOrDefault(JSONObject())
            val tools = o.optJSONArray("tools") ?: JSONArray()
            McpServer(
                o.getString("id"), o.optString("name"), o.optString("url"),
                headers.keys().asSequence().associateWith { headers.getString(it) },
                o.optBoolean("enabled", true),
                (0 until tools.length()).map { McpToolInfo.fromJson(tools.getJSONObject(it)) },
            )
        }
    }

    fun save(servers: List<McpServer>) {
        val arr = JSONArray()
        servers.forEach { s ->
            arr.put(JSONObject().put("id", s.id).put("name", s.name).put("url", s.url).put("enabled", s.enabled)
                .put("headers", if (s.headers.isEmpty()) "" else cipher.encrypt(JSONObject(s.headers).toString()))
                .put("tools", JSONArray().apply { s.tools.forEach { put(it.toJson()) } }))
        }
        sp.edit().putString(KEY, arr.toString()).apply()
    }

    /** 只更新工具清单；这期间服务器被删掉就算了。 */
    fun updateTools(id: String, tools: List<McpToolInfo>) {
        val now = all()
        if (now.any { it.id == id && it.tools != tools }) save(now.map { if (it.id == id) it.copy(tools = tools) else it })
    }

    companion object {
        private const val KEY = "mcp_servers"

        /**
         * 读用户填的内容：一个网址，或者 Claude / Cursor 等通用的 JSON 配置（{"mcpServers":{名字:{"url":…,"headers":…}}}）。
         * 有问题就抛异常，消息直接给用户看。
         */
        fun parse(text: String, name: String = "", token: String = ""): List<McpServer> {
            val input = text.trim()
            if (!input.startsWith("{")) {
                val url = checkUrl(input)
                val headers = if (token.isBlank()) emptyMap() else mapOf("Authorization" to bearer(token.trim()))
                return listOf(server(name.trim().ifBlank { url.toHttpUrlOrNull()!!.host }, url, headers))
            }
            val root = runCatching { JSONObject(input) }.getOrNull() ?: throw IllegalArgumentException("这段 JSON 格式不对")
            val servers = root.optJSONObject("mcpServers") ?: root.optJSONObject("servers") ?: root
            val out = servers.keys().asSequence().mapNotNull { key ->
                val o = servers.optJSONObject(key) ?: return@mapNotNull null
                val url = listOf("url", "serverUrl", "httpUrl").map { o.optString(it) }.firstOrNull { it.isNotBlank() }
                    ?: throw IllegalArgumentException("「$key」没有网址。手机上只能用网址连接的服务器，不能运行本地命令")
                val h = o.optJSONObject("headers") ?: JSONObject()
                server(key, checkUrl(url), h.keys().asSequence().associateWith { h.getString(it) })
            }.toList()
            require(out.isNotEmpty()) { "这段 JSON 里没有找到服务器" }
            return out
        }

        const val GITHUB_URL = "https://api.githubcopilot.com/mcp/"

        private fun server(name: String, url: String, headers: Map<String, String>): McpServer {
            // GitHub 默认给几十个工具，太占上下文，只要修 bug 用得上的几组
            val github = url.toHttpUrlOrNull()?.host == "api.githubcopilot.com" && headers.keys.none { it.equals("X-MCP-Toolsets", true) }
            return McpServer(newId(), name, url, if (github) headers + ("X-MCP-Toolsets" to "repos,pull_requests,actions") else headers)
        }

        private fun checkUrl(url: String): String {
            require(url.trim().toHttpUrlOrNull() != null) { "网址要以 http:// 或 https:// 开头" }
            return url.trim()
        }

        private fun bearer(token: String) = if (token.contains(' ')) token else "Bearer $token"
        private fun newId() = UUID.randomUUID().toString().substring(0, 8)
    }
}

/** 一条到外部服务器的连接。不碰 Android，单元测试可以直接连真的服务器。 */
class McpLink private constructor(private val http: HttpClient, private val client: Client) {

    suspend fun tools(): List<McpToolInfo> {
        val out = ArrayList<McpToolInfo>()
        var cursor: String? = null
        do {
            val page = client.listTools(ListToolsRequest(cursor?.let { PaginatedRequestParams(it) }))
            page.tools.mapTo(out) { t ->
                val schema = JSONObject().put("type", "object").put("properties", JSONObject(t.inputSchema.properties?.toString() ?: "{}"))
                t.inputSchema.required?.takeIf { it.isNotEmpty() }?.let { schema.put("required", JSONArray(it)) }
                t.inputSchema.defs?.let { schema.put("\$defs", JSONObject(it.toString())) }
                McpToolInfo(t.name, t.description.orEmpty().take(MAX_DESCRIPTION), schema.toString(), t.annotations?.readOnlyHint == true)
            }
            cursor = page.nextCursor
        } while (cursor != null && out.size < MAX_TOOLS)
        return out.take(MAX_TOOLS)
    }

    /** 返回工具约定的 JSON 文本。 */
    suspend fun call(tool: String, args: JsonObject): String {
        val r = client.callTool(CallToolRequest(CallToolRequestParams(tool, args)))
        val text = r.content.joinToString("\n") { (it as? TextContent)?.text ?: "（${it.type.value} 内容，这里显示不了）" }
            .ifBlank { r.structuredContent?.toString().orEmpty() }
        val shown = if (text.length > MAX_RESULT) text.take(MAX_RESULT) + "\n…（太长，后面省略了）" else text
        return if (r.isError == true) JSONObject().put("ok", false).put("error", shown.ifBlank { "工具报错，没有说明原因" }).toString()
        else JSONObject().put("ok", true).put("result", shown).toString()
    }

    suspend fun close() {
        runCatching { withTimeout(CLOSE_MS) { client.close() } }
        http.close()
    }

    companion object {
        private const val CONNECT_MS = 15_000L
        private const val CLOSE_MS = 2_000L
        private const val MAX_TOOLS = 100
        private const val MAX_DESCRIPTION = 1_000
        private const val MAX_RESULT = 20_000

        suspend fun open(server: McpServer): McpLink {
            val http = HttpClient(OkHttp) {
                // 令牌在请求头里，不能跟着跳转发到别的网站
                followRedirects = false
                engine {
                    config {
                        followRedirects(false)
                        connectTimeout(10, TimeUnit.SECONDS)
                        readTimeout(0, TimeUnit.SECONDS) // 流式响应可能很久没有数据，总时长由 withTimeout 管
                    }
                }
                install(SSE)
            }
            val auth: HttpRequestBuilder.() -> Unit = { server.headers.forEach { (k, v) -> headers.append(k, v) } }
            val client = Client(Implementation("LocLab", BuildConfig.VERSION_NAME))
            try {
                val old = server.url.toHttpUrlOrNull()?.pathSegments?.lastOrNull { it.isNotEmpty() } == "sse"
                withTimeout(CONNECT_MS) {
                    client.connect(
                        if (old) SseClientTransport(http, server.url, requestBuilder = auth)
                        else http.mcpStreamableHttpTransport(server.url, requestBuilder = auth)
                    )
                }
                return McpLink(http, client)
            } catch (e: Throwable) {
                http.close()
                throw e
            }
        }

        /** 连一次，拿到工具清单就断开。 */
        suspend fun probe(server: McpServer): List<McpToolInfo> {
            val link = open(server)
            try {
                return withTimeout(CONNECT_MS) { link.tools() }
            } finally {
                withContext(NonCancellable) { link.close() }
            }
        }

        /** 连不上的原因，给用户看。 */
        fun explain(e: Throwable): String {
            val chain = generateSequence(e) { it.cause }.take(5).toList()
            chain.filterIsInstance<StreamableHttpError>().firstOrNull()?.let { h ->
                return when (h.code) {
                    401, 403 -> "没有权限（HTTP ${h.code}），检查令牌"
                    404 -> "网址不对（HTTP 404）"
                    in 300..399 -> "网址跳转了（HTTP ${h.code}），请填跳转后的网址，常见的是少了或多了结尾的 /"
                    else -> if ((h.code ?: 0) > 0) "服务器返回 HTTP ${h.code}" else "对方不是 MCP 服务器，检查网址"
                }
            }
            return when {
                chain.any { it is TimeoutCancellationException || it is java.net.SocketTimeoutException } -> "连接超时"
                chain.any { it is java.net.UnknownHostException } -> "找不到这个网址"
                chain.any { it is java.net.ConnectException } -> "连不上，确认服务器开着、手机能访问到"
                else -> chain.last().message?.take(200) ?: chain.last().javaClass.simpleName
            }
        }
    }
}

/** 登记给 AI 用的外部工具。 */
class ExternalTool(val tool: JsonTool, val risk: ToolRisk, private val server: String, private val name: String) {

    /** 动手前给用户看的标题，和要发出去的内容。 */
    fun describe(args: JSONObject): Pair<String, String> = "🔌 $server：$name" to
        args.keys().asSequence().joinToString("\n") { k -> "$k：" + args.opt(k).toString().let { if (it.length > 300) it.take(300) + "…" else it } }
}

/** 一轮对话里用到的外部工具：第一次调用时才连接，结束时 [close] 全部断开。 */
class McpSession private constructor(private val store: McpStore?, val problems: List<String>, servers: List<McpServer>) {

    private val links = HashMap<String, McpLink>()
    private val lock = Mutex()

    /** 键是给模型看的工具名。 */
    val tools: Map<String, ExternalTool> = LinkedHashMap<String, ExternalTool>().apply {
        for (s in servers) for (t in s.tools) {
            val shown = toolName(s, t.name, keys)
            val descriptor = SchemaDescriptor(shown, "［外部工具 · ${s.name}］${t.description}", JSONObject(t.schema))
            put(shown, ExternalTool(JsonTool(descriptor) { args -> call(s, t.name, args) }, if (t.readOnly) ToolRisk.READ else ToolRisk.RISKY, s.name, t.name))
        }
    }

    private suspend fun link(s: McpServer): McpLink = lock.withLock {
        links[s.id] ?: McpLink.open(s).also { l ->
            links[s.id] = l
            // 顺便更新清单，下一条消息起生效
            runCatching { withTimeout(LIST_MS) { store?.updateTools(s.id, l.tools()) } }
        }
    }

    private suspend fun call(s: McpServer, tool: String, args: String): String = try {
        withTimeout(CALL_MS) { link(s).call(tool, Json.parseToJsonElement(args).jsonObject) }
    } catch (e: Exception) {
        if (e is CancellationException && e !is TimeoutCancellationException) throw e
        lock.withLock { links.remove(s.id) }?.close()
        JSONObject().put("ok", false).put("error", "${s.name}：${McpLink.explain(e)}").toString()
    }

    suspend fun close() = withContext(NonCancellable) {
        lock.withLock { links.values.toList().also { links.clear() } }.forEach { it.close() }
    }

    companion object {
        val NONE = McpSession(null, emptyList(), emptyList())

        private const val CALL_MS = 120_000L
        private const val LIST_MS = 10_000L
        private const val MAX_NAME = 64
        private val BAD = Regex("[^a-zA-Z0-9_-]+")

        suspend fun open(context: Context): McpSession {
            val store = McpStore(context)
            val on = store.all().filter { it.enabled }
            val problems = ArrayList<String>()
            // 只有从没连上过的才现在连，一般是添加时没有网
            val ready = coroutineScope {
                on.map { s ->
                    async {
                        if (s.tools.isNotEmpty()) return@async s
                        try {
                            s.copy(tools = McpLink.probe(s)).also { store.updateTools(s.id, it.tools) }
                        } catch (e: Exception) {
                            if (e is CancellationException && e !is TimeoutCancellationException) throw e
                            synchronized(problems) { problems.add("${s.name} 没连上：${McpLink.explain(e)}") }
                            s
                        }
                    }
                }.awaitAll()
            }
            return McpSession(store, problems, ready)
        }

        /** 服务商只接受字母数字下划线、最长 64；重名就加序号。 */
        fun toolName(server: McpServer, tool: String, taken: Set<String>): String {
            fun slug(s: String) = s.replace(BAD, "_").trim('_').lowercase(Locale.ROOT)
            val base = "mcp_${slug(server.name).take(16).ifEmpty { server.id }}_${slug(tool)}".take(MAX_NAME)
            var name = base
            var n = 2
            while (name in taken) "_${n++}".let { name = base.take(MAX_NAME - it.length) + it }
            return name
        }
    }
}

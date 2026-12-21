package com.loclab.freelocation.ai

import com.loclab.freelocation.BuildConfig
import com.loclab.freelocation.util.TileHttp
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 一次 tool call：id、函数名、参数 JSON 字符串（模型给的原文，可能不合法）。 */
data class AiToolCall(val id: String, val name: String, val argumentsJson: String)

/** 模型的一轮回复。[raw] 是要原样塞回对话历史的 assistant message。 */
data class AiReply(
    val content: String,
    val toolCalls: List<AiToolCall>,
    val raw: JSONObject,
    val reasoning: String = "",
)

open class AiApiException(message: String) : IOException(message)

class HttpStatusException(val code: Int, message: String) : AiApiException(message)

/**
 * OpenAI 兼容的 chat/completions 客户端（DeepSeek、通义、Kimi、智谱、OpenRouter、Ollama 等都支持）。
 * 阻塞调用，调用方负责切到 IO 线程。
 */
class AiClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    /** reasoning_effort；null 表示不发。服务商不认这个参数时自动去掉重试，之后本实例都不再发。 */
    private var reasoningEffort: String? = null,
    /**
     * 同一段对话固定不变的会话 ID。OpenCode Go 要求每个 chat 请求带 `x-opencode-session`，
     * 缺了直接 400 MissingSessionID；只发给 opencode.ai，别家不需要。
     */
    private val sessionId: String? = null,
    /** 是否尝试开启服务商原生联网搜索；不支持或返回 400 时自动关闭并回退。 */
    private var nativeWebSearch: Boolean = false,
) {

    private val nativeSearchKind: NativeSearchKind = detectNativeSearchKind(baseUrl)

    private val http: OkHttpClient = TileHttp.client.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .build()

    fun chat(messages: JSONArray, tools: JSONArray): AiReply {
        var tryEffort = reasoningEffort
        var tryNative = nativeWebSearch && nativeSearchKind != NativeSearchKind.NONE
        while (true) {
            try {
                return chatOnce(messages, tools, tryEffort, tryNative)
            } catch (e: HttpStatusException) {
                if (e.code != 400) throw e
                when {
                    tryNative -> {
                        nativeWebSearch = false
                        tryNative = false
                    }
                    tryEffort != null -> {
                        reasoningEffort = null
                        tryEffort = null
                    }
                    else -> throw e
                }
            }
        }
    }

    private fun chatOnce(
        messages: JSONArray,
        tools: JSONArray,
        effort: String?,
        useNativeSearch: Boolean
    ): AiReply {
        val kind = if (useNativeSearch) nativeSearchKind else NativeSearchKind.NONE
        val effectiveTools = if (
            kind == NativeSearchKind.DEEPSEEK ||
            kind == NativeSearchKind.ZHIPU ||
            kind == NativeSearchKind.MOONSHOT
        ) {
            JSONArray().apply {
                for (i in 0 until tools.length()) put(tools.get(i))
                when (kind) {
                    NativeSearchKind.DEEPSEEK -> put(
                        JSONObject().put("type", "deepseek_web_search")
                    )
                    NativeSearchKind.ZHIPU -> put(
                        JSONObject()
                            .put("type", "web_search")
                            .put(
                                "web_search",
                                JSONObject().put("enable", true).put("search_result", true)
                            )
                    )
                    NativeSearchKind.MOONSHOT -> put(
                        JSONObject()
                            .put("type", "builtin_function")
                            .put("function", JSONObject().put("name", "\$web_search"))
                    )
                    else -> Unit
                }
            }
        } else {
            tools
        }
        val body = JSONObject().apply {
            put("model", model)
            put("messages", messages)
            if (effectiveTools.length() > 0) {
                put("tools", effectiveTools)
                put("tool_choice", "auto")
            }
            when (kind) {
                NativeSearchKind.QWEN -> put("enable_search", true)
                NativeSearchKind.OPENROUTER -> put(
                    "plugins",
                    JSONArray().put(JSONObject().put("id", "web"))
                )
                else -> Unit
            }
            // 开思考时不设 temperature：不少推理模型只接受默认值
            if (effort != null) put("reasoning_effort", effort) else put("temperature", 0.3)
            put("stream", false)
        }
        val req = Request.Builder()
            .url(chatEndpoint(baseUrl))
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .header("User-Agent", USER_AGENT)
            .apply { sessionHeader(baseUrl, sessionId)?.let { header(SESSION_HEADER, it) } }
            .post(body.toString().toRequestBody(JSON))
            .build()

        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw HttpStatusException(resp.code, "HTTP ${resp.code}: ${extractError(text)}")
            }
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw AiApiException("Bad response: ${text.take(200)}")
            }
            val msg = json.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                ?: throw AiApiException("No choices in response: ${text.take(200)}")
            return parseMessage(msg)
        }
    }

    private fun parseMessage(msg: JSONObject): AiReply {
        val content = if (msg.isNull("content")) "" else msg.optString("content")
        val calls = mutableListOf<AiToolCall>()
        val arr = msg.optJSONArray("tool_calls")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val fn = c.optJSONObject("function") ?: continue
                calls += AiToolCall(
                    id = c.optString("id").ifBlank { "call_$i" },
                    name = fn.optString("name"),
                    argumentsJson = fn.optString("arguments").ifBlank { "{}" }
                )
            }
        }
        // 带回历史：role/content/tool_calls；思考模式下 DeepSeek、Kimi 等要求工具调用轮次把
        // reasoning_content 原样回传，否则 400。没有思考内容的服务商不会出现这个字段。
        val reasoning = if (msg.isNull("reasoning_content")) "" else msg.optString("reasoning_content")
        val raw = JSONObject().apply {
            put("role", "assistant")
            put("content", content)
            if (reasoning.isNotEmpty()) put("reasoning_content", reasoning)
            if (arr != null && arr.length() > 0) put("tool_calls", arr)
        }
        return AiReply(content, calls, raw, reasoning)
    }

    /** GET {base}/models，只留能聊天、能调工具的模型（服务商没标注的都留下）。 */
    fun listModels(): List<AiModelInfo> {
        val req = Request.Builder()
            .url(modelsEndpoint(baseUrl))
            .apply { if (apiKey.isNotBlank()) header("Authorization", "Bearer $apiKey") }
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw HttpStatusException(resp.code, "HTTP ${resp.code}: ${extractError(text)}")
            val json = runCatching { JSONObject(text) }.getOrElse {
                throw AiApiException("Bad response: ${text.take(200)}")
            }
            val data = json.optJSONArray("data") ?: json.optJSONArray("models")
                ?: throw AiApiException("No model list: ${text.take(200)}")
            val out = ArrayList<AiModelInfo>()
            for (i in 0 until data.length()) {
                val m = data.optJSONObject(i) ?: continue
                val id = m.optString("id").ifBlank { m.optString("name") }.trim()
                if (id.isEmpty()) continue
                val type = m.optString("type").lowercase()
                if (type == "embedding" || type == "embeddings" || type == "decision" || type == "rerank") continue
                val caps = m.optJSONObject("capabilities")
                val tools = caps?.optJSONObject("tools")
                if (tools != null && tools.has("supported") && !tools.optBoolean("supported")) continue
                if (id.contains("embedding", ignoreCase = true)) continue
                // OpenCode Go 等会标出每个模型走哪种接口；只走 Responses / Anthropic Messages /
                // Gemini 的模型用 chat/completions 调不通，不列出来
                if (!supportsChatCompletions(m)) continue
                val effortArr = caps?.optJSONObject("reasoning")?.optJSONArray("effort")
                val efforts = if (effortArr == null) emptyList()
                else (0 until effortArr.length()).mapNotNull { effortArr.optString(it).takeIf { s -> s.isNotBlank() } }
                out += AiModelInfo(id, efforts)
            }
            return out.distinctBy { it.id }.sortedBy { it.id.lowercase() }
        }
    }

    private fun extractError(text: String): String {
        val err = runCatching { JSONObject(text).optJSONObject("error")?.optString("message") }.getOrNull()
        return err?.takeIf { it.isNotBlank() } ?: text.take(300)
    }

    enum class NativeSearchKind { NONE, DEEPSEEK, QWEN, ZHIPU, MOONSHOT, OPENROUTER }

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()

        const val SESSION_HEADER = "x-opencode-session"
        val USER_AGENT = "LocLab/${BuildConfig.VERSION_NAME} (Android)"

        /** 检测服务商是否支持在 OpenAI 兼容 /chat/completions 接口上原生开启联网搜索。 */
        fun detectNativeSearchKind(baseUrl: String): NativeSearchKind {
            val host = baseUrl.trim().toHttpUrlOrNull()?.host?.lowercase() ?: return NativeSearchKind.NONE
            return when {
                host == "api.deepseek.com" || host.endsWith(".deepseek.com") -> NativeSearchKind.DEEPSEEK
                host == "dashscope.aliyuncs.com" || host == "dashscope-intl.aliyuncs.com" ||
                    host.endsWith(".dashscope.aliyuncs.com") -> NativeSearchKind.QWEN
                host == "open.bigmodel.cn" || host.endsWith(".bigmodel.cn") -> NativeSearchKind.ZHIPU
                host == "api.moonshot.cn" || host == "api.moonshot.ai" -> NativeSearchKind.MOONSHOT
                host == "openrouter.ai" || host.endsWith(".openrouter.ai") -> NativeSearchKind.OPENROUTER
                else -> NativeSearchKind.NONE
            }
        }

        /** 要不要带 OpenCode 会话头：只对 opencode.ai 及其子域名，且有会话 ID 时。 */
        fun sessionHeader(baseUrl: String, sessionId: String?): String? {
            if (sessionId.isNullOrBlank()) return null
            val host = baseUrl.trim().toHttpUrlOrNull()?.host ?: return null
            return if (host == "opencode.ai" || host.endsWith(".opencode.ai")) sessionId else null
        }

        /**
         * 模型条目里有 `api`（OpenCode 的格式：键是 chat-completions / responses / messages …）时，
         * 必须含 chat-completions；没有这个字段的服务商一律当作支持。
         */
        fun supportsChatCompletions(model: JSONObject): Boolean {
            val api = model.optJSONObject("api") ?: return true
            return api.has("chat-completions")
        }

        /**
         * 把用户填的 Base URL 补成 chat/completions 地址：
         * - `https://api.deepseek.com` → `https://api.deepseek.com/chat/completions`
         * - `https://x.com/v1/` → `https://x.com/v1/chat/completions`
         * - 已经是完整地址的原样返回。
         */
        fun chatEndpoint(baseUrl: String): String {
            val b = baseUrl.trim().trimEnd('/')
            return if (b.endsWith("/chat/completions")) b else "$b/chat/completions"
        }

        /** 同一个 Base URL 的模型列表地址：`…/v1` → `…/v1/models`。 */
        fun modelsEndpoint(baseUrl: String): String {
            val b = baseUrl.trim().trimEnd('/').removeSuffix("/chat/completions").trimEnd('/')
            return if (b.endsWith("/models")) b else "$b/models"
        }
    }
}

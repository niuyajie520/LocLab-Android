package com.loclab.freelocation.ai

import ai.koog.agents.core.agent.config.AIAgentConfig
import ai.koog.agents.core.agent.config.MissingToolsConversionStrategy
import ai.koog.agents.core.agent.config.ToolCallDescriber
import ai.koog.agents.core.tools.Tool
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.llm.LLMProvider
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import ai.koog.prompt.message.RequestMetaInfo
import ai.koog.prompt.message.ResponseMetaInfo
import ai.koog.serialization.JSONSerializer
import ai.koog.serialization.kotlinx.KotlinxSerializer
import ai.koog.serialization.kotlinx.toKotlinxJsonObject
import ai.koog.serialization.typeToken
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.json.JSONArray
import org.json.JSONObject
import ai.koog.serialization.JSONObject as KoogJson

/*
 * LocLab 和 Koog 之间的转换都在这个文件里：
 * Koog 负责 Agent 循环、工具登记和派发；各家服务商的特殊处理在 AiClient；权限、撤销和界面在 AiChatSession。
 */

/** 工具说明，参数原样保留 JSON Schema：Koog 自己的参数类型装不下外部工具的全部写法。 */
class SchemaDescriptor(name: String, description: String, val parameters: JSONObject) : ToolDescriptor(name, description) {

    /** OpenAI 格式的 tools 条目。 */
    fun toOpenAi(): JSONObject = JSONObject().put("type", "function").put(
        "function", JSONObject().put("name", name).put("description", description).put("parameters", parameters),
    )

    companion object {
        fun fromOpenAi(tool: JSONObject): SchemaDescriptor = tool.getJSONObject("function").let {
            SchemaDescriptor(it.getString("name"), it.optString("description"), it.optJSONObject("parameters") ?: JSONObject())
        }
    }
}

/** 收发都是 JSON 文本的工具。结果约定是 {"ok":true,…} 或 {"ok":false,"error":"…"}。 */
class JsonTool(descriptor: SchemaDescriptor, private val call: suspend (String) -> String) :
    Tool<KoogJson, String>(typeToken<KoogJson>(), typeToken<String>(), descriptor) {

    override fun decodeArgs(rawArgs: KoogJson, serializer: JSONSerializer): KoogJson = rawArgs
    override suspend fun execute(args: KoogJson): String = call(args.toKotlinxJsonObject().toString())
    override fun encodeResultToString(result: String, serializer: JSONSerializer): String = result
}

/**
 * 对话历史（OpenAI 格式的 JSON，也是存盘的格式）和 Koog 消息互转。
 * assistant 消息原样放在 rawResponse 里带来带去，reasoning_content、server_tool_calls 这些各家私有的字段才不会丢。
 */
object KoogMessages {

    fun fromHistory(messages: JSONArray): List<Message> = (0 until messages.length()).map { i ->
        val m = messages.getJSONObject(i)
        val text = if (m.isNull("content")) "" else m.optString("content")
        when (m.optString("role")) {
            "system" -> Message.System(text, RequestMetaInfo.Empty)
            "assistant" -> assistant(m)
            "tool" -> Message.User(MessagePart.Tool.Result(m.optString("tool_call_id"), "", text), RequestMetaInfo.Empty)
            else -> Message.User(text, RequestMetaInfo.Empty)
        }
    }

    fun assistant(raw: JSONObject): Message.Assistant {
        val parts = ArrayList<MessagePart.ResponsePart>()
        parts.add(MessagePart.Text(if (raw.isNull("content")) "" else raw.optString("content")))
        raw.optJSONArray("tool_calls")?.let { calls ->
            for (i in 0 until calls.length()) {
                val c = calls.optJSONObject(i) ?: continue
                val f = c.optJSONObject("function") ?: continue
                parts.add(MessagePart.Tool.Call(c.optString("id"), f.optString("name"), f.optString("arguments").ifBlank { "{}" }))
            }
        }
        return Message.Assistant(parts, ResponseMetaInfo.Empty, rawResponse = Json.parseToJsonElement(raw.toString()).jsonObject)
    }

    fun toOpenAi(messages: List<Message>): JSONArray = JSONArray().apply {
        for (m in messages) when (m) {
            is Message.System -> put(JSONObject().put("role", "system").put("content", m.textContent()))
            is Message.Assistant -> put(JSONObject(checkNotNull(m.rawResponse) { "assistant 消息缺少原文" }.toString()))
            is Message.User -> m.parts.forEach { p ->
                when (p) {
                    is MessagePart.Tool.Result -> put(JSONObject().put("role", "tool").put("tool_call_id", p.id).put("content", p.output))
                    is MessagePart.Text -> put(JSONObject().put("role", "user").put("content", p.text))
                    else -> Unit
                }
            }
        }
    }
}

/**
 * 历史原样发出去。Koog 默认会把「当前没有的工具」的调用记录改写成普通文字，
 * 切换模式、删掉外部工具后就会改掉旧消息，服务商会报 tool_calls 没有对应的结果。
 */
private object KeepHistory : MissingToolsConversionStrategy(ToolCallDescriber.JSON) {
    override fun convertPrompt(prompt: Prompt, tools: List<ToolDescriptor>): Prompt = prompt
}

fun koogConfig(model: String) = AIAgentConfig(
    prompt = Prompt.Empty,
    model = KoogClient.model(model),
    maxAgentIterations = 1_000, // 真正的上限在 AiChatSession.runRounds
    missingToolsConversionStrategy = KeepHistory,
    responseProcessor = null,
    serializer = KotlinxSerializer(),
)

/** 把 [AiClient] 接成 Koog 的模型客户端。 */
class KoogClient(private val client: AiClient) : LLMClient() {

    /** 刚收到的回复；联网搜索的来源网页 Koog 的消息里没有位置放，从这里取。 */
    var lastReply: AiReply? = null
        private set

    override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
        val messages = KoogMessages.toOpenAi(prompt.messages)
        val schemas = JSONArray().apply { tools.forEach { put((it as SchemaDescriptor).toOpenAi()) } }
        val reply = runInterruptible(AppDispatchers.io) { client.chat(messages, schemas) }
        lastReply = reply
        return KoogMessages.assistant(reply.raw)
    }

    override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult =
        throw UnsupportedOperationException("没有用到内容审核")

    override fun llmProvider(): LLMProvider = PROVIDER

    override fun close() = Unit

    companion object {
        private val PROVIDER = LLMProvider("loclab", "LocLab")
        fun model(id: String) = LLModel(PROVIDER, id)
    }
}

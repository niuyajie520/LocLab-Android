package com.loclab.freelocation.ai

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.functionalStrategy
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.agents.core.tools.ToolDescriptor
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.Prompt
import ai.koog.prompt.dsl.ModerationResult
import ai.koog.prompt.executor.clients.LLMClient
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.llm.LLModel
import ai.koog.prompt.message.Message
import ai.koog.prompt.message.MessagePart
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.slf4j.LoggerFactory
import org.slf4j.helpers.NOPLoggerFactory

class KoogBridgeTest {

    /** 按内容比较，不管字段顺序。 */
    private fun tree(json: Any) = Json.parseToJsonElement(json.toString())

    private val history = JSONArray(
        """[
        {"role":"system","content":"你是助手"},
        {"role":"user","content":"去外滩"},
        {"role":"assistant","content":"","reasoning_content":"先查坐标","tool_calls":[{"id":"c1","type":"function","function":{"name":"geocode","arguments":"{\"query\":\"外滩\"}"}}],"server_tool_calls":[{"calls":[]}]},
        {"role":"tool","tool_call_id":"c1","content":"{\"ok\":true,\"lat\":31.24}"},
        {"role":"assistant","content":"到了"}
        ]"""
    )

    /** 存盘的历史经过 Koog 走一圈，发给服务商的内容一个字段都不能少。 */
    @Test
    fun historySurvivesTheRoundTrip() {
        val out = KoogMessages.toOpenAi(KoogMessages.fromHistory(history))
        assertEquals(history.length(), out.length())
        for (i in 0 until history.length()) assertEquals("第 $i 条", tree(history.get(i)), tree(out.get(i)))
    }

    /** 真的走一遍 Koog 的请求：工具都不在了（切了模式、删了外部工具），旧的调用记录也要原样发出去。 */
    @Test
    fun koogSendsHistoryUnchanged() = runBlocking {
        var sent: JSONArray? = null
        val fake = object : LLMClient() {
            override suspend fun execute(prompt: Prompt, model: LLModel, tools: List<ToolDescriptor>): Message.Assistant {
                sent = KoogMessages.toOpenAi(prompt.messages)
                return KoogMessages.assistant(JSONObject("""{"role":"assistant","content":"好"}"""))
            }
            override suspend fun moderate(prompt: Prompt, model: LLModel): ModerationResult = throw UnsupportedOperationException()
            override fun llmProvider() = KoogClient.model("m").provider
            override fun close() = Unit
        }
        AIAgent(
            promptExecutor = MultiLLMPromptExecutor(fake),
            agentConfig = koogConfig("m"),
            strategy = functionalStrategy<String, Unit>("t") {
                llm.writeSession {
                    rewritePrompt { it.copy(messages = KoogMessages.fromHistory(history)) }
                    requestLLM()
                }
            },
        ).run("")
        assertEquals(tree(history), tree(sent!!))
    }

    @Test
    fun toolCallsAreReadFromAssistantMessage() {
        val m = KoogMessages.assistant(history.getJSONObject(2))
        val call = m.parts.filterIsInstance<MessagePart.Tool.Call>().single()
        assertEquals("geocode", call.tool)
        assertEquals("外滩", JSONObject(call.args).getString("query"))
    }

    @Test
    fun schemaIsPassedThroughUntouched() {
        val tool = JSONObject("""{"type":"function","function":{"name":"x","description":"d","parameters":{"type":"object","properties":{"a":{"anyOf":[{"type":"string"},{"type":"null"}]}},"required":["a"]}}}""")
        assertEquals(tree(tool), tree(SchemaDescriptor.fromOpenAi(tool).toOpenAi()))
    }

    /** Koog 真的把调用派发到我们的工具，参数和结果原样；参数坏了、工具不存在都不抛异常。 */
    @Test
    fun koogDispatchesToOurTool() = runBlocking {
        var got = ""
        val tool = JsonTool(SchemaDescriptor("echo", "d", JSONObject())) { got = it; """{"ok":true,"n":1.5}""" }
        val results = ArrayList<Pair<Boolean, String>>()
        AIAgent(
            promptExecutor = MultiLLMPromptExecutor(emptyList()),
            agentConfig = koogConfig("m"),
            strategy = functionalStrategy<String, Unit>("t") {
                for (c in listOf("echo" to """{"a":[1,"二"],"b":null}""", "echo" to "{坏的", "nope" to "{}")) {
                    val r = executeTool(MessagePart.Tool.Call("id", c.first, c.second))
                    results.add((r.resultKind is ToolResultKind.Success) to r.output)
                }
            },
            toolRegistry = ToolRegistry { tool(tool) },
        ).run("")
        assertEquals(tree("""{"a":[1,"二"],"b":null}"""), tree(got))
        assertEquals(true to """{"ok":true,"n":1.5}""", results[0])
        assertEquals(listOf(false, false), results.drop(1).map { it.first })
    }

    /** Koog 会把工具参数写进日志，里面可能有密钥。升级依赖时要是又带进了日志实现，这里会失败。 */
    @Test
    fun koogLogsGoNowhere() {
        assertTrue(LoggerFactory.getILoggerFactory().javaClass.name, LoggerFactory.getILoggerFactory() is NOPLoggerFactory)
    }
}

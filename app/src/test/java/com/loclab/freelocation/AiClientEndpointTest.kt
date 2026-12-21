package com.loclab.freelocation

import com.loclab.freelocation.ai.AiClient
import com.loclab.freelocation.ai.AiConfig
import com.loclab.freelocation.ai.ThinkingLevel
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class AiClientEndpointTest {
    @Test
    fun appendsChatCompletionsToBaseUrl() {
        assertEquals("https://api.deepseek.com/chat/completions", AiClient.chatEndpoint("https://api.deepseek.com"))
        assertEquals("https://api.openai.com/v1/chat/completions", AiClient.chatEndpoint(" https://api.openai.com/v1/ "))
    }

    @Test
    fun keepsFullEndpoint() {
        assertEquals("https://x.test/v1/chat/completions", AiClient.chatEndpoint("https://x.test/v1/chat/completions/"))
    }

    @Test
    fun modelsEndpointFromBaseOrFullUrl() {
        assertEquals(
            "https://opencode.ai/inference/go/openai/v1/models",
            AiClient.modelsEndpoint("https://opencode.ai/inference/go/openai/v1/"),
        )
        assertEquals("https://x.test/v1/models", AiClient.modelsEndpoint("https://x.test/v1/chat/completions"))
        assertEquals("https://api.deepseek.com/models", AiClient.modelsEndpoint("https://api.deepseek.com"))
    }

    @Test
    fun thinkingLevelMapsToSupportedEffort() {
        assertNull(ThinkingLevel.resolveEffort(null, listOf("low", "high")))
        // 没声明支持什么：原样发
        assertEquals("medium", ThinkingLevel.resolveEffort("medium", emptyList()))
        assertEquals("high", ThinkingLevel.resolveEffort("high", listOf("low", "high", "max")))
        // medium 不支持：low/high 一样近，取高的
        assertEquals("high", ThinkingLevel.resolveEffort("medium", listOf("low", "high", "max")))
        // max 不支持：退到 high
        assertEquals("high", ThinkingLevel.resolveEffort("max", listOf("low", "medium", "high")))
        assertEquals("minimal", ThinkingLevel.resolveEffort("low", listOf("minimal")))
    }

    @Test
    fun builtInProvidersIncludeOpenCodeGoFirst() {
        val first = AiConfig.PROVIDERS.first()
        assertEquals("opencode_go", first.id)
        assertEquals("https://opencode.ai/inference/go/openai/v1", first.baseUrl)
        assertTrue(AiConfig.PROVIDERS.any { it.id == AiConfig.CUSTOM_ID && it.baseUrl.isEmpty() })
        assertEquals(AiConfig.PROVIDERS.size, AiConfig.PROVIDERS.map { it.id }.toSet().size)
    }

    @Test
    fun openCodeSessionHeaderOnlyForOpenCodeHosts() {
        assertEquals("loclab-abc", AiClient.sessionHeader("https://opencode.ai/inference/go/openai/v1", "loclab-abc"))
        assertEquals("s1", AiClient.sessionHeader("https://api.opencode.ai/v1", "s1"))
        assertNull(AiClient.sessionHeader("https://api.deepseek.com", "s1"))
        assertNull(AiClient.sessionHeader("https://notopencode.ai/v1", "s1"))
        assertNull(AiClient.sessionHeader("https://opencode.ai/inference/go/openai/v1", null))
        assertNull(AiClient.sessionHeader("not a url", "s1"))
    }
}

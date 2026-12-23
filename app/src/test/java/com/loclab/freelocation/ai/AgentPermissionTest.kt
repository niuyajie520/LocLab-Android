package com.loclab.freelocation.ai

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

class AgentPermissionTest {

    private fun args(vararg p: Pair<String, Any>) = JSONObject().apply { p.forEach { (k, v) -> put(k, v) } }
    private fun decide(mode: PermissionMode, name: String, a: JSONObject = JSONObject(), granted: Boolean = false) =
        AgentPermission.decide(mode, AgentPermission.riskOf(name, a), granted)

    @Test
    fun decisionTable() {
        val R = ToolRisk.READ; val S = ToolRisk.SAFE; val K = ToolRisk.RISKY
        val expected = mapOf(
            PermissionMode.READ_ONLY to mapOf(R to Verdict.ALLOW, S to Verdict.DENY, K to Verdict.DENY),
            PermissionMode.ASK to mapOf(R to Verdict.ALLOW, S to Verdict.ASK, K to Verdict.ASK),
            PermissionMode.AUTO to mapOf(R to Verdict.ALLOW, S to Verdict.ALLOW, K to Verdict.ASK),
            PermissionMode.FULL to mapOf(R to Verdict.ALLOW, S to Verdict.ALLOW, K to Verdict.ALLOW),
        )
        for ((mode, row) in expected) for ((risk, v) in row) assertEquals("$mode/$risk", v, AgentPermission.decide(mode, risk, false))
    }

    @Test
    fun sessionGrantSkipsAskingButNeverOpensReadOnly() {
        for (m in listOf(PermissionMode.ASK, PermissionMode.AUTO)) assertEquals(Verdict.ALLOW, AgentPermission.decide(m, ToolRisk.RISKY, true))
        for (r in listOf(ToolRisk.SAFE, ToolRisk.RISKY)) assertEquals(Verdict.DENY, AgentPermission.decide(PermissionMode.READ_ONLY, r, true))
    }

    @Test
    fun wipingAndSecretsAreRiskyHoweverTheyAreSpelled() {
        val auto = PermissionMode.AUTO
        // 大小写、空格不能绕过去
        for (a in listOf("empty", " Empty ", "delete_forever", "nope")) assertEquals(Verdict.ASK, decide(auto, "trash", args("action" to a)))
        assertEquals(Verdict.ASK, decide(auto, "clear_data", args("categories" to JSONArray(listOf("saved_items")))))
        assertEquals(Verdict.ASK, decide(auto, "change_setting", args("key" to "amap_web_key", "value" to "x")))
        for (n in listOf("configure_sync", "configure_ai", "request_permission", "clear_data")) {
            assertEquals(n, Verdict.ASK, decide(auto, n))
            assertEquals(n, Verdict.ALLOW, decide(PermissionMode.FULL, n))
        }
    }

    @Test
    fun secretsAreMasked() {
        assertEquals("未填写", AiSettings.mask(""))
        assertEquals("••••", AiSettings.mask("short"))
        assertEquals("••••wxyz", AiSettings.mask("abcdefghwxyz"))
    }

    /** 权限模式是用户给 AI 定的，不能有工具让它给自己加权限。 */
    @Test
    fun noToolCanChangeThePermissionMode() {
        for (f in listOf("ai/AiAppTools.kt", "ai/AiTools.kt", "ai/AiSettings.kt", "ai/AiChatSession.kt")) {
            assertFalse(f, Regex("permissionMode\\s*=[^=]").containsMatchIn(source(f)))
        }
        assertFalse(AiSettings.all.any { "permission" in it.key })
    }

    @Test
    fun autoModeActsOnReversibleAndAsksOnRisky() {
        val auto = PermissionMode.AUTO
        assertEquals(Verdict.ALLOW, decide(auto, "set_location"))
        assertEquals(Verdict.ALLOW, decide(auto, "change_setting", args("key" to "theme_mode", "value" to "dark")))
        assertEquals(Verdict.ASK, decide(auto, "change_setting", args("key" to "selinux_auto_enforcing", "value" to "false")))
        assertEquals(Verdict.ASK, decide(auto, "change_setting", args("key" to "history_size", "value" to "5")))
        assertEquals(Verdict.ASK, decide(auto, "set_run_mode", args("mode" to "root")))
        assertEquals(Verdict.ASK, decide(auto, "cloud_sync", args("action" to "sync")))
        assertEquals(Verdict.ALLOW, decide(auto, "device_model", args("action" to "set", "name" to "Xiaomi 17")))
        assertEquals(Verdict.ASK, decide(auto, "device_model", args("action" to "add_apps")))
        assertEquals(Verdict.ALLOW, decide(auto, "manage_saved", args("action" to "delete", "ids" to JSONArray(listOf(1, 2)))))
        assertEquals(Verdict.ASK, decide(auto, "manage_saved", args("action" to "delete", "ids" to JSONArray((1..6).toList()))))
    }

    @Test
    fun unknownThingsAreRisky() {
        assertEquals(ToolRisk.RISKY, AgentPermission.riskOf("something_new", JSONObject()))
        assertEquals(ToolRisk.RISKY, AgentPermission.riskOf("change_setting", args("key" to "nope")))
        assertEquals(ToolRisk.RISKY, AgentPermission.riskOf("manage_saved", args("action" to "nope")))
    }

    @Test
    fun grantsAreScopedToSettingAndAction() {
        assertFalse(AgentPermission.grantKey("change_setting", args("key" to "theme_mode")) == AgentPermission.grantKey("change_setting", args("key" to "xposed_mode")))
        assertFalse(AgentPermission.grantKey("trash", args("action" to "restore")) == AgentPermission.grantKey("trash", args("action" to "empty")))
        assertEquals(AgentPermission.grantKey("trash", args("action" to "restore")), AgentPermission.grantKey("trash", args("action" to "RESTORE")))
    }

    /** 每个给模型的工具都要在判定表里登记过，忘了登记的会落到「有风险」。 */
    @Test
    fun everyToolIsClassified() {
        val base = Regex("fn\\(\"([a-z_]+)\"").findAll(source("ai/AiTools.kt")).map { it.groupValues[1] }.toList()
        val table = source("ai/AgentPermission.kt")
        val names = base + AiAppTools.schemas().map { it.getJSONObject("function").getString("name") }
        assertTrue(names.size > 35)
        assertEquals(names.size, names.toSet().size)
        // 这几个就是要落到默认的「有风险」
        val risky = setOf("set_run_mode", "cleanup_environment", "clear_data", "configure_sync", "configure_ai", "request_permission")
        assertEquals(emptyList<String>(), names.filter { "\"$it\"" !in table && it !in risky })
    }

    /** 设置页加了新开关，AI 这边也要跟着加。 */
    @Test
    fun everySettingOnTheSettingsPageIsCovered() {
        val xml = File("src/main/res/xml/preferences.xml").readText()
        val keys = Regex("<(?:SwitchPreferenceCompat|ListPreference|EditTextPreference)[^>]*android:key=\"([a-z0-9_]+)\"", RegexOption.DOT_MATCHES_ALL)
            .findAll(xml).map { it.groupValues[1] }.toList()
        assertTrue(keys.size > 20)
        assertEquals(emptyList<String>(), keys.filter { AiSettings.find(it) == null })
        // 默认值要和设置页一致，否则「当前值」会说错
        for (m in Regex("<(?:SwitchPreferenceCompat|ListPreference|EditTextPreference)[^>]*>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
            val key = Regex("android:key=\"([^\"]+)\"").find(m.value)!!.groupValues[1]
            val def = Regex("android:defaultValue=\"([^\"]*)\"").find(m.value)!!.groupValues[1]
            assertEquals(key, def, AiSettings.find(key)!!.default)
        }
    }

    @Test
    fun settingValuesAreValidated() {
        val interval = AiSettings.find("mock_interval_timeout")!!
        assertEquals("500", interval.parse("500.0", emptyList())) // 按整数解析，不能写成 500.0
        assertThrows(IllegalArgumentException::class.java) { interval.parse("5", emptyList()) }
        assertThrows(IllegalArgumentException::class.java) { interval.parse("NaN", emptyList()) }
        assertEquals("1.5", AiSettings.find("mock_gps_accuracy")!!.parse("1.5", emptyList()))
        assertEquals("dark", AiSettings.find("theme_mode")!!.parse("Dark", listOf("system", "light", "dark")))
        assertThrows(IllegalArgumentException::class.java) { AiSettings.find("theme_mode")!!.parse("blue", listOf("dark")) }
        assertEquals("true", AiSettings.find("pure_lsp_stealth")!!.parse("ON", emptyList()))
        assertThrows(IllegalArgumentException::class.java) { AiSettings.find("pure_lsp_stealth")!!.parse("maybe", emptyList()) }
    }

    @Test
    fun interruptedToolCallsGetAnAnswer() {
        fun call(id: String) = JSONObject().put("id", id).put("type", "function")
        val h = JSONArray()
            .put(JSONObject().put("role", "user").put("content", "a"))
            .put(JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(call("1")).put(call("2"))))
            .put(JSONObject().put("role", "tool").put("tool_call_id", "1").put("content", "{}"))
            .put(JSONObject().put("role", "user").put("content", "b"))
            .put(JSONObject().put("role", "assistant").put("tool_calls", JSONArray().put(call("3"))))
        AiChatSession.closeOpenCalls(h)
        val roles = (0 until h.length()).map { h.getJSONObject(it).let { o -> o.getString("role") + o.optString("tool_call_id") } }
        assertEquals(listOf("user", "assistant", "tool1", "tool2", "user", "assistant", "tool3"), roles)
        val before = h.toString()
        AiChatSession.closeOpenCalls(h)
        assertEquals(before, h.toString())
    }

    @Test
    fun pendingCardStaysAtTheBottom() {
        val items = listOf(
            ChatItem(1, ChatItem.Kind.USER, ""), ChatItem(2, ChatItem.Kind.ROUTE, ""),
            ChatItem(3, ChatItem.Kind.ASK, "", state = ChatItem.STARTED), ChatItem(4, ChatItem.Kind.ASK, ""), ChatItem(5, ChatItem.Kind.ASSISTANT, ""),
        )
        assertEquals(listOf(1L, 3, 5, 2, 4), ChatItem.routeCardsLast(items).map { it.id })
    }

    @Test
    fun memoryDeduplicatesTrimsAndDeletes() {
        val f = File.createTempFile("mem", ".json").apply { delete() }
        val m = AiMemory(f)
        val a = m.add("  平时都 \n 步行 ")
        assertEquals("平时都 步行", a.text)
        assertEquals(a.id, m.add("平时都 步行").id)
        val b = m.add("公司在人民广场")
        assertEquals(2, AiMemory(f).all().size)
        assertNotNull(m.remove(a.id))
        assertEquals(listOf(b.id), m.all().map { it.id })
        repeat(60) { m.add("第 $it 条") }
        assertEquals(AiMemory.MAX_ENTRIES, m.all().size)
        assertEquals(AiMemory.MAX_LENGTH, m.add("长".repeat(999)).text.length)
        assertThrows(IllegalArgumentException::class.java) { m.add("  ") }
        f.delete()
    }

    private fun source(path: String) = File("src/main/java/com/loclab/freelocation/$path").readText()
}

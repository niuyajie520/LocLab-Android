package com.loclab.freelocation

import com.loclab.freelocation.ai.ChatCommands
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatCommandsTest {

    @Test fun parsesKeyWithSpace() {
        val p = ChatCommands.parse("/定位 上海 人民广场")!!
        assertEquals("定位", p.command.key)
        assertEquals("上海 人民广场", p.arg)
    }

    @Test fun parsesWithoutSpaceAndFullWidthSlash() {
        val p = ChatCommands.parse("／路线西湖到千岛湖 骑行")!!
        assertEquals("路线", p.command.key)
        assertEquals("西湖到千岛湖 骑行", p.arg)
        assertEquals("搜索", ChatCommands.parse("、联网 西湖 游客中心")!!.command.key)
    }

    @Test fun englishAliasesNeedBoundary() {
        assertEquals("定位", ChatCommands.parse("/LOC 25.1,113.2")!!.command.key)
        assertNull(ChatCommands.parse("/location please"))
        assertEquals("状态", ChatCommands.parse("/status")!!.command.key)
    }

    @Test fun unknownOrPlainTextIsNotACommand() {
        assertNull(ChatCommands.parse("把位置设到北京"))
        assertNull(ChatCommands.parse("/abc"))
        assertNull(ChatCommands.parse(""))
    }

    @Test fun suggestFiltersByPrefixUntilSpace() {
        assertEquals(ChatCommands.all.size, ChatCommands.suggest("/").size)
        assertEquals(listOf("定位"), ChatCommands.suggest("/定").map { it.key })
        assertTrue(ChatCommands.suggest("/s").map { it.key }.containsAll(listOf("搜索", "状态", "停止", "收藏", "散步")))
        assertTrue(ChatCommands.suggest("/定位 上海").isEmpty())
        assertTrue(ChatCommands.suggest("你好").isEmpty())
    }

    @Test fun expandCarriesPromptAndArg() {
        val text = ChatCommands.expand(ChatCommands.parse("/搜索 西湖 游客中心")!!)
        assertTrue(text.startsWith("【/搜索 指令】"))
        assertTrue(text.contains("不要调用 set_location"))
        assertTrue(text.endsWith("用户输入：西湖 游客中心"))
        val noArg = ChatCommands.expand(ChatCommands.parse("/定位")!!)
        assertTrue(noArg.contains("先问用户"))
        assertTrue(ChatCommands.expand(ChatCommands.parse("/状态")!!).endsWith("（无）"))
    }

    @Test fun helpAndUniqueNames() {
        assertTrue(ChatCommands.isHelp("/"))
        assertTrue(ChatCommands.isHelp("/帮助"))
        assertFalse(ChatCommands.isHelp("/定位"))
        assertNotNull(ChatCommands.helpText().contains("/路线"))
        val names = ChatCommands.all.flatMap { c -> c.names.map { it.lowercase() } }
        assertEquals(names.size, names.toSet().size)
    }
}

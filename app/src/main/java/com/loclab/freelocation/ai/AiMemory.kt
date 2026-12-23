package com.loclab.freelocation.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class MemoryEntry(val id: Long, val text: String, val createdAt: Long)

/**
 * AI 记住的用户习惯（“公司在哪”“默认步行”之类）。存在 App 私有目录，不进 loclab_prefs，
 * 用户可以在聊天页菜单里逐条查看和删除。
 */
class AiMemory(private val file: File) {

    @Synchronized
    fun all(): List<MemoryEntry> = runCatching {
        if (!file.exists()) return emptyList()
        val arr = JSONArray(file.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            MemoryEntry(o.getLong("id"), o.getString("text"), o.optLong("created"))
        }
    }.getOrDefault(emptyList())

    /** 已有同样内容就返回那一条；满了丢最旧的。 */
    @Synchronized
    fun add(text: String, now: Long = System.currentTimeMillis()): MemoryEntry {
        val clean = text.replace(Regex("\\s+"), " ").trim().take(MAX_LENGTH)
        require(clean.isNotEmpty()) { "内容不能为空" }
        val list = all()
        list.firstOrNull { it.text == clean }?.let { return it }
        val entry = MemoryEntry((list.maxOfOrNull { it.id } ?: 0L) + 1, clean, now)
        write((list + entry).takeLast(MAX_ENTRIES))
        return entry
    }

    @Synchronized
    fun remove(id: Long): MemoryEntry? {
        val list = all()
        val hit = list.firstOrNull { it.id == id } ?: return null
        write(list.filter { it.id != id })
        return hit
    }

    @Synchronized
    fun clear() = write(emptyList())

    private fun write(list: List<MemoryEntry>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("id", it.id).put("text", it.text).put("created", it.createdAt)) }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    companion object {
        const val MAX_ENTRIES = 50
        const val MAX_LENGTH = 200

        fun from(context: Context) = AiMemory(File(context.applicationContext.filesDir, "ai_memory.json"))
    }
}

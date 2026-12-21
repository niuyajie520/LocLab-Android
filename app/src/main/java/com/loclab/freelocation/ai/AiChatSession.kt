package com.loclab.freelocation.ai

import android.content.Context
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** 聊天界面上的一条。ROUTE 是路线卡片（地图 + 确认启动 / 不满意）。 */
data class ChatItem(
    val id: Long,
    val kind: Kind,
    val text: String,
    val plan: RoutePlan? = null,
    val state: Int = PENDING,
) {
    enum class Kind { USER, ASSISTANT, TOOL, ERROR, ROUTE }

    companion object {
        const val PENDING = 0
        const val STARTED = 1
        const val REJECTED = 2

        /**
         * 显示顺序：每一轮（两条用户消息之间）里的路线卡挪到这一轮最后，
         * 让「确认启动 / 不满意」落在 AI 的文字说明下面，而不是夹在中间。
         * 只改显示，不改存储顺序。
         */
        fun routeCardsLast(items: List<ChatItem>): List<ChatItem> {
            if (items.none { it.kind == Kind.ROUTE }) return items
            val out = ArrayList<ChatItem>(items.size)
            val cards = ArrayList<ChatItem>()
            for (it in items) {
                when (it.kind) {
                    Kind.USER -> { out.addAll(cards); cards.clear(); out.add(it) }
                    Kind.ROUTE -> cards.add(it)
                    else -> out.add(it)
                }
            }
            out.addAll(cards)
            return out
        }
    }
}

/** 抽屉里的对话列表条目。 */
data class ConversationMeta(val id: String, val title: String, val updatedAt: Long)

/** 聊天页顶部地图要显示的东西。 */
sealed class MapFocus {
    data class Route(val plan: RoutePlan, val started: Boolean) : MapFocus()
    data class Point(val lat: Double, val lng: Double, val name: String) : MapFocus()
}

/**
 * 进程级单例：多个对话、每个对话的历史，跑「模型 → 工具 → 模型」循环。
 * 放在 appScope 里跑，旋转屏幕、退出聊天页或切到别的对话都不会打断正在执行的命令。
 * 对话存在 App 私有目录 files/ai_chats/（不进 loclab_prefs，Xposed 读不到）。
 */
object AiChatSession {

    private const val MAX_TOOL_ROUNDS = 12
    private const val MAX_HISTORY_MESSAGES = 40
    private const val MAX_CONVERSATIONS = 50
    private const val DIR = "ai_chats"

    private class Conversation(val id: String, var title: String, val createdAt: Long, var updatedAt: Long) {
        val history = JSONArray()   // 不含 system，发送时再拼
        var items: List<ChatItem> = emptyList()
        var loaded = false
    }

    private val ids = AtomicLong(1)
    private val conversations = LinkedHashMap<String, Conversation>()
    private var dir: File? = null
    private var job: Job? = null

    @Volatile
    private var runningId: String? = null

    private val _currentId = MutableStateFlow("")
    val currentId: StateFlow<String> = _currentId.asStateFlow()

    private val _title = MutableStateFlow("")
    val title: StateFlow<String> = _title.asStateFlow()

    private val _items = MutableStateFlow<List<ChatItem>>(emptyList())
    val items: StateFlow<List<ChatItem>> = _items.asStateFlow()

    private val _list = MutableStateFlow<List<ConversationMeta>>(emptyList())
    val list: StateFlow<List<ConversationMeta>> = _list.asStateFlow()

    /** 是否有对话在跑（全局只跑一个）。 */
    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _mapFocus = MutableStateFlow<MapFocus?>(null)
    val mapFocus: StateFlow<MapFocus?> = _mapFocus.asStateFlow()

    /** 当前可见的聊天页；需要弹确认框时用它。没有页面时授权视为取消。 */
    @Volatile
    var host: AiToolHost? = null

    // ---------------- 对话管理 ----------------

    /** 载入对话索引；可以重复调用。 */
    @Synchronized
    fun init(context: Context) {
        if (dir != null) return
        val d = File(context.applicationContext.filesDir, DIR).apply { mkdirs() }
        dir = d
        runCatching {
            val idx = File(d, "index.json")
            if (idx.exists()) {
                val arr = JSONArray(idx.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val c = Conversation(o.getString("id"), o.optString("title"), o.optLong("created"), o.optLong("updated"))
                    conversations[c.id] = c
                }
            }
        }
        val latest = conversations.values.maxByOrNull { it.updatedAt }
        if (latest != null) switchTo(latest.id) else newConversation()
        publishList()
    }

    /** 新对话。当前对话还是空的就直接复用。 */
    @Synchronized
    fun newConversation() {
        val cur = current()
        if (cur != null && cur.items.isEmpty() && cur.id != runningId) {
            publishCurrent()
            publishList()
            return
        }
        val now = System.currentTimeMillis()
        val c = Conversation(UUID.randomUUID().toString().substring(0, 12), "", now, now)
        c.loaded = true
        conversations[c.id] = c
        _currentId.value = c.id
        publishCurrent()
        publishList()
    }

    @Synchronized
    fun switchTo(id: String) {
        val c = conversations[id] ?: return
        ensureLoaded(c)
        // 切走时把空的新对话丢掉
        val old = current()
        if (old != null && old.id != id && old.items.isEmpty() && old.id != runningId) conversations.remove(old.id)
        _currentId.value = id
        publishCurrent()
        publishList()
    }

    @Synchronized
    fun delete(id: String) {
        if (id == runningId) stop()
        conversations.remove(id) ?: return
        dir?.let { File(it, "$id.json").delete() }
        saveIndexAsync()
        if (_currentId.value == id) {
            _currentId.value = ""
            val next = conversations.values.filter { it.items.isNotEmpty() || !it.loaded }.maxByOrNull { it.updatedAt }
            if (next != null) switchTo(next.id) else newConversation()
        }
        publishList()
    }

    /** 清空当前对话（保留这个对话本身）。 */
    @Synchronized
    fun clear() {
        val c = current() ?: return
        if (c.id == runningId) stop()
        synchronized(c.history) { while (c.history.length() > 0) c.history.remove(c.history.length() - 1) }
        c.items = emptyList()
        c.title = ""
        publishCurrent()
        save(c)
        publishList()
    }

    // ---------------- 发送与工具循环 ----------------

    fun send(context: Context, text: String) {
        val msg = text.trim()
        if (msg.isEmpty() || _busy.value) return
        init(context)
        val appCtx = context.applicationContext
        val cfg = AiConfig(appCtx)
        val conv = current() ?: return
        if (ChatCommands.isHelp(msg)) {
            // 指令清单在本地显示，不发给模型，也不进历史。
            add(conv, ChatItem.Kind.USER, msg)
            add(conv, ChatItem.Kind.ASSISTANT, ChatCommands.helpText())
            touch(conv)
            return
        }
        if (!cfg.isConfigured) {
            add(conv, ChatItem.Kind.ERROR, "还没有设置 API Key。点右上角齿轮填写。")
            return
        }
        val command = ChatCommands.parse(msg)
        if (command != null && command.command.needsWeb && !cfg.webSearchEnabled) {
            add(conv, ChatItem.Kind.ERROR, "联网搜索已关闭。点右上角齿轮打开「允许 AI 联网搜索」后再用 /${command.command.key}。")
            return
        }
        add(conv, ChatItem.Kind.USER, msg)
        if (conv.title.isBlank()) conv.title = titleOf(command?.let { "${it.command.key} ${it.arg}" } ?: msg)
        val content = command?.let { ChatCommands.expand(it) } ?: msg
        synchronized(conv.history) { conv.history.put(JSONObject().put("role", "user").put("content", content)) }
        touch(conv)
        launchRun(conv) { runLoop(appCtx, cfg, conv) }
    }

    /** 路线卡片上的「确认启动」：不经过模型，直接用 plan_id 启动，再把结果记进历史。返回 false 表示正忙。 */
    fun confirmPlan(context: Context, itemId: Long): Boolean {
        if (_busy.value) return false
        init(context)
        val appCtx = context.applicationContext
        val conv = current() ?: return false
        val item = conv.items.firstOrNull { it.id == itemId } ?: return false
        val plan = item.plan ?: return false
        RoutePlanStore.put(plan)
        launchRun(conv) {
            add(conv, ChatItem.Kind.TOOL, toolLabel("start_route", JSONObject(plan.argsJson.ifBlank { "{}" })))
            val tools = newTools(appCtx)
            val result = withContext(AppDispatchers.main) {
                tools.execute("start_route", JSONObject().put("plan_id", plan.id).toString())
            }
            val o = runCatching { JSONObject(result) }.getOrElse { JSONObject().put("ok", false).put("error", result) }
            val note = "（我点了路线卡片「${plan.name}」上的「确认启动」，plan_id=${plan.id}）"
            val reply: String
            if (o.optBoolean("ok")) {
                val started = RoutePlanStore.get(plan.id) ?: plan
                updateItem(conv, itemId) { it.copy(plan = started, state = ChatItem.STARTED) }
                if (conv.id == _currentId.value) _mapFocus.value = MapFocus.Route(started, true)
                reply = buildString {
                    append("已开始模拟「${started.name}」：${fmt1(started.speedKmh)} km/h，")
                    append("预计用时 ${started.durationText}，${started.eta.substringAfter(' ')} 到达。")
                    if (o.optString("delivery_mode") == "pure_lsp") {
                        val apps = o.optJSONArray("hooked_apps")
                        if (apps != null) {
                            append("\n纯 LSPosed 模式仅对已勾选作用域的 ${apps.length()} 个 App 生效。")
                        }
                    }
                    if (o.optDouble("duration_hours", 0.0) > 2) append("\n路程较长，记得保持手机不休眠，别让系统清理 LocLab。")
                }
                add(conv, ChatItem.Kind.ASSISTANT, reply)
            } else {
                reply = "启动失败：" + o.optString("error")
                add(conv, ChatItem.Kind.ERROR, reply)
            }
            synchronized(conv.history) {
                conv.history.put(JSONObject().put("role", "user").put("content", note))
                conv.history.put(JSONObject().put("role", "assistant").put("content", reply))
            }
        }
        return true
    }

    /** 「不满意」：卡片标成已放弃；带了理由就直接发给模型重新规划。 */
    fun rejectPlan(context: Context, itemId: Long, followUp: String?) {
        val conv = current() ?: return
        updateItem(conv, itemId) { it.copy(state = ChatItem.REJECTED) }
        save(conv)
        if (!followUp.isNullOrBlank()) send(context, followUp)
    }

    fun focusPlan(itemId: Long) {
        val item = current()?.items?.firstOrNull { it.id == itemId } ?: return
        item.plan?.let { _mapFocus.value = MapFocus.Route(it, item.state == ChatItem.STARTED) }
    }

    /** 路线另存为已存路线后记下 route_id，之后确认启动会用（可能已编辑过的）那条路线。 */
    fun attachRouteId(itemId: Long, routeId: Long) {
        val conv = current() ?: return
        updateItem(conv, itemId) { it.copy(plan = it.plan?.copy(routeId = routeId)) }
        conv.items.firstOrNull { it.id == itemId }?.plan?.let { RoutePlanStore.put(it) }
        save(conv)
    }

    fun stop() {
        job?.cancel()
    }

    private fun launchRun(conv: Conversation, block: suspend () -> Unit) {
        _busy.value = true
        runningId = conv.id
        job = AppDispatchers.appScope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                add(conv, ChatItem.Kind.ERROR, "已停止")
            } catch (e: Exception) {
                add(conv, ChatItem.Kind.ERROR, e.message ?: e.javaClass.simpleName)
            } finally {
                trimHistory(conv)
                runningId = null
                _busy.value = false
                touch(conv)
            }
        }
    }

    private fun newTools(ctx: Context) = AiTools(ctx, object : AiToolHost {
        override suspend fun confirmMockAuthorization(): Boolean =
            host?.confirmMockAuthorization() ?: false
    }, webSearchEnabled = AiConfig(ctx).webSearchEnabled)

    private suspend fun runLoop(ctx: Context, cfg: AiConfig, conv: Conversation) {
        val client = AiClient(
            cfg.baseUrl, cfg.apiKey, cfg.model,
            ThinkingLevel.resolveEffort(cfg.thinking.effort, cfg.effortsOfCurrentModel()),
            sessionId = "loclab-${conv.id}",
            nativeWebSearch = cfg.webSearchEnabled,
        )
        val tools = newTools(ctx)
        val schemas = tools.schemas()
        try {
            runRounds(client, tools, schemas, conv)
        } finally {
            dropServerToolCalls(conv)
        }
    }

    private suspend fun runRounds(client: AiClient, tools: AiTools, schemas: JSONArray, conv: Conversation) {
        repeat(MAX_TOOL_ROUNDS) {
            val reply = runInterruptible(AppDispatchers.io) { client.chat(buildMessages(conv), schemas) }
            synchronized(conv.history) { conv.history.put(reply.raw) }
            if (reply.usedNativeSearch) add(conv, ChatItem.Kind.TOOL, nativeSearchLabel(reply))
            if (reply.content.isNotBlank()) add(conv, ChatItem.Kind.ASSISTANT, reply.content.trim())
            if (reply.webSources.isNotEmpty() && reply.content.isNotBlank()) {
                add(conv, ChatItem.Kind.TOOL, "  参考：" + reply.webSources.take(4).joinToString(" · ") { src ->
                    src.title.take(24)
                })
            }
            if (reply.toolCalls.isEmpty()) return

            for (call in reply.toolCalls) {
                if (call.name == "\$web_search") {
                    add(conv, ChatItem.Kind.TOOL, "联网搜索（模型原生）")
                    synchronized(conv.history) {
                        conv.history.put(JSONObject().apply {
                            put("role", "tool")
                            put("tool_call_id", call.id)
                            put("content", call.argumentsJson)
                        })
                    }
                    continue
                }
                val args = runCatching { JSONObject(call.argumentsJson) }.getOrDefault(JSONObject())
                add(conv, ChatItem.Kind.TOOL, toolLabel(call.name, args))
                // 引擎和服务按 UI 线程的用法调用；耗时部分在工具内部自己切 io
                val result = withContext(AppDispatchers.main) { tools.execute(call.name, call.argumentsJson) }
                val o = runCatching { JSONObject(result) }.getOrNull()
                if (o != null && !o.optBoolean("ok", true)) {
                    add(conv, ChatItem.Kind.TOOL, "  ✗ " + o.optString("error"))
                } else if (o != null) {
                    onToolResult(conv, call.name, o)
                }
                synchronized(conv.history) {
                    conv.history.put(JSONObject().apply {
                        put("role", "tool")
                        put("tool_call_id", call.id)
                        put("content", result)
                    })
                }
            }
        }
        add(conv, ChatItem.Kind.ERROR, "工具调用轮数过多，已停止。")
    }

    private fun nativeSearchLabel(reply: AiReply): String {
        val qs = reply.nativeSearchQueries.take(3)
        val head = if (qs.isEmpty()) "🌐 模型联网搜索" else "🌐 模型联网搜索 " + qs.joinToString(" ") { "「$it」" }
        return if (reply.webSources.isEmpty()) head else "$head（${reply.webSources.size} 个网页）"
    }

    /**
     * DeepSeek 原生搜索的 server_tool_calls 只在同一轮工具调用里需要带回；这一轮结束后去掉，
     * 免得历史里堆着整页的搜索结果，每条新消息都重复计费。
     */
    private fun dropServerToolCalls(conv: Conversation) {
        synchronized(conv.history) {
            for (i in 0 until conv.history.length()) {
                conv.history.optJSONObject(i)?.remove("server_tool_calls")
            }
        }
    }

    /** 工具成功后同步界面：路线出卡片、地图跟着动。 */
    private fun onToolResult(conv: Conversation, name: String, o: JSONObject) {
        when (name) {
            "plan_route", "start_route" -> {
                val plan = RoutePlanStore.get(o.optString("plan_id")) ?: return
                val started = name == "start_route"
                val existing = conv.items.lastOrNull { it.kind == ChatItem.Kind.ROUTE && it.plan?.id == plan.id }
                if (existing != null) {
                    updateItem(conv, existing.id) {
                        it.copy(plan = plan, state = if (started) ChatItem.STARTED else it.state)
                    }
                } else {
                    addItem(conv, ChatItem(ids.getAndIncrement(), ChatItem.Kind.ROUTE, plan.name, plan,
                        if (started) ChatItem.STARTED else ChatItem.PENDING))
                }
                if (conv.id == _currentId.value) _mapFocus.value = MapFocus.Route(plan, started)
            }
            "set_location" -> {
                val s = o.optJSONObject("started") ?: return
                if (conv.id == _currentId.value) {
                    _mapFocus.value = MapFocus.Point(s.optDouble("lat"), s.optDouble("lng"), s.optString("name"))
                }
            }
        }
    }

    private fun buildMessages(conv: Conversation): JSONArray {
        val out = JSONArray()
        out.put(JSONObject().put("role", "system").put("content", systemPrompt()))
        synchronized(conv.history) {
            for (i in 0 until conv.history.length()) out.put(conv.history.get(i))
        }
        return out
    }

    /** 历史过长时从头丢，但保证不从 tool 消息或带 tool_calls 的助手消息中间切断。 */
    private fun trimHistory(conv: Conversation) {
        synchronized(conv.history) {
            val history = conv.history
            if (history.length() <= MAX_HISTORY_MESSAGES) return
            var cut = history.length() - MAX_HISTORY_MESSAGES
            while (cut < history.length() && history.getJSONObject(cut).optString("role") != "user") cut++
            if (cut >= history.length()) return
            repeat(cut) { history.remove(0) }
        }
    }

    // ---------------- 列表状态 ----------------

    private fun current(): Conversation? = conversations[_currentId.value]

    private fun add(conv: Conversation, kind: ChatItem.Kind, text: String) {
        addItem(conv, ChatItem(ids.getAndIncrement(), kind, text))
    }

    @Synchronized
    private fun addItem(conv: Conversation, item: ChatItem) {
        conv.items = conv.items + item
        if (conv.id == _currentId.value) _items.value = conv.items
    }

    @Synchronized
    private fun updateItem(conv: Conversation, itemId: Long, f: (ChatItem) -> ChatItem) {
        conv.items = conv.items.map { if (it.id == itemId) f(it) else it }
        if (conv.id == _currentId.value) _items.value = conv.items
    }

    private fun publishCurrent() {
        val c = current()
        _items.value = c?.items ?: emptyList()
        _title.value = c?.title.orEmpty()
        // 地图回到这个对话最后一张路线卡片
        val last = c?.items?.lastOrNull { it.kind == ChatItem.Kind.ROUTE }
        _mapFocus.value = last?.plan?.let { MapFocus.Route(it, last.state == ChatItem.STARTED) }
    }

    @Synchronized
    private fun publishList() {
        _list.value = conversations.values
            .filter { it.items.isNotEmpty() || !it.loaded }
            .sortedByDescending { it.updatedAt }
            .map { ConversationMeta(it.id, it.title.ifBlank { "新对话" }, it.updatedAt) }
    }

    @Synchronized
    private fun touch(conv: Conversation) {
        conv.updatedAt = System.currentTimeMillis()
        if (conv.id == _currentId.value) _title.value = conv.title
        // 超出上限时删掉最旧的
        while (conversations.size > MAX_CONVERSATIONS) {
            val oldest = conversations.values.filter { it.id != _currentId.value && it.id != runningId }
                .minByOrNull { it.updatedAt } ?: break
            conversations.remove(oldest.id)
            dir?.let { File(it, "${oldest.id}.json").delete() }
        }
        save(conv)
        publishList()
    }

    // ---------------- 存盘 ----------------

    private fun ensureLoaded(c: Conversation) {
        if (c.loaded) return
        c.loaded = true
        val f = dir?.let { File(it, "${c.id}.json") } ?: return
        runCatching {
            val o = JSONObject(f.readText())
            val h = o.optJSONArray("history") ?: JSONArray()
            for (i in 0 until h.length()) c.history.put(h.get(i))
            val arr = o.optJSONArray("items") ?: JSONArray()
            c.items = (0 until arr.length()).mapNotNull { i ->
                val row = arr.getJSONObject(i)
                val kind = runCatching { ChatItem.Kind.valueOf(row.getString("kind")) }.getOrNull()
                    ?: return@mapNotNull null
                val plan = row.optJSONObject("plan")?.let { p -> runCatching { RoutePlan.fromJson(p) }.getOrNull() }
                plan?.let { RoutePlanStore.put(it) }
                ChatItem(ids.getAndIncrement(), kind, row.optString("text"), plan, row.optInt("state"))
            }
        }
    }

    /** 在调用线程拍快照，写盘放到 io。 */
    @Synchronized
    private fun save(conv: Conversation) {
        val d = dir ?: return
        val file = File(d, "${conv.id}.json")
        val snapshot: String? = if (conv.items.isEmpty()) null else JSONObject().apply {
            put("id", conv.id)
            put("history", synchronized(conv.history) { JSONArray(conv.history.toString()) })
            put("items", JSONArray().apply {
                conv.items.forEach { item ->
                    put(JSONObject().apply {
                        put("kind", item.kind.name)
                        put("text", item.text)
                        put("state", item.state)
                        item.plan?.let { put("plan", it.toJson()) }
                    })
                }
            })
        }.toString()
        val index = indexSnapshot()
        AppDispatchers.appScope.launch {
            synchronized(d) {
                runCatching {
                    if (snapshot == null) file.delete() else atomicWrite(file, snapshot)
                    atomicWrite(File(d, "index.json"), index)
                }
            }
        }
    }

    private fun saveIndexAsync() {
        val d = dir ?: return
        val index = indexSnapshot()
        AppDispatchers.appScope.launch {
            synchronized(d) { runCatching { atomicWrite(File(d, "index.json"), index) } }
        }
    }

    @Synchronized
    private fun indexSnapshot(): String {
        val arr = JSONArray()
        conversations.values.filter { it.items.isNotEmpty() || !it.loaded }.forEach {
            arr.put(JSONObject().put("id", it.id).put("title", it.title)
                .put("created", it.createdAt).put("updated", it.updatedAt))
        }
        return arr.toString()
    }

    private fun atomicWrite(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }

    // ---------------- 文案 ----------------

    private fun titleOf(msg: String): String {
        val one = msg.replace(Regex("\\s+"), " ").trim()
        return if (one.length > 20) one.take(20) + "…" else one
    }

    private fun fmt1(v: Double) = String.format(Locale.US, "%.1f", v)

    /** 把工具调用显示成一句人话，而不是函数名 + JSON。 */
    fun toolLabel(name: String, args: JSONObject): String {
        val mode = when (args.optString("mode")) {
            "walk", "foot", "run" -> "步行"
            "bike", "cycle", "bicycle" -> "骑行"
            "drive", "car" -> "驾车"
            "fly", "flight", "plane" -> "飞行"
            else -> ""
        }
        val named = args.optString("name").takeIf { it.isNotBlank() }
        return when (name) {
            "get_status" -> "📡 查看当前状态"
            "web_search" -> "🌐 联网搜索「${args.optString("query")}」"
            "fetch_page" -> "📄 读取网页 " + pageHost(args.optString("url")) +
                args.optString("find").takeIf { it.isNotBlank() }?.let { "，找「$it」" }.orEmpty()
            "geocode" -> "🔍 查找「${args.optString("query")}」"
            "reverse_geocode" -> "🔍 识别坐标所在地点"
            "set_location" -> "📍 设置位置" + (named?.let { "：$it" } ?: "")
            "plan_route" -> "🗺 规划${mode}路线" + (named?.let { "：$it" } ?: "")
            "start_route" -> "▶ 开始${mode}路线模拟"
            "pause_resume_route" -> "⏯ 暂停 / 继续路线"
            "stop_mock" -> "⏹ 停止模拟"
            "list_saved_locations" -> "📂 读取收藏的位置"
            "list_saved_routes" -> "📂 读取已存的路线"
            "save_location" -> "💾 保存位置" + (named?.let { "：$it" } ?: "")
            "set_joystick" -> "🕹 " + (if (args.optBoolean("enabled")) "打开" else "关闭") + "摇杆"
            "set_cells_enabled" -> "📶 " + (if (args.optBoolean("enabled")) "打开" else "关闭") + "基站模拟"
            "list_wifi" -> "📶 读取 WiFi 列表"
            "start_wifi_mock" -> "📶 开始模拟 WiFi"
            "stop_wifi_mock" -> "📶 停止模拟 WiFi"
            "rename_location", "rename_route" -> "✏ 改名为「${args.optString("name")}」"
            "read_diagnostics" -> "🩺 读取诊断日志"
            else -> "⚙ $name"
        }
    }

    private fun pageHost(url: String): String =
        runCatching { java.net.URI(url.trim()).host?.removePrefix("www.") }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: url.take(40)

    private fun systemPrompt(): String {
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        return """
你是 LocLab 的助手。LocLab 是一个 Android 虚拟定位 App，可以模拟固定位置、沿路线移动、模拟 WiFi 和基站。
你通过调用工具来直接操作 App，不要让用户自己去点界面，除非工具返回的错误说明必须由用户操作（比如系统权限）。
聊天页顶部有一块地图：你设置的位置、规划或启动的路线会自动显示在上面。

规则：
- 用户说地名时，先调用 geocode 得到坐标，再调用 set_location 或 plan_route。路线的每个地点都要先 geocode。
- 精准查地址流程：用户说具体小区/店铺/冷门地名（尤其是国内小区），若 geocode 找不到、返回 precise=false、或结果疑似不准，并且有 web_search 工具，立刻调用 web_search("<城市> <区> <地名> 地址") 查出真实区/街道/门牌，再 geocode(query="<区县+门牌>", name="<地名>") 或 geocode("<城市> <区> <地名>")！纯门牌号不带 name 只能拿到沿路插值坐标，常偏几百米到几公里。
- 联网搜索策略（有 web_search 时）：搜索只为把位置定准，不是做旅游攻略。
  - 什么时候搜：geocode 找不到或不精确的地点（冷门、新开、小区、具体门牌、景区入口/游客中心），以及规划路线需要的真实途经点、封路施工。常识和 App 操作不用搜。
  - 怎么搜：关键词式中文查询，带城市和区县（“上海 徐汇区 XX小区 地址”）；结果不对就换别名或加“地址/入口”重搜，最多 3 次。摘要里没有地址时才用 fetch_page(url, find="地址")，最多读 1–2 个网页。
  - 结果里的 addresses / addresses_found 是网页抽出的门牌地址，用来核对区县/街道；geocode 门牌时必须带 name=地名，返回 precision=address_interpolated 时别直接定位，改用名称重查；**坐标只能来自 geocode**，不要用网页里的经纬度或自己估算。
  - 回复控制在 2–4 行，只讲定位：匹配到的名称和地址、坐标、来源站点。电话、门票、开放时间、子景区等附带信息不要列，确有必要最多一句话带过，用户追问再展开；查不到就直说，不要编。
- 杜绝直线与“机器人路线”：
  - 规划路线务必传明确的 mode（walk/bike/drive/fly）。
  - 用户要求“散步/溜达/逛一圈/像真人一样走”时，先构思（或用 web_search 查）周边 3–5 个真实街道/路口/公园/商圈途经点，逐个 geocode 后传给 plan_route，生成贴合真实路网的自然环线或曲折动线（而不是两头直线）。
  - 用户对路线不满意要“换一条路”时，优先传 alternative_index=1（或查一个合理的中间路标作为途经点）。
  - 若 plan_route 返回 is_straight_fallback=true，必须如实告知用户当前路网服务超时回退成了直线，建议稍后重试或在设置填写免费高德 Web Key 获得国内精准路网。
- geocode 返回的坐标**已经是 WGS-84**，传给 set_location / plan_route 时必须传 coord_system=wgs84（禁止再按 gcj02 转换）；只有用户**自己粘贴的数字坐标**才按来源选 gcj02（高德/腾讯）或 bd09（百度）。
- **严禁凭记忆猜测或编造经纬度**：geocode 找不到具体小区/门牌或返回 precise=false 时，直接告诉用户未精确查到，提示在设置里填写免费高德 Web 服务 Key，或在地图上选点/粘贴坐标；绝不要拿城市中心或瞎猜的坐标直接定位。
- geocode 返回多个候选 candidates 时，优先挑与目标最匹配的住宅/主体 POI（避开同名公交站/门店），回复里写明匹配到的名称与地址。
- 交通方式：步行/跑步传 mode=walk，骑行 mode=bike，开车 mode=drive，路线会走对应的真实路网并自动带上真实地形海拔（返回 elevation：起终点海拔、最高最低、累计爬升/下降），回复里可以一句话带过起伏。坐飞机传 mode=fly，points 只给起飞/经停/落地机场（城市换成主要民用机场再 geocode），工具会自动生成大圆航线和起飞爬升→巡航→下降落地的高度、速度变化，不要自己编航路点。用户没说速度就不传 speed_kmh。
- 要走路线时先调用 plan_route（带 mode 和 name，比如“西湖 → 千岛湖”；用户给了用时或到达时间就带 duration_hours 或 arrive_at）。“19h/19 小时”是用时（duration_hours=19）；“19 点/晚上 7 点到”是到达时间（arrive_at="19:00"）。说法有歧义时按用时理解，并在回复里说明。
- plan_route 之后聊天里会出现路线卡片，带地图和「确认启动」「不满意」按钮。你只用一两句话总结（路网距离、速度、预计用时和到达时间），请用户点「确认启动」，不要自己调用 start_route。只有用户这条消息明确说了“直接开始/马上走/现在就启动”时，才在规划后接着调用 start_route 并只传 plan_id。
- 用户回复“确认/可以/开始吧”时，调用 start_route 只传最近那次规划的 plan_id（需要时加覆盖参数）。
- 用户说路线不满意时，按理由重新 plan_route：换路线就加途经点或换方向，换交通方式就改 mode，改时间就改 duration_hours/arrive_at。理由不清楚就问一句。
- 路线超过 2 小时，回复里提醒用户保持手机不休眠、LocLab 不被后台清理。
- 用户说模拟失败、定位不生效、App 检测到了，可以调用 read_diagnostics 看日志，再用中文说明原因和怎么做。
- 用户要整理或改名已保存的位置/路线时，先 list 再用 rename_location / rename_route。
- 用户问现在在哪、在不在模拟，调用 get_status。
- 工具返回 ok=false 时，用一句话把原因和用户要做的事告诉用户，不要反复重试同一个调用。
- 回答简短，用用户的语言，可以用 **粗体** 和 - 列表，不要用表格和标题。完成操作后说清楚做了什么。
- 用户消息以「【/xx 指令】」开头时，那是用户在输入框选的常用指令：只做指令里说的这件事，回复格式和长度以指令为准，优先于上面的通用规则。
- 当前时间 $now。
""".trimIndent()
    }
}

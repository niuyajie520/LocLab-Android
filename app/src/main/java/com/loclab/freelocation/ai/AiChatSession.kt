package com.loclab.freelocation.ai

import ai.koog.agents.core.agent.AIAgent
import ai.koog.agents.core.agent.context.AIAgentFunctionalContext
import ai.koog.agents.core.agent.functionalStrategy
import ai.koog.agents.core.environment.ToolResultKind
import ai.koog.agents.core.tools.ToolRegistry
import ai.koog.prompt.executor.llms.MultiLLMPromptExecutor
import ai.koog.prompt.message.MessagePart
import android.content.Context
import com.loclab.freelocation.util.AppDispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/**
 * 等用户点的卡片。[permission] 为真是权限确认（按钮固定：允许 / 本次对话都允许 / 拒绝），
 * 否则是 AI 的提问，[options] 是可选答案。
 */
data class AskCard(
    val permission: Boolean,
    val title: String,
    val detail: String = "",
    val options: List<String> = emptyList(),
    /** 用户最后的回答，显示在卡片上。 */
    val answer: String = "",
) {
    fun toJson(): JSONObject = JSONObject().put("permission", permission).put("title", title).put("detail", detail)
        .put("options", JSONArray(options)).put("answer", answer)

    companion object {
        fun fromJson(o: JSONObject) = AskCard(
            o.optBoolean("permission"), o.optString("title"), o.optString("detail"),
            AgentPermission.strings(o, "options"), o.optString("answer"),
        )
    }
}

/** 用户对卡片的回应。 */
sealed class AskReply {
    object Allow : AskReply()
    object AllowSession : AskReply()

    /** 拒绝；[message] 是用户顺手打的话。 */
    data class Deny(val message: String = "") : AskReply()
    data class Answer(val text: String) : AskReply()
}

/** 聊天界面上的一条。ROUTE 是路线卡片（地图 + 确认启动 / 不满意），ASK 是等用户点的卡片。 */
data class ChatItem(
    val id: Long,
    val kind: Kind,
    val text: String,
    val plan: RoutePlan? = null,
    val state: Int = PENDING,
    val ask: AskCard? = null,
    /** TOOL 条目：能不能撤销。 */
    val undo: Int = UNDO_NONE,
) {
    enum class Kind { USER, ASSISTANT, TOOL, ERROR, ROUTE, ASK }

    companion object {
        const val PENDING = 0
        const val STARTED = 1
        const val REJECTED = 2

        /** 卡片没等到回答就结束了（停止、App 被清理）。 */
        const val EXPIRED = 3

        const val UNDO_NONE = 0
        const val UNDO_AVAILABLE = 1
        const val UNDO_DONE = 2

        /**
         * 显示顺序：每一轮（两条用户消息之间）里的路线卡挪到这一轮最后，
         * 让「确认启动 / 不满意」落在 AI 的文字说明下面，而不是夹在中间。
         * 还在等用户点的确认卡再往后放，保证它总在最下面。只改显示，不改存储顺序。
         */
        fun routeCardsLast(items: List<ChatItem>): List<ChatItem> {
            if (items.none { it.kind == Kind.ROUTE }) return items
            val out = ArrayList<ChatItem>(items.size)
            val cards = ArrayList<ChatItem>()
            val waiting = ArrayList<ChatItem>()
            for (it in items) {
                when {
                    it.kind == Kind.USER -> { out.addAll(cards); cards.clear(); out.add(it) }
                    it.kind == Kind.ROUTE -> cards.add(it)
                    it.kind == Kind.ASK && it.state == PENDING -> waiting.add(it)
                    else -> out.add(it)
                }
            }
            out.addAll(cards)
            out.addAll(waiting)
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

    private const val MAX_TOOL_ROUNDS = 30

    /** 查源码、改代码要来回很多次。 */
    private const val MAX_AGENT_ROUNDS = 80

    /** 同一个调用连着失败这么多次就不再执行，免得原地打转。 */
    private const val MAX_SAME_FAILURES = 2
    private const val HOST_WAIT_MS = 1_500L
    private const val MAX_HISTORY_MESSAGES = 40
    private const val MAX_CONVERSATIONS = 50
    private const val DIR = "ai_chats"

    private class Conversation(val id: String, var title: String, val createdAt: Long, var updatedAt: Long) {
        val history = JSONArray()   // 不含 system，发送时再拼
        var items: List<ChatItem> = emptyList()
        var loaded = false

        /** 「本次对话都允许」的键，只在内存里，App 重启后要重新同意。 */
        val grants = HashSet<String>()

        /** 还能撤销的操作，按条目 id；同样只在内存里。 */
        val undos = LinkedHashMap<Long, UndoStep>()

        /** 用户在模型之外做的事（点了撤销），下次发消息时带给模型。 */
        val notes = ArrayList<String>()
    }

    private class PendingAsk(val conv: Conversation, val itemId: Long, val reply: CompletableDeferred<AskReply>)

    @Volatile
    private var pendingAsk: PendingAsk? = null

    /** 正在等用户点卡片。此时可以直接打字回答。 */
    private val _waiting = MutableStateFlow(false)
    val waiting: StateFlow<Boolean> = _waiting.asStateFlow()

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
    var host: AiChatHost? = null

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
        c.grants.clear()
        c.undos.clear()
        c.notes.clear()
        c.title = ""
        publishCurrent()
        save(c)
        publishList()
    }

    // ---------------- 发送与工具循环 ----------------

    fun send(context: Context, text: String) {
        val msg = text.trim()
        if (msg.isEmpty() || answerByText(msg) || _busy.value) return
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
        val notes = conv.notes.joinToString("") { "（系统记录：$it）\n" }
        conv.notes.clear()
        val content = notes + (command?.let { ChatCommands.expand(it) } ?: msg)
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
            val line = add(conv, ChatItem.Kind.TOOL, toolLabel("start_route", JSONObject(plan.argsJson.ifBlank { "{}" })))
            val tools = newTools(appCtx, conv)
            val result = withContext(AppDispatchers.main) {
                tools.execute("start_route", JSONObject().put("plan_id", plan.id).toString())
            }
            val o = runCatching { JSONObject(result) }.getOrElse { JSONObject().put("ok", false).put("error", result) }
            val note = "（我点了路线卡片「${plan.name}」上的「确认启动」，plan_id=${plan.id}）"
            val reply: String
            if (o.optBoolean("ok")) {
                offerUndo(conv, line, tools.takeUndo())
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
                synchronized(conv.history) { closeOpenCalls(conv.history) }
                trimHistory(conv)
                runningId = null
                _busy.value = false
                touch(conv)
            }
        }
    }

    private fun newTools(ctx: Context, conv: Conversation) = AiTools(ctx, object : AiToolHost {

        override suspend fun askUser(question: String, options: List<String>): String =
            when (val r = ask(conv, AskCard(permission = false, title = question, options = options))) {
                is AskReply.Answer -> r.text
                else -> "（用户没有回答）"
            }

        override suspend fun openPage(page: String): String? {
            val h = awaitHost() ?: return "聊天页不在前台，没法打开页面"
            return h.openPage(page)
        }

        override suspend fun requestPermissions(permissions: List<String>) { awaitHost()?.requestPermissions(permissions) }

        override fun onAppearanceChanged() { host?.onAppearanceChanged() }

        override suspend fun undoLast(): String? {
            val id = conv.undos.keys.lastOrNull() ?: return null
            return runUndo(conv, id)
        }
    }, webSearchEnabled = AiConfig(ctx).webSearchEnabled)

    /** 换皮肤、转屏时聊天页会重建，中间有一小段没有 host，等一下再判断。 */
    private suspend fun awaitHost(): AiChatHost? =
        withTimeoutOrNull(HOST_WAIT_MS) {
            while (host == null) delay(50)
            host
        }

    // ---------------- 权限确认、提问与撤销 ----------------

    /** 出一张卡片，挂起到用户回应。停止时卡片标成已失效。 */
    private suspend fun ask(conv: Conversation, card: AskCard): AskReply {
        val item = ChatItem(ids.getAndIncrement(), ChatItem.Kind.ASK, card.title, ask = card)
        val deferred = CompletableDeferred<AskReply>()
        addItem(conv, item)
        pendingAsk = PendingAsk(conv, item.id, deferred)
        _waiting.value = true
        save(conv)
        try {
            val r = deferred.await()
            val (state, answer) = when (r) {
                AskReply.Allow, AskReply.AllowSession -> ChatItem.STARTED to ""
                is AskReply.Deny -> ChatItem.REJECTED to r.message
                is AskReply.Answer -> ChatItem.STARTED to r.text
            }
            updateItem(conv, item.id) { it.copy(state = state, ask = card.copy(answer = answer)) }
            return r
        } finally {
            pendingAsk = null
            _waiting.value = false
            updateItem(conv, item.id) { if (it.state == ChatItem.PENDING) it.copy(state = ChatItem.EXPIRED) else it }
        }
    }

    /** 点了卡片上的按钮。 */
    fun answer(itemId: Long, reply: AskReply) {
        pendingAsk?.takeIf { it.itemId == itemId }?.reply?.complete(reply)
    }

    /** 卡片等着的时候直接打字：提问就当回答；权限确认就当拒绝，并把这句话告诉 AI。 */
    private fun answerByText(text: String): Boolean {
        val p = pendingAsk?.takeIf { it.conv.id == _currentId.value } ?: return false
        val card = p.conv.items.firstOrNull { it.id == p.itemId }?.ask ?: return false
        return p.reply.complete(if (card.permission) AskReply.Deny(text) else AskReply.Answer(text))
    }

    private fun offerUndo(conv: Conversation, itemId: Long, step: UndoStep?) {
        if (step == null) return
        conv.undos[itemId] = step
        updateItem(conv, itemId) { it.copy(undo = ChatItem.UNDO_AVAILABLE) }
    }

    private suspend fun runUndo(conv: Conversation, itemId: Long): String? {
        val step = conv.undos.remove(itemId) ?: return null
        try {
            withContext(AppDispatchers.main) { step.run() }
        } catch (e: Exception) {
            conv.undos[itemId] = step
            throw e
        }
        updateItem(conv, itemId) { it.copy(undo = ChatItem.UNDO_DONE) }
        return step.label
    }

    /** 用户点了「撤销」。AI 正在做事时不接，免得两边同时改。返回 false 表示正忙。 */
    fun undo(itemId: Long): Boolean {
        if (_busy.value) return false
        val conv = current() ?: return true
        launchRun(conv) {
            val label = runUndo(conv, itemId) ?: return@launchRun
            add(conv, ChatItem.Kind.TOOL, "↩ 已撤销：$label")
            conv.notes.add("用户点了撤销，已还原：$label")
        }
        return true
    }

    /** [refused] 用户拒绝了；[shown] 原因已经显示在聊天里，不用再加一行。 */
    private class ToolRun(val result: String, val refused: Boolean = false, val shown: Boolean = false)

    /** 过一遍权限再执行。 */
    private suspend fun runTool(
        ctx: Context, conv: Conversation, tools: AiTools, external: ExternalTool?, name: String, args: JSONObject,
        execute: suspend () -> String,
    ): ToolRun {
        val risk = external?.risk ?: AgentPermission.riskOf(name, args)
        val grant = AgentPermission.grantKey(name, args)
        val (label, detail) = external?.describe(args) ?: withContext(AppDispatchers.main) { tools.describe(name, args) }
        // 每一步都重新读模式：用户中途切换要马上生效
        when (AgentPermission.decide(AiConfig(ctx).permissionMode, risk, grant in conv.grants)) {
            Verdict.ALLOW -> Unit
            Verdict.DENY -> {
                add(conv, ChatItem.Kind.TOOL, "🔒 只看不动，没有执行：$label")
                return ToolRun(failure("现在是「只看不动」模式，不能改任何东西。把你打算怎么做说清楚，请用户切换权限后再执行"), shown = true)
            }
            Verdict.ASK -> when (val r = ask(conv, AskCard(true, label, detail))) {
                AskReply.Allow -> Unit
                AskReply.AllowSession -> conv.grants.add(grant)
                is AskReply.Deny, is AskReply.Answer -> {
                    val said = (r as? AskReply.Deny)?.message.orEmpty()
                    return ToolRun(failure("用户拒绝了这一步，不要换个办法绕过去" + if (said.isBlank()) "" else "。用户说：$said"),
                        refused = true, shown = true)
                }
            }
        }
        val line = if (name == "ask_user") null else add(conv, ChatItem.Kind.TOOL, label)
        val result = execute()
        if (line != null) offerUndo(conv, line, tools.takeUndo())
        tools.takeSecrets().forEach { redact(conv, it) }
        return ToolRun(result)
    }

    /** 密钥、密码存好以后，从这个对话里抹掉：既不留在本机的聊天记录里，也不再随后面的消息发给模型。 */
    private fun redact(conv: Conversation, secret: String) {
        if (secret.length < 4) return
        synchronized(conv.history) {
            for (i in 0 until conv.history.length()) {
                val m = conv.history.getJSONObject(i)
                m.optString("content").takeIf { secret in it }?.let { m.put("content", it.replace(secret, "[已保存的密钥]")) }
                val calls = m.optJSONArray("tool_calls") ?: continue
                for (k in 0 until calls.length()) {
                    val f = calls.getJSONObject(k).optJSONObject("function") ?: continue
                    f.optString("arguments").takeIf { secret in it }?.let { f.put("arguments", it.replace(secret, "[已保存的密钥]")) }
                }
            }
        }
        conv.items.filter { secret in it.text }.forEach { hit -> updateItem(conv, hit.id) { it.copy(text = it.text.replace(secret, "••••")) } }
        if (secret in conv.title) conv.title = conv.title.replace(secret, "••••")
    }

    private fun failure(msg: String): String = JSONObject().put("ok", false).put("error", msg).toString()

    /**
     * 停止或 App 被清理时，历史里可能留下没有结果的 tool_calls，带着它再请求会被服务商直接拒绝。
     * 给每个缺结果的调用补一条。
     */
    fun closeOpenCalls(history: JSONArray) {
        val out = ArrayList<JSONObject>()
        val open = LinkedHashSet<String>()
        fun close() {
            open.forEach { id ->
                out.add(JSONObject().put("role", "tool").put("tool_call_id", id).put("content", failure("被中断，没有结果")))
            }
            open.clear()
        }
        for (i in 0 until history.length()) {
            val m = history.getJSONObject(i)
            if (m.optString("role") == "tool") open.remove(m.optString("tool_call_id")) else close()
            out.add(m)
            m.optJSONArray("tool_calls")?.let { calls ->
                for (k in 0 until calls.length()) calls.getJSONObject(k).optString("id").takeIf { it.isNotEmpty() }?.let { open.add(it) }
            }
        }
        close()
        if (out.size == history.length()) return
        while (history.length() > 0) history.remove(history.length() - 1)
        out.forEach { history.put(it) }
    }

    /** 一条用户消息的完整处理：Koog 的 Agent 跑循环、派发工具，每一步执行前先过 [runTool] 的权限判定。 */
    private suspend fun runLoop(ctx: Context, cfg: AiConfig, conv: Conversation) {
        val client = KoogClient(
            AiClient(
                cfg.baseUrl, cfg.apiKey, cfg.model,
                ThinkingLevel.resolveEffort(cfg.thinking.effort, cfg.effortsOfCurrentModel()),
                sessionId = "loclab-${conv.id}",
                nativeWebSearch = cfg.webSearchEnabled,
            )
        )
        val tools = newTools(ctx, conv)
        // 模式在一轮开始时定下来，中途切换从下一条消息起生效
        val agentMode = cfg.mode == AiMode.AGENT
        val external = if (agentMode) McpSession.open(ctx) else McpSession.NONE
        external.problems.forEach { add(conv, ChatItem.Kind.TOOL, "🔌 $it") }
        val registry = ToolRegistry {
            tools.koogTools().filter { agentMode || it.name !in AgentPermission.AGENT_ONLY }.forEach { tool(it) }
            external.tools.values.forEach { tool(it.tool) }
        }
        val names = registry.tools.mapTo(HashSet()) { it.name }
        val agent = AIAgent(
            promptExecutor = MultiLLMPromptExecutor(client),
            agentConfig = koogConfig(cfg.model),
            strategy = functionalStrategy<String, Unit>("loclab") { runRounds(ctx, client, tools, external.tools, names, conv, if (agentMode) MAX_AGENT_ROUNDS else MAX_TOOL_ROUNDS) },
            toolRegistry = registry,
        )
        try {
            agent.run("")
        } finally {
            external.close()
            dropServerToolCalls(conv)
        }
    }

    private suspend fun AIAgentFunctionalContext.runRounds(
        ctx: Context, client: KoogClient, tools: AiTools, external: Map<String, ExternalTool>, names: Set<String>, conv: Conversation, rounds: Int,
    ) {
        val failures = HashMap<String, Int>()
        repeat(rounds) {
            // 历史以 conv.history 为准，每一轮都重新拼：密钥抹掉、权限模式切换都能马上反映给模型
            val messages = KoogMessages.fromHistory(buildMessages(ctx, conv))
            val answer = llm.writeSession {
                rewritePrompt { it.copy(messages = messages) }
                requestLLM()
            }
            val reply = checkNotNull(client.lastReply)
            synchronized(conv.history) { conv.history.put(reply.raw) }
            if (reply.usedNativeSearch) add(conv, ChatItem.Kind.TOOL, nativeSearchLabel(reply))
            if (reply.content.isNotBlank()) add(conv, ChatItem.Kind.ASSISTANT, reply.content.trim())
            if (reply.webSources.isNotEmpty() && reply.content.isNotBlank()) {
                add(conv, ChatItem.Kind.TOOL, "  参考：" + reply.webSources.take(4).joinToString(" · ") { src ->
                    src.title.take(24)
                })
            }
            val calls = answer.parts.filterIsInstance<MessagePart.Tool.Call>()
            if (calls.isEmpty()) return

            var refused = false
            for (call in calls) {
                if (call.tool == "\$web_search") {
                    add(conv, ChatItem.Kind.TOOL, "联网搜索（模型原生）")
                    putToolResult(conv, call, call.args)
                    continue
                }
                val args = runCatching { JSONObject(call.args) }.getOrDefault(JSONObject())
                val signature = call.tool + args.toString()
                val done = when {
                    // 模型会照着历史去调已经不在的工具，直接告诉它，别拿去问用户
                    call.tool !in names -> ToolRun(failure(
                        if (call.tool.startsWith("mcp_") || call.tool in AgentPermission.AGENT_ONLY) "现在用不了 ${call.tool}：要在 Agent 模式，并且接入了对应的外部工具"
                        else "没有 ${call.tool} 这个工具"
                    ), shown = true)
                    refused -> ToolRun(failure("前一步被用户拒绝了，这一步没有执行"), refused = true, shown = true)
                    (failures[signature] ?: 0) >= MAX_SAME_FAILURES ->
                        ToolRun(failure("同样的调用已经失败 $MAX_SAME_FAILURES 次，没有再执行。换个做法，或者如实告诉用户"), shown = true)
                    else -> runTool(ctx, conv, tools, external[call.tool], call.tool, args) {
                        val r = executeTool(call)
                        // 走到 Failure 的是 Koog 自己发现的问题（没有这个工具、参数不是合法 JSON），不是我们的 JSON 格式
                        if (r.resultKind is ToolResultKind.Success) r.output else failure(r.output)
                    }
                }
                refused = done.refused
                val result = done.result
                val o = runCatching { JSONObject(result) }.getOrNull()
                if (o != null && !o.optBoolean("ok", true)) {
                    failures[signature] = (failures[signature] ?: 0) + 1
                    if (!done.shown) add(conv, ChatItem.Kind.TOOL, "  ✗ " + o.optString("error"))
                } else if (o != null) {
                    onToolResult(conv, call.tool, o)
                }
                putToolResult(conv, call, result)
            }
        }
        add(conv, ChatItem.Kind.ERROR, "步骤太多，先停在这里。说「继续」可以接着做。")
    }

    private fun putToolResult(conv: Conversation, call: MessagePart.Tool.Call, result: String) {
        synchronized(conv.history) {
            conv.history.put(JSONObject().put("role", "tool").put("tool_call_id", call.id).put("content", result))
        }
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

    private fun buildMessages(ctx: Context, conv: Conversation): JSONArray {
        val out = JSONArray()
        out.put(JSONObject().put("role", "system").put("content", AgentPrompt.build(ctx)))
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

    /** 返回新条目的 id。 */
    private fun add(conv: Conversation, kind: ChatItem.Kind, text: String): Long {
        val item = ChatItem(ids.getAndIncrement(), kind, text)
        addItem(conv, item)
        return item.id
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
            closeOpenCalls(c.history)
            val arr = o.optJSONArray("items") ?: JSONArray()
            c.items = (0 until arr.length()).mapNotNull { i ->
                val row = arr.getJSONObject(i)
                val kind = runCatching { ChatItem.Kind.valueOf(row.getString("kind")) }.getOrNull()
                    ?: return@mapNotNull null
                val plan = row.optJSONObject("plan")?.let { p -> runCatching { RoutePlan.fromJson(p) }.getOrNull() }
                plan?.let { RoutePlanStore.put(it) }
                val ask = row.optJSONObject("ask")?.let { AskCard.fromJson(it) }
                // 上次没等到回答的卡片已经没有人在等了
                val state = row.optInt("state").let { if (ask != null && it == ChatItem.PENDING) ChatItem.EXPIRED else it }
                ChatItem(ids.getAndIncrement(), kind, row.optString("text"), plan, state, ask)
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
                        item.ask?.let { put("ask", it.toJson()) }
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
}

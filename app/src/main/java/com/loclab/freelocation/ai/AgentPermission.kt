package com.loclab.freelocation.ai

import org.json.JSONObject
import java.util.Locale

/** 聊天页的两个模式。只有用户能在界面上切换，没有任何工具可以改它。 */
enum class AiMode(val id: String) {
    /** 操作 LocLab 的全部功能。 */
    CHAT("chat"),

    /** 在聊天模式之上，还能用外部工具（MCP）、查源码修 bug。 */
    AGENT("agent");

    companion object {
        fun fromId(id: String?): AiMode = entries.firstOrNull { it.id == id } ?: CHAT
    }
}

/**
 * 权限模式，做法参照 Claude Code：由程序在执行前判定，模型说什么都绕不过去。
 * 同样只有用户能改。
 */
enum class PermissionMode(val id: String) {
    /** 只看不动：只能查询和出方案。 */
    READ_ONLY("read_only"),

    /** 每次都问：任何改动先经用户同意。 */
    ASK("ask"),

    /** 自动（默认）：没风险的直接做，有风险的先问。 */
    AUTO("auto"),

    /** 完全权限：什么都直接做，不再问；做错了靠撤销。 */
    FULL("full");

    companion object {
        fun fromId(id: String?): PermissionMode = entries.firstOrNull { it.id == id } ?: AUTO
    }
}

/**
 * 一次工具调用的风险。改动只分有风险和没风险两类，没有「AI 不许碰」的东西：
 * 内容上的审查由模型自己负责，这里只决定要不要先问用户。
 */
enum class ToolRisk {
    /** 不改任何东西。 */
    READ,

    /** 改了很容易改回来。 */
    SAFE,

    /** 影响面大：批量删除、清空、密钥密码、权限、Root 和隐藏相关设置、把数据发出去。 */
    RISKY
}

enum class Verdict { ALLOW, ASK, DENY }

/** 权限判定。纯函数，规则都在这里，界面和模型都不参与。 */
object AgentPermission {

    /** 一次删除超过这个数量就算批量。 */
    const val BULK_DELETE = 5

    private val READ = setOf(
        "get_status", "web_search", "fetch_page", "geocode", "reverse_geocode", "plan_route",
        "list_saved_locations", "list_saved_routes", "list_wifi", "read_diagnostics",
        "list_settings", "ask_user", "open_page", "bug_report", "read_source",
    )

    private val SAFE = setOf(
        "set_location", "start_route", "pause_resume_route", "stop_mock", "save_location", "set_joystick",
        "set_cells_enabled", "start_wifi_mock", "stop_wifi_mock", "rename_location", "rename_route",
        "remember", "forget", "undo",
    )

    /** 只有 Agent 模式才有的工具；外部工具也是。 */
    val AGENT_ONLY = setOf("external_tools", "bug_report", "read_source", "app_crash_log")

    /** 动作名的归一化。判定和执行必须用同一个，否则大小写不同就能绕过判定。 */
    fun action(args: JSONObject): String = args.optString("action").trim().lowercase(Locale.ROOT)

    fun categories(args: JSONObject): Set<String> = strings(args, "categories").map { it.lowercase(Locale.ROOT) }.toSet()

    fun strings(args: JSONObject, key: String): List<String> {
        val arr = args.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).map { arr.optString(it).trim() }.filter { it.isNotEmpty() }
    }

    fun settingKey(args: JSONObject): String = args.optString("key").trim()

    /** 没登记过的工具或动作一律按有风险处理。 */
    fun riskOf(name: String, args: JSONObject): ToolRisk = when (name) {
        in READ -> ToolRisk.READ
        in SAFE -> ToolRisk.SAFE
        "change_setting" -> AiSettings.find(settingKey(args))?.risk ?: ToolRisk.RISKY
        "manage_saved" -> when (action(args)) {
            "pin", "unpin", "rename" -> ToolRisk.SAFE
            "delete" -> if ((args.optJSONArray("ids")?.length() ?: 0) > BULK_DELETE) ToolRisk.RISKY else ToolRisk.SAFE
            else -> ToolRisk.RISKY
        }
        "trash" -> when (action(args)) {
            "list" -> ToolRisk.READ
            "restore" -> ToolRisk.SAFE
            else -> ToolRisk.RISKY
        }
        "campus_run" -> when (action(args)) {
            "get" -> ToolRisk.READ
            "set", "start" -> ToolRisk.SAFE
            else -> ToolRisk.RISKY
        }
        "environment" -> when (action(args)) {
            "list" -> ToolRisk.READ
            "capture", "apply", "clear" -> ToolRisk.SAFE
            else -> ToolRisk.RISKY
        }
        "target_apps" -> when (action(args)) {
            "list", "search" -> ToolRisk.READ
            "add", "remove", "clear" -> ToolRisk.SAFE
            else -> ToolRisk.RISKY
        }
        "app_crash_log" -> if (action(args) == "start") ToolRisk.SAFE else ToolRisk.RISKY // 读到的内容会发给 AI 服务商
        "external_tools" -> if (action(args) == "list") ToolRisk.READ else ToolRisk.RISKY
        "device_model" -> when (action(args)) {
            "list" -> ToolRisk.READ
            "set", "clear" -> ToolRisk.SAFE
            else -> ToolRisk.RISKY // add_apps 会改 LSPosed 作用域
        }
        "cloud_sync" -> if (action(args) == "status") ToolRisk.READ else ToolRisk.RISKY
        else -> ToolRisk.RISKY
    }

    /** 「本次对话都允许」记的键：同一个工具的不同动作、不同设置项分开算。 */
    fun grantKey(name: String, args: JSONObject): String = when {
        name == "change_setting" -> "$name:${settingKey(args)}"
        args.has("action") -> "$name:${action(args)}"
        else -> name
    }

    /** 「只看不动」最先判断，之前点过的「都允许」不能越过它。 */
    fun decide(mode: PermissionMode, risk: ToolRisk, granted: Boolean): Verdict = when {
        risk == ToolRisk.READ -> Verdict.ALLOW
        mode == PermissionMode.READ_ONLY -> Verdict.DENY
        mode == PermissionMode.FULL || granted -> Verdict.ALLOW
        risk == ToolRisk.SAFE && mode == PermissionMode.AUTO -> Verdict.ALLOW
        else -> Verdict.ASK
    }
}

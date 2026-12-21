package com.loclab.freelocation.ai

/**
 * 聊天输入框里的「/」常用指令。每个指令带一段专用提示词，发给模型时拼在用户原话前面，
 * 让模型只做这一件事、按固定格式短答；气泡里仍显示用户原话。
 */
data class ChatCommand(
    /** 主名，比如「定位」，输入 /定位 触发。 */
    val key: String,
    /** 别名（中文简称、英文、拼音首字母），不区分大小写。 */
    val aliases: List<String>,
    val icon: String,
    /** 指令列表里的一句话说明。 */
    val title: String,
    /** 参数示例，显示在说明后面；空串表示不需要参数。 */
    val example: String,
    /** 需要联网搜索才能完成。 */
    val needsWeb: Boolean = false,
    val prompt: String,
) {
    val needsArg: Boolean get() = example.isNotEmpty()
    val names: List<String> get() = listOf(key) + aliases
}

data class ParsedCommand(val command: ChatCommand, val arg: String)

object ChatCommands {

    private const val COORD_RULE = "geocode 返回的坐标已是 WGS-84，传 coord_system=wgs84；坐标只能来自 geocode 或用户给的数字，严禁估算。"

    val all: List<ChatCommand> = listOf(
        ChatCommand(
            key = "定位", aliases = listOf("位置", "loc", "dw"), icon = "📍",
            title = "把模拟位置设到某地", example = "上海 人民广场",
            prompt = """
任务：把模拟位置设到用户说的地点。
- 用户给的是数字坐标：直接 set_location。没说来源按 wgs84，高德/腾讯坐标用 gcj02，百度用 bd09。
- 是地名：先 geocode（带上城市更准），从候选里挑最匹配的主体 POI（避开同名公交站、分店），再 set_location，name 用简短地名。
- geocode 找不到或 precise=false：有 web_search 就查一次「城市 区县 名称 地址」拿到门牌后 geocode(query=门牌地址, name=名称)；返回 precision=address_interpolated 说明是插值估算会偏，不能直接设置；仍不准就不要设置，直说没查到，请用户补充城市/区县或在地图上选点。
- $COORD_RULE
回复 1–2 行：已定位到「名称」（地址），坐标 纬度, 经度（5 位小数）。不写其他内容。
""".trim(),
        ),
        ChatCommand(
            key = "路线", aliases = listOf("规划", "导航", "route", "lx"), icon = "🗺",
            title = "按真实路网规划路线（只规划不启动）", example = "西湖 到 千岛湖 骑行 19h 到",
            prompt = """
任务：规划路线，只规划不启动。
- 从输入里分出起点、终点、途经点、交通方式、用时或到达时间。没给起点就先 get_status 用当前模拟位置；也没有就问一句起点。
- 每个地点先 geocode，再调用一次 plan_route，points 按顺序排，name 写成「起点 → 终点」。
- mode 必填：步行/跑步 walk，骑行 bike，开车 drive，坐飞机 fly（points 用机场）。没说交通方式时，直线距离 5 km 内用 walk，否则 drive，并在回复里说一句可以改。
- 「19h/19 小时」是 duration_hours=19；「19 点到/晚上 7 点到」是 arrive_at="19:00"；有歧义按用时理解并说明。
- 不要调用 start_route。plan_route 返回 is_straight_fallback=true 时如实说路网超时回退成了直线。
- $COORD_RULE
回复 1–2 行：路网距离、速度、预计用时和到达时间，然后请用户点路线卡片上的「确认启动」。超过 2 小时加一句保持手机不休眠。
""".trim(),
        ),
        ChatCommand(
            key = "搜索", aliases = listOf("联网", "查", "search", "ss"), icon = "🌐",
            title = "联网查准某地的地址和坐标（不改定位）", example = "西湖 游客中心", needsWeb = true,
            prompt = """
任务：联网查出这个地点的准确位置，只查不设置。
- web_search 用关键词式中文查询：「城市 区县 名称 地址」；结果不对换别名或加「入口」重搜，最多 3 次。
- 摘要里没有门牌地址时才 fetch_page(url, find="地址")，最多读 1 个网页。
- 拿到地址后 geocode(query=门牌地址, name=名称) 得到坐标；precision=address_interpolated 时注明「门牌插值，可能有偏差」。不要调用 set_location、plan_route、start_route。
- $COORD_RULE
回复 2–4 行：名称、详细地址、坐标、来源站点；电话、门票、营业时间、子景区一律不列。最后问一句要不要定位过去。查不到就直说，不要编。
""".trim(),
        ),
        ChatCommand(
            key = "散步", aliases = listOf("步行", "溜达", "逛逛", "walk", "sb"), icon = "🚶",
            title = "步行：A 到 B，或在某地附近走一圈", example = "佘山 1 小时",
            prompt = """
任务：规划步行路线，只规划不启动，mode=walk。
- 输入里有「A 到 B」：A、B 逐个 geocode，plan_route(points=[A,B])。没给起点就 get_status 用当前模拟位置。
- 只有一个地点（或没给地点就 get_status 用当前位置）：选 3–5 个周边真实的路口、公园、商圈作途经点（不确定周边有什么就 web_search 一次），逐个 geocode，points 首尾都是起点，组成自然环线。
- 给了时长就带 duration_hours，给了到达时间就带 arrive_at。不要调用 start_route。
- $COORD_RULE
回复 1–2 行：经过哪几处、距离、预计用时，返回了 elevation 就加一句爬升/下降多少米，请用户点「确认启动」。
""".trim(),
        ),
        ChatCommand(
            key = "骑行", aliases = listOf("骑车", "单车", "bike", "qx"), icon = "🚴",
            title = "骑行：按骑行道规划，带真实地形起伏", example = "西湖 到 千岛湖 19h",
            prompt = """
任务：规划骑行路线，只规划不启动，mode=bike。
- 输入里有「A 到 B」（可带途经点）：逐个 geocode，plan_route 的 points 按顺序排，name 写「A → B」。没给起点就 get_status 用当前模拟位置；也没有就问一句。
- 只有一个地点：在附近选 3–5 个真实途经点组成环线，首尾都是起点。
- 「19h/19 小时」是 duration_hours=19；「19 点到」是 arrive_at="19:00"；没说就不传，按 15 km/h。不要调用 start_route。
- $COORD_RULE
回复 1–2 行：路网距离、速度、用时和到达时间，返回了 elevation 就写「累计爬升 X m / 下降 Y m，最高 Z m」，请用户点「确认启动」。超过 2 小时提醒保持手机不休眠。
""".trim(),
        ),
        ChatCommand(
            key = "开车", aliases = listOf("驾车", "自驾", "drive", "car", "kc"), icon = "🚗",
            title = "开车：按机动车道规划，带真实海拔", example = "上海虹桥站 到 外滩 下午3点到",
            prompt = """
任务：规划驾车路线，只规划不启动，mode=drive。
- 起点、终点、途经点逐个 geocode，plan_route 的 points 按顺序排，name 写「A → B」。没给起点就 get_status 用当前模拟位置；也没有就问一句。
- 给了用时传 duration_hours，给了到达时间传 arrive_at，给了车速传 speed_kmh；都没给按 50 km/h。不要调用 start_route。
- $COORD_RULE
回复 1–2 行：路网距离、速度、用时和到达时间，返回了 elevation 就加一句海拔从多少到多少米，请用户点「确认启动」。超过 2 小时提醒保持手机不休眠。
""".trim(),
        ),
        ChatCommand(
            key = "飞行", aliases = listOf("飞机", "航班", "坐飞机", "fly", "plane", "fx"), icon = "✈️",
            title = "飞行：机场到机场，模拟起飞爬升、巡航、下降落地", example = "上海虹桥机场 到 北京首都机场",
            prompt = """
任务：规划一段飞行，只规划不启动，mode=fly。
- 出发地和目的地是城市时，换成该城市的主要民用机场（如 上海→上海虹桥国际机场），geocode 机场全名；有经停就按顺序加在中间。没给出发地就 get_status 用当前模拟位置附近的机场。
- plan_route(mode=fly, points=[出发机场, 目的机场], name=「出发机场 → 目的机场」)。航线、起降高度和速度由工具自动生成，不要自己编航路点。
- 用户给了航班时长或到达时间就带 duration_hours / arrive_at；说了巡航高度就带 cruise_altitude_m。不要调用 start_route。
- $COORD_RULE
回复 1–2 行：航程、巡航高度、平均速度、用时和到达时间，请用户点「确认启动」。提醒一句飞行途中保持手机不休眠。
""".trim(),
        ),
        ChatCommand(
            key = "状态", aliases = listOf("status", "zt"), icon = "📡",
            title = "现在在不在模拟、在哪", example = "",
            prompt = """
任务：只调用 get_status，不调用任何会改变状态的工具。
回复 1–3 行：是否在模拟；当前位置（有坐标就写坐标，能识别就写地名）；路线进度；WiFi/基站模拟开没开。没在模拟就一句话说清楚。
""".trim(),
        ),
        ChatCommand(
            key = "停止", aliases = listOf("停", "stop", "tz"), icon = "⏹",
            title = "停止定位和路线模拟", example = "",
            prompt = """
任务：调用 stop_mock 停止定位和路线模拟；用户还提到 WiFi 时再调用 stop_wifi_mock。不调用其他工具。
回复 1 行：已停止什么。失败就说原因。
""".trim(),
        ),
        ChatCommand(
            key = "收藏", aliases = listOf("保存", "save", "sc"), icon = "💾",
            title = "把当前位置或某地存进收藏", example = "公司",
            prompt = """
任务：保存一个位置到收藏，不开始模拟。
- 用户只给了名字（或什么都没给）：get_status 取当前模拟位置，用这个名字 save_location；没有正在模拟的位置就问一句存哪里。
- 用户给了地点：先 geocode，再 save_location，name 用用户给的名字或简短地名。
- $COORD_RULE
回复 1 行：已收藏「名称」+ 坐标。
""".trim(),
        ),
        ChatCommand(
            key = "诊断", aliases = listOf("排查", "diag", "zd"), icon = "🩺",
            title = "定位不生效 / 被检测时排查原因", example = "",
            prompt = """
任务：排查模拟定位为什么不生效或被检测。
- 调用 get_status 和 read_diagnostics，结合用户的描述（提到了哪个 App）找出最可能的 1–2 个原因。
- 不要改任何设置，不要贴原始日志。
回复不超过 5 行：原因一句话，然后按步骤写用户要做的操作。看不出原因就说需要用户补充哪个 App、什么现象。
""".trim(),
        ),
    )

    /** 输入框里的指令前缀；中文输入法常把「/」打成「／」或「、」。 */
    private val slashes = charArrayOf('/', '／', '、')

    fun isCommandStart(text: String): Boolean = text.isNotEmpty() && text[0] in slashes

    /**
     * 解析一条以「/」开头的消息。名字后面可以有空格，也可以直接接参数（「/定位上海」）。
     * 英文别名要求后面不是字母，免得 /location 被当成 /loc。认不出的返回 null，按普通消息发。
     */
    fun parse(text: String): ParsedCommand? {
        val t = text.trim()
        if (!isCommandStart(t)) return null
        val body = t.substring(1)
        var best: Pair<ChatCommand, String>? = null
        for (cmd in all) for (name in cmd.names) {
            if (!body.startsWith(name, ignoreCase = true)) continue
            val next = body.getOrNull(name.length)
            if (name[0].isAsciiLetter() && next != null && next.isAsciiLetter()) continue
            if (best == null || name.length > best.second.length) best = cmd to name
        }
        val (cmd, name) = best ?: return null
        return ParsedCommand(cmd, body.substring(name.length).trim())
    }

    /**
     * 输入框联想：文本是「/」加上还没打完的名字（没有空格）时，返回名字以它开头的指令；
     * 只有「/」时返回全部。已经在输参数或不是指令就返回空。
     */
    fun suggest(text: String): List<ChatCommand> {
        if (!isCommandStart(text)) return emptyList()
        val typed = text.substring(1)
        if (typed.any { it.isWhitespace() }) return emptyList()
        if (typed.isEmpty()) return all
        return all.filter { cmd -> cmd.names.any { it.startsWith(typed, ignoreCase = true) } }
    }

    /** 发给模型的内容：指令说明 + 用户原话里的参数。 */
    fun expand(p: ParsedCommand): String = buildString {
        append("【/").append(p.command.key).append(" 指令】只按下面的要求做这一件事。\n")
        append(p.command.prompt)
        append("\n\n用户输入：")
        if (p.arg.isNotBlank()) append(p.arg)
        else if (p.command.needsArg) append("（没有给出，先问用户一句要").append(p.command.title).append("的具体内容）")
        else append("（无）")
    }

    /** 「/帮助」或只发一个「/」时在本地显示的指令清单。 */
    fun helpText(): String = buildString {
        append("常用指令（输入 / 会弹出列表，名字后面直接写内容）：\n")
        for (c in all) {
            append("- ").append(c.icon).append(" **/").append(c.key).append("**  ").append(c.title)
            if (c.example.isNotEmpty()) append("，如 /").append(c.key).append(' ').append(c.example)
            append('\n')
        }
        append("不带 / 也可以，直接用大白话说。")
    }

    fun isHelp(text: String): Boolean {
        val t = text.trim()
        if (!isCommandStart(t)) return false
        val body = t.substring(1).trim().lowercase()
        return body.isEmpty() || body == "帮助" || body == "help" || body == "?" || body == "？"
    }

    private fun Char.isAsciiLetter() = this in 'a'..'z' || this in 'A'..'Z'
}

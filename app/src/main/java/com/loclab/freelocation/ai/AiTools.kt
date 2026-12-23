package com.loclab.freelocation.ai

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.loclab.freelocation.LocLabApp
import com.loclab.freelocation.data.model.MockLocationItem
import com.loclab.freelocation.data.model.MockRouteItem
import com.loclab.freelocation.data.model.MockWifiItem
import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.data.model.RunMode
import com.loclab.freelocation.engine.EngineResult
import com.loclab.freelocation.engine.NoRootMockEngine
import com.loclab.freelocation.engine.RootShell
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.CoordSystem
import com.loclab.freelocation.util.CoordTransform
import com.loclab.freelocation.util.BugReport
import com.loclab.freelocation.util.DiagnosticLogger
import com.loclab.freelocation.util.ElevationHelper
import com.loclab.freelocation.util.FlightProfile
import com.loclab.freelocation.util.GeoMath
import com.loclab.freelocation.util.GeocoderService
import com.loclab.freelocation.util.OsrmRouteHelper
import com.loclab.freelocation.xposed.LocLabXposedStatus
import kotlinx.coroutines.withContext
import kotlin.random.Random
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs

/** 需要聊天页配合的地方，由 Activity 实现。 */
interface AiChatHost {
    /** 弹系统授权框，等用户选完。 */
    suspend fun requestPermissions(permissions: List<String>)

    /** 打开 [AiAppTools.PAGES] 里的页面；成功返回 null，否则返回原因。 */
    suspend fun openPage(page: String): String?

    /** 换了皮肤或 AI 配置，正在显示的聊天页要跟着更新。 */
    fun onAppearanceChanged()
}

/** 工具执行时能用到的外部能力，由 [AiChatSession] 实现。 */
interface AiToolHost : AiChatHost {
    /** 问用户一个问题，挂起到用户回答为止。 */
    suspend fun askUser(question: String, options: List<String>): String

    /** 撤销这个对话里最近一次可以撤销的操作，返回还原了什么；没有可撤销的返回 null。 */
    suspend fun undoLast(): String?
}

/**
 * 给模型的工具清单 + 执行器。每个工具返回一段 JSON 字符串作为 tool message 回给模型。
 * 坐标对外一律 WGS-84；模型拿到高德/腾讯坐标时用 coord_system=gcj02，百度坐标用 bd09。
 */
class AiTools(
    private val context: Context,
    private val host: AiToolHost,
    private val webSearchEnabled: Boolean = true
) {

    private val app get() = LocLabApp.from(context)
    private val appTools = AiAppTools(context, host, ::preflight)

    /** 取走刚成功的那一步的撤销办法。 */
    fun takeUndo(): UndoStep? = appTools.undo.also { appTools.undo = null }

    /** 取走刚写进设置的密钥，好从聊天记录里抹掉。 */
    fun takeSecrets(): List<String> = appTools.secrets.toList().also { appTools.secrets.clear() }

    /** 动手前给用户看的标题和细节。 */
    suspend fun describe(name: String, args: JSONObject): Pair<String, String> =
        runCatching { appTools.describe(name, args) }.getOrNull() ?: (AiChatSession.toolLabel(name, args) to "")

    /** 登记给 Koog 的工具。引擎和服务按 UI 线程的用法调用；耗时部分在工具内部自己切 io。 */
    fun koogTools(): List<JsonTool> = schemas().let { all ->
        (0 until all.length()).map { i ->
            val d = SchemaDescriptor.fromOpenAi(all.getJSONObject(i))
            JsonTool(d) { args -> withContext(AppDispatchers.main) { execute(d.name, args) } }
        }
    }

    fun schemas(): JSONArray = JSONArray().apply {
        put(fn("get_status", "读取当前模拟状态：是否在模拟定位/路线/WiFi、当前坐标、路线进度、运行模式、摇杆和基站开关。", obj()))
        if (webSearchEnabled) {
            put(fn("web_search",
                "联网搜索公开网页（结果已按相关度去重重排）。用于在 geocode 不准时查小区/店铺/景点（含入口、游客中心）的真实所在区和街道门牌，" +
                    "或规划路线时查真实途经道路、封路施工。返回标题、摘要、站点、日期，" +
                    "以及从结果里抽出的中文门牌地址 addresses。摘要不够时再用 fetch_page 读原网页。" +
                    "注意：网页上的经纬度不可靠，坐标一律用 geocode 得到。",
                obj(req("query"),
                    "query" to str("搜索词。中文地点要带城市和区县，写成搜索引擎习惯的关键词而不是整句问题，例如 \"杭州市西湖区 示例花园小区 地址\"、\"西湖 游客中心 地址\"。没搜到就换说法（加/减区县、换别名、去掉修饰词）再搜，最多 3 次"),
                    "limit" to int("返回条数，默认 6，最多 8"),
                    "with_content" to bool("是否附带网页正文片段（更长，更耗 token），默认 false。摘要里没有门牌地址时设 true"))))
            put(fn("fetch_page",
                "读取一个网页的正文（通常是 web_search 结果里的 url）。给 find 时只返回含这些关键词的前后片段，省 token。" +
                    "用于搜索摘要里没有门牌地址时核实具体地址。只能读公网 http/https 网页。",
                obj(req("url"),
                    "url" to str("网页地址，http 或 https"),
                    "find" to str("可选，要找的关键词，空格分隔，例如 \"地址 路 号\""))))
        }
        put(fn("geocode", "把地名或地址解析成 WGS-84 坐标。用户说地名时先调用它。" +
                "注意：纯门牌号（某路16号）的坐标多是沿路插值估算，常偏几百米到几公里；目标是小区/店铺时 query 写「城市 区县 名称」，或「门牌地址+名称」，并用 name 传名称。",
            obj(req("query"),
                "query" to str("地名或地址，例如 \"上海外滩\"、\"杭州市西湖区 示例花园小区\"、\"Eiffel Tower\""),
                "name" to str("可选，要找的地点名称（小区/店铺/景点），query 是门牌地址时必须传，用来核对门牌坐标有没有偏"))))
        put(fn("reverse_geocode", "把坐标解析成地址。",
            obj(req("lat", "lng"), "lat" to num("纬度"), "lng" to num("经度"), "coord_system" to coordSys())))
        put(fn("set_location", "开始模拟一个固定位置（会替换当前正在模拟的位置或路线），并记入历史。可以给坐标，也可以给已保存位置的 location_id。",
            obj(
                req(),
                "lat" to num("纬度"),
                "lng" to num("经度"),
                "coord_system" to coordSys(),
                "name" to str("位置名称，可选"),
                "location_id" to int("已保存位置的 id（来自 list_saved_locations），给了就忽略 lat/lng")
            )))
        put(fn("plan_route", "只规划不启动：按交通方式在真实路网上算路线，返回路网距离、路由服务估计用时；给 duration_hours 或 arrive_at 时返回需要的速度和预计到达时间。用户问“多远/要多久/几点到”或要按时长到达时先调用它。",
            obj(
                req("points"),
                "points" to JSONObject().apply {
                    put("type", "array")
                    put("description", "按顺序的路线点")
                    put("items", obj(req("lat", "lng"), "lat" to num("纬度"), "lng" to num("经度")))
                },
                "coord_system" to coordSys(),
                "mode" to modeSchema(),
                "name" to str("路线名称，可选，比如“西湖 → 千岛湖”"),
                "speed_kmh" to num("按这个速度估算用时，可选"),
                "duration_hours" to num("希望全程用时（小时），可选"),
                "arrive_at" to str("希望到达的时间，HH:mm（今天，已过则明天）或 yyyy-MM-dd HH:mm，可选"),
                "alternative_index" to int("备选路线序号：0=默认推荐，1或2=尝试另一条真实道路路线，可选"),
                "cruise_altitude_m" to num("仅 mode=fly：巡航高度（米），默认按航程自动取 4500–10700")
            )))
        put(fn("start_route", "沿路线移动模拟。优先给 plan_id（来自 plan_route，沿用规划好的路网和参数）；否则给 points（至少 2 个点，按顺序）或已保存路线的 route_id。给 duration_hours 或 arrive_at 时自动算速度，让模拟按时到达。",
            obj(
                req(),
                "plan_id" to str("plan_route 返回的 plan_id。给了就用那次规划的路线，其他参数只用来覆盖"),
                "points" to JSONObject().apply {
                    put("type", "array")
                    put("description", "按顺序的路线点")
                    put("items", obj(req("lat", "lng"), "lat" to num("纬度"), "lng" to num("经度")))
                },
                "coord_system" to coordSys(),
                "name" to str("路线名称，可选"),
                "mode" to modeSchema(),
                "speed_kmh" to num("移动速度 km/h。步行约 5，骑行约 15，开车约 40-60，飞行巡航约 850。默认按 mode 取典型速度，没有 mode 取设置里的速度"),
                "duration_hours" to num("全程用时（小时）。给了就按它算速度，覆盖 speed_kmh"),
                "arrive_at" to str("到达时间，HH:mm（今天，已过则明天）或 yyyy-MM-dd HH:mm。给了就按它算速度，覆盖 speed_kmh"),
                "repeat" to bool("到终点后是否循环，默认 false"),
                "snap_to_roads" to bool("是否用 OSRM 吸附到真实道路（需要联网），默认 true"),
                "cruise_altitude_m" to num("仅 mode=fly：巡航高度（米），默认按航程自动取"),
                "route_id" to int("已保存路线的 id（来自 list_saved_routes）")
            )))
        put(fn("pause_resume_route", "暂停或继续当前路线模拟（切换）。", obj()))
        put(fn("stop_mock", "停止定位和路线模拟。", obj()))
        put(fn("list_saved_locations", "列出已保存/历史位置。",
            obj(req(), "query" to str("按名称过滤，可选"), "limit" to int("最多返回条数，默认 20"))))
        put(fn("list_saved_routes", "列出已保存路线。",
            obj(req(), "query" to str("按名称过滤，可选"), "limit" to int("最多返回条数，默认 20"))))
        put(fn("save_location", "把一个位置保存到列表，不开始模拟。",
            obj(req("lat", "lng", "name"), "lat" to num("纬度"), "lng" to num("经度"), "coord_system" to coordSys(), "name" to str("名称"))))
        put(fn("set_joystick", "打开或关闭悬浮摇杆。",
            obj(req("enabled"), "enabled" to bool("true 打开"))))
        put(fn("set_cells_enabled", "打开或关闭基站模拟。",
            obj(req("enabled"), "enabled" to bool("true 打开"))))
        put(fn("list_wifi", "列出已保存的 WiFi 配置。", obj()))
        put(fn("start_wifi_mock", "开始模拟 WiFi。给 wifi_id，或给 ssid（bssid 可选）。",
            obj(req(), "wifi_id" to int("已保存 WiFi 的 id"), "ssid" to str("WiFi 名称"), "bssid" to str("MAC，形如 aa:bb:cc:dd:ee:ff"))))
        put(fn("stop_wifi_mock", "停止 WiFi 模拟。", obj()))
        put(fn("rename_location", "给已保存位置改名。",
            obj(req("location_id", "name"), "location_id" to int("位置 id（来自 list_saved_locations）"), "name" to str("新名称"))))
        put(fn("rename_route", "给已保存路线改名。",
            obj(req("route_id", "name"), "route_id" to int("路线 id（来自 list_saved_routes）"), "name" to str("新名称"))))
        put(fn("read_diagnostics", "读取 App 诊断日志的最后若干行，用来解释模拟失败的原因。日志里可能有坐标，只在用户问为什么失败/不生效时调用。",
            obj(req(), "lines" to int("读取最后多少行，默认 80，最多 300"))))
        AiAppTools.schemas().forEach { put(it) }
    }

    /** 执行一次工具调用；任何异常都转成 {"ok":false,"error":...}，让模型自己处理。 */
    suspend fun execute(name: String, argumentsJson: String): String {
        val args = runCatching { JSONObject(argumentsJson) }.getOrElse {
            return err("arguments 不是合法 JSON: ${it.message}")
        }
        appTools.undo = null
        return try {
            val restore = undoFor(name, args)
            val result = run(name, args)
            if (restore != null && JSONObject(result).optBoolean("ok")) appTools.undo = restore(JSONObject(result))
            result
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            err(e.message ?: e.javaClass.simpleName)
        }
    }

    /** 执行前记下现状，执行成功后变成撤销办法。返回 null 表示这个工具没有（或自己留了）撤销办法。 */
    private suspend fun undoFor(name: String, args: JSONObject): ((JSONObject) -> UndoStep?)? {
        val snap = app.controller.snapshot.value
        val oldPlace = if (snap.isMockingLocation && !snap.isMockingRoute) snap.currentLocation else null
        suspend fun goBack(place: MockLocationItem) {
            val r = app.controller.startSingleAndAwait(place)
            if (r is EngineResult.Error) throw IllegalStateException(r.message)
        }
        return when (name) {
            // 原来在跑路线的话，断点接不回去，就不给撤销
            "set_location", "start_route" -> when {
                oldPlace != null -> { _ -> UndoStep("回到「${oldPlace.name}」") { goBack(oldPlace) } }
                !snap.isAnyMocking -> { _ -> UndoStep("停止模拟") { app.controller.stopMock() } }
                else -> null
            }
            "stop_mock", "cleanup_environment" -> oldPlace?.let { p -> { _ -> UndoStep("重新模拟「${p.name}」") { goBack(p) } } }
            "set_joystick" -> { _ -> UndoStep("摇杆恢复原样") { app.controller.setJoystickActive(snap.joystickActive) } }
            "set_cells_enabled" -> { _ -> UndoStep("基站模拟恢复原样") { app.controller.setCellsEnabled(snap.cellsMockEnabled) } }
            "start_wifi_mock" -> if (snap.isMockingWifi) null else { _ -> UndoStep("停止模拟 WiFi") { app.controller.stopWifiMock() } }
            "save_location" -> { o -> UndoStep("取消收藏") { app.repo.deleteLocation(o.getLong("location_id")) } }
            "rename_location" -> app.repo.location(args.optLong("location_id"))?.let { old ->
                { _ -> UndoStep("名字改回「${old.name}」") { app.repo.updateLocation(old) } }
            }
            "rename_route" -> app.repo.route(args.optLong("route_id"))?.let { old ->
                { _ -> UndoStep("名字改回「${old.name}」") { app.repo.updateRoute(old) } }
            }
            else -> null
        }
    }

    private suspend fun run(name: String, args: JSONObject): String =
            when (name) {
                "get_status" -> getStatus()
                "web_search" -> webSearch(args)
                "fetch_page" -> fetchPage(args)
                "geocode" -> geocode(args)
                "reverse_geocode" -> reverseGeocode(args)
                "set_location" -> setLocation(args)
                "start_route" -> startRoute(args)
                "pause_resume_route" -> pauseResume()
                "stop_mock" -> { app.controller.stopMock(); ok() }
                "list_saved_locations" -> listLocations(args)
                "list_saved_routes" -> listRoutes(args)
                "save_location" -> saveLocation(args)
                "set_joystick" -> setJoystick(args)
                "set_cells_enabled" -> {
                    app.controller.setCellsEnabled(args.getBoolean("enabled")); ok()
                }
                "list_wifi" -> listWifi()
                "start_wifi_mock" -> startWifi(args)
                "stop_wifi_mock" -> { app.controller.stopWifiMock(); ok() }
                "plan_route" -> planRoute(args)
                "rename_location" -> renameLocation(args)
                "rename_route" -> renameRoute(args)
                "read_diagnostics" -> readDiagnostics(args)
                "undo" -> host.undoLast()?.let { JSONObject().put("ok", true).put("restored", it).toString() } ?: err("没有可以撤销的操作")
                else -> appTools.execute(name, args) ?: err("未知工具: $name")
            }

    // ---------------- 各工具实现 ----------------

    private fun getStatus(): String {
        val s = app.controller.snapshot.value
        return JSONObject().apply {
            put("ok", true)
            put("run_mode", app.prefs.runMode?.prefValue ?: "unset")
            put("mocking_location", s.isMockingLocation)
            put("mocking_route", s.isMockingRoute)
            put("route_paused", s.isRoutePaused)
            put("mocking_wifi", s.isMockingWifi)
            s.currentLocation?.let { put("current", locJson(it)) }
            if (s.isMockingRoute) {
                put("route_name", s.activeRouteName ?: "")
                put("route_progress_pct", (s.routeProgress * 100).toInt())
                put("route_total_m", s.routeTotalMeters.toInt())
                put("route_speed_kmh", round1(s.routeSpeedMps * 3.6))
            }
            put("joystick", s.joystickActive)
            put("cells_mock", s.cellsMockEnabled)
            val delivery = app.controller.deliveryModeSummary()
            put("delivery_mode", delivery)
            if (delivery == "pure_lsp") {
                put("hooked_apps", JSONArray(app.controller.pureLspHookedApps().toList()))
            }
            put("root_status", s.rootStatusSummary)
            s.lastError?.let { put("last_error", it) }
        }.toString()
    }

    private fun deepSeekSearchKey(): String? = AiConfig(context).apiKeyOf("deepseek").ifBlank { null }

    private suspend fun webSearch(args: JSONObject): String {
        if (!webSearchEnabled) return err("用户未开启 AI 联网搜索")
        val q = args.getString("query").trim()
        if (q.isEmpty()) return err("query 不能为空")
        val limit = args.optInt("limit", 6).coerceIn(1, 8)
        val withContent = args.optBoolean("with_content", false)
        val resp = WebSearchHelper.search(q, limit, deepSeekSearchKey(), withContent)
        if (resp.results.isEmpty()) {
            return JSONObject().apply {
                put("ok", false)
                put("error", "未搜到相关网页结果: $q")
                resp.notice?.let { put("notice", it) }
                put("hint", "换个说法再搜：补充或去掉城市/区县、换常用别名、拆成更短的关键词；仍然没有就如实告诉用户")
            }.toString()
        }
        val allAddresses = LinkedHashSet<String>()
        return JSONObject().apply {
            put("ok", true)
            put("query", q)
            put("engines", JSONArray(resp.engines))
            if (resp.cached) put("cached", true)
            resp.notice?.let { put("notice", it) }
            put("results", JSONArray().apply {
                resp.results.forEachIndexed { i, r ->
                    val addrs = WebSearchHelper.extractAddresses("${r.title} ${r.snippet} ${r.content}", max = 3)
                    allAddresses += addrs
                    put(JSONObject().apply {
                        put("n", i + 1)
                        put("title", r.title)
                        put("site", r.site)
                        if (r.date.isNotBlank()) put("date", r.date)
                        put("snippet", r.snippet)
                        if (r.content.isNotBlank()) put("content", r.content)
                        if (addrs.isNotEmpty()) put("addresses", JSONArray(addrs))
                        put("url", r.url)
                    })
                }
            })
            if (allAddresses.isNotEmpty()) put("addresses_found", JSONArray(allAddresses.take(6)))
            GeocodeAnchor.rememberSearch(q, allAddresses)
            put("hint", "多条结果相互印证再下结论；摘要信息不全时用 fetch_page(url, find) 读原文；回答时注明来源站点；坐标必须用 geocode 取得。" +
                "拿门牌去 geocode 时带上名称：geocode(query=\"城市 区县 名称\", name=\"名称\")，纯门牌坐标常有插值偏差")
        }.toString()
    }

    private suspend fun fetchPage(args: JSONObject): String {
        if (!webSearchEnabled) return err("用户未开启 AI 联网搜索")
        val url = args.getString("url").trim()
        val find = args.optString("find").trim().ifBlank { null }
        val dsKey = deepSeekSearchKey()
        val page = withContext(AppDispatchers.io) { WebSearchHelper.fetchPage(url, find, dsKey) }
        val addrs = WebSearchHelper.extractAddresses(page.text, max = 5)
        GeocodeAnchor.lastSearchSubject?.let { GeocodeAnchor.rememberAddresses(it, addrs) }
        return JSONObject().apply {
            put("ok", true)
            put("url", page.url)
            put("title", page.title)
            put("source", page.source)
            if (find != null) {
                put("find", find)
                put("matched", page.matched)
                if (!page.matched) put("note", "页面里没找到这些关键词，下面是页面开头部分")
            }
            put("text", page.text)
            put("truncated", page.truncated)
            if (addrs.isNotEmpty()) put("addresses", JSONArray(addrs))
        }.toString()
    }

    private fun hasCjk(s: String): Boolean = s.any { it.code in 0x4E00..0x9FFF }

    private suspend fun geocode(args: JSONObject): String {
        val q = args.getString("query").trim()
        val nameArg = args.optString("name").trim()
        val addressOnly = GeocodeAnchor.isHouseNumberAddress(q)
        var candidates = GeocoderService.forwardGeocodeCandidates(context, q, limit = 5)
        var refinedViaWeb: String? = null
        // 坐标是不是只按门牌沿路插值出来的（常偏几百米到几公里）
        var interpolated = false
        var anchorNote: String? = null
        var anchorWarning: String? = null

        if (!addressOnly && webSearchEnabled && hasCjk(q) && (candidates.isEmpty() || !candidates.first().precise)) {
            val dsKey = deepSeekSearchKey()
            val webHits = WebSearchHelper.search("$q 地址", 6, dsKey, withContent = true).results
            val regionPrefix = GeocoderService.extractChineseRegionPrefix(q)
            val poiName = GeocodeAnchor.subjectOf(q)
            for (streetAddr in extractStreetAddresses(webHits).take(3)) {
                val addrQuery = if (regionPrefix != null && !streetAddr.contains(regionPrefix.take(2))) {
                    "$regionPrefix$streetAddr"
                } else {
                    streetAddr
                }
                // 先用「门牌+名称」查名称本身，纯门牌只是兜底（插值坐标会偏）
                if (poiName != null) {
                    val combinedQuery = "$addrQuery$poiName"
                    val combined = GeocoderService.forwardGeocodeCandidates(context, combinedQuery, limit = 3)
                    val hit = combined.firstOrNull { it.precise && GeocodeAnchor.matchesSubject(it.name, it.address, poiName) }
                    if (hit != null) {
                        refinedViaWeb = combinedQuery
                        interpolated = false
                        candidates = (listOf(hit) + candidates).distinctBy { "${round6(it.lat)},${round6(it.lng)}" }.take(5)
                        break
                    }
                }
                val refined = GeocoderService.forwardGeocodeCandidates(context, addrQuery, limit = 3)
                val preciseHit = refined.firstOrNull { it.precise }
                if (preciseHit != null && refinedViaWeb == null) {
                    refinedViaWeb = addrQuery
                    interpolated = GeocodeAnchor.isHouseNumberAddress(addrQuery)
                    candidates = (listOf(preciseHit) + refined.filter { it !== preciseHit } + candidates)
                        .distinctBy { "${round6(it.lat)},${round6(it.lng)}" }
                        .take(5)
                } else if (candidates.isEmpty() && refined.isNotEmpty()) {
                    refinedViaWeb = addrQuery
                    interpolated = GeocodeAnchor.isHouseNumberAddress(addrQuery)
                    candidates = refined
                }
            }
        }

        if (addressOnly) {
            val subject = nameArg.takeIf { it.length >= 2 } ?: GeocodeAnchor.subjectForAddress(q)
            val anchor = subject?.let { findAnchor(q, it) }
            val best = candidates.firstOrNull()
            when {
                anchor == null -> interpolated = true
                best == null -> {
                    candidates = listOf(anchor)
                    anchorNote = "门牌「$q」查不到，已用「$subject」本身的坐标"
                }
                else -> {
                    val (decision, meters) = GeocodeAnchor.decide(best.lat, best.lng, anchor.lat, anchor.lng)
                    when (decision) {
                        GeocodeAnchor.Decision.KEEP_ADDRESS -> {
                            candidates = (listOf(anchor) + candidates).distinctBy { "${round6(it.lat)},${round6(it.lng)}" }.take(5)
                            anchorNote = "门牌与「$subject」位置一致（相距 ${meters.toInt()} m）"
                        }
                        GeocodeAnchor.Decision.USE_ANCHOR -> {
                            candidates = (listOf(anchor) + candidates).distinctBy { "${round6(it.lat)},${round6(it.lng)}" }.take(5)
                            anchorNote = "门牌「$q」的坐标是沿路插值，离「$subject」本体 ${meters.toInt()} m，已改用「$subject」的坐标"
                        }
                        GeocodeAnchor.Decision.TOO_FAR -> {
                            interpolated = true
                            anchorWarning = "找到的「$subject」与门牌相距 ${"%.1f".format(meters / 1000)} km，可能不是同一处，未自动替换，请向用户确认"
                        }
                    }
                }
            }
        }

        if (candidates.isEmpty()) {
            return if (hasCjk(q) && app.prefs.amapWebKey.isBlank()) {
                err("找不到「$q」。可尝试补充城市/区县名称或使用 web_search 查具体街道门牌后重试；如仍失败，也可在地图上直接选点或填写高德 Web Key。")
            } else {
                err("找不到地点: $q")
            }
        }
        candidates.forEach { rememberGeocodedWgs84(it.lat, it.lng) }
        val best = candidates.first()
        val precision = when {
            interpolated -> "address_interpolated"
            best.precise -> "poi"
            else -> "area"
        }
        return JSONObject().apply {
            put("ok", true)
            put("lat", round6(best.lat))
            put("lng", round6(best.lng))
            put("coord_system", "wgs84")
            put("name", best.name)
            put("address", best.address)
            put("source", best.source)
            put("coord_converted", best.coordConverted)
            put("precise", best.precise && !interpolated)
            put("precision", precision)
            if (refinedViaWeb != null) put("refined_via_web", refinedViaWeb)
            if (anchorNote != null) put("anchor_note", anchorNote)
            put("coord_note", "以上坐标已统一为 WGS-84，传给 set_location / plan_route 时必须用 coord_system=wgs84，禁止再按 gcj02 转换")
            when {
                anchorWarning != null -> put("warning", anchorWarning)
                interpolated -> put("warning", "这是按门牌沿路插值的估算坐标，常偏几百米到几公里。目标是小区/店铺时改用 geocode(query=\"城市 区县 名称\") 或带上 name=名称 重查")
                !best.precise -> put("warning", "仅匹配到粗粒度区域（非精确小区/门牌），建议先用 web_search 查具体街道门牌再带名称 geocode，或提醒用户核对/地图选点")
            }
            put("candidates", JSONArray().apply {
                candidates.forEach { c ->
                    put(JSONObject().apply {
                        put("lat", round6(c.lat))
                        put("lng", round6(c.lng))
                        put("name", c.name)
                        put("address", c.address)
                        put("source", c.source)
                        put("precise", c.precise)
                    })
                }
            })
        }.toString()
    }

    /** 门牌地址对应的地名本体坐标：先查「门牌+名称」，再查「区县+名称」，候选必须带着名称主体字样。 */
    private suspend fun findAnchor(addressQuery: String, subject: String): GeocoderService.GeocodeCandidate? {
        val region = GeocoderService.extractChineseRegionPrefix(addressQuery)
        val bare = GeocoderService.extractChineseRegionPrefix(subject)?.let { subject.removePrefix(it) }?.trim() ?: subject
        val queries = listOfNotNull(
            "$addressQuery$bare",
            if (region != null) "$region$bare" else subject,
        ).distinct()
        for (aq in queries) {
            val hit = GeocoderService.forwardGeocodeCandidates(context, aq, limit = 3).firstOrNull {
                it.precise && !GeocodeAnchor.isHouseNumberAddress(it.name) && GeocodeAnchor.matchesSubject(it.name, it.address, bare)
            }
            if (hit != null) return hit
        }
        return null
    }

    /**
     * 从搜索结果里抽门牌地址：标题/摘要/正文里出现次数多的排前面（多个网站一致更可信）。
     */
    private fun extractStreetAddresses(results: List<WebSearchHelper.SearchResult>): List<String> {
        val votes = LinkedHashMap<String, Int>()
        for (r in results) {
            val text = "${r.title} ${r.snippet} ${r.content}"
            val full = WebSearchHelper.extractAddresses(text, max = 4)
            // 带门牌号的地址权重高；只有“某区某路”的作为兜底
            full.forEach { votes[it] = (votes[it] ?: 0) + 2 }
            if (full.isEmpty()) {
                STREET_ADDR_RE.find(text)?.value?.let { votes[it] = (votes[it] ?: 0) + 1 }
            }
        }
        return votes.entries.sortedByDescending { it.value }.map { it.key }
    }

    private suspend fun reverseGeocode(args: JSONObject): String {
        val (lat, lng) = readWgs(args)
        val addr = GeocoderService.reverseGeocode(context, lat, lng) ?: return err("无法解析该坐标的地址")
        return JSONObject().apply {
            put("ok", true)
            put("address", addr.first); put("city", addr.second); put("country", addr.third)
        }.toString()
    }

    private suspend fun setLocation(args: JSONObject): String {
        val item: MockLocationItem = if (args.has("location_id")) {
            val id = args.getLong("location_id")
            app.repo.location(id) ?: return err("没有 id=$id 的位置")
        } else {
            val (lat, lng) = readWgs(args)
            val addr = GeocoderService.reverseGeocode(context, lat, lng)
            val name = args.optString("name").trim().ifBlank { addr?.first?.takeIf { it.isNotBlank() } ?: fmt(lat, lng) }
            val draft = MockLocationItem(
                name = name,
                address = addr?.first.orEmpty(),
                city = addr?.second.orEmpty(),
                country = addr?.third.orEmpty(),
                latitude = lat,
                longitude = lng,
                // 地形海拔，查不到就是 0（不模拟海拔）
                altitude = withContext(AppDispatchers.io) { ElevationHelper.pointElevation(lat, lng) }?.coerceAtLeast(0.0) ?: 0.0,
                accuracy = app.prefs.mockGpsAccuracy
            )
            val id = app.repo.addLocation(draft)
            draft.copy(id = id)
        }
        preflight()?.let { return err(it) }
        app.prefs.selectedLocationId = item.id
        return when (val res = app.controller.startSingleAndAwait(item)) {
            is EngineResult.Ok -> JSONObject().apply {
                put("ok", true)
                put("started", locJson(item))
                val delivery = app.controller.deliveryModeSummary()
                put("delivery_mode", delivery)
                if (delivery == "pure_lsp") {
                    put("hooked_apps", JSONArray(app.controller.pureLspHookedApps().toList()))
                }
            }.toString()
            is EngineResult.Error -> err("定位模拟启动失败（${res.code}）：${res.message}")
        }
    }

    private suspend fun startRoute(callArgs: JSONObject): String {
        val planId = callArgs.optString("plan_id").trim()
        val plan = if (planId.isNotEmpty()) {
            RoutePlanStore.get(planId) ?: return err("plan_id=$planId 已失效，请重新调用 plan_route")
        } else null
        // 有 plan_id 时沿用规划时的参数（交通方式、用时、到达时间），这次调用里显式给的参数优先
        val args = if (plan != null) {
            JSONObject(plan.argsJson).also { m -> callArgs.keys().forEach { k -> m.put(k, callArgs.get(k)) } }
        } else callArgs
        val repeat = if (args.has("repeat")) args.getBoolean("repeat") else app.prefs.routeRepeat
        val profile = parseMode(args)
        val baseSpeed = when {
            args.has("speed_kmh") -> (args.getDouble("speed_kmh") / 3.6).toFloat().coerceIn(0.3f, maxSpeedMps(profile))
            profile != null -> defaultSpeedMps(profile)
            else -> app.prefs.routeSpeedMps
        }
        val target = targetSeconds(args)
        var built: BuiltRoute? = null

        val saved: MockRouteItem? = when {
            plan != null && plan.routeId > 0 -> app.repo.route(plan.routeId)
            plan == null && args.has("route_id") -> {
                val id = args.getLong("route_id")
                app.repo.route(id) ?: return err("没有 id=$id 的路线")
            }
            else -> null
        }
        val base: MockRouteItem = when {
            saved != null -> saved
            plan != null -> {
                val first = plan.points.first(); val last = plan.points.last()
                MockRouteItem(
                    name = plan.name,
                    startName = plan.startName, startLat = first.latitude, startLng = first.longitude,
                    endName = plan.endName, endLat = last.latitude, endLng = last.longitude,
                    waypoints = plan.points, speedMps = baseSpeed, repeat = repeat
                )
            }
            else -> {
                val b = buildRoute(args, profile, baseSpeed)
                built = b
                val (startName, endName) = endNames(b.points)
                MockRouteItem(
                    name = args.optString("name").trim().ifBlank { "$startName → $endName" },
                    startName = startName, startLat = b.points.first().latitude, startLng = b.points.first().longitude,
                    endName = endName, endLat = b.points.last().latitude, endLng = b.points.last().longitude,
                    waypoints = b.points,
                    speedMps = baseSpeed,
                    repeat = repeat
                )
            }
        }
        val pts = base.allPoints()
        if (GeoMath.totalDistanceMeters(pts) < 5.0) {
            return err("起点和终点距离过近（< 5m），请用 set_location 或重新确认地点坐标")
        }
        val k = GeoMath.cornerWeightedLength(pts)
        val speedMps = if (target != null) solveSpeed(k, target, profile) else baseSpeed

        var route = base.copy(speedMps = speedMps, repeat = repeat)
        if (route.id == 0L) {
            val id = app.repo.addRoute(route)
            route = route.copy(id = id)
        } else {
            app.repo.updateRoute(route)
        }
        preflight()?.let { return err(it) }
        app.prefs.selectedRouteId = route.id
        val startRes = app.controller.startRouteAndAwait(route)
        if (startRes is EngineResult.Error) {
            return err("定位模拟启动失败（${startRes.code}）：${startRes.message}")
        }
        val delivery = app.controller.deliveryModeSummary()
        val out = JSONObject().apply {
            put("ok", true)
            put("route_id", route.id)
            put("name", route.name)
            put("points", pts.size)
            put("repeat", route.repeat)
            put("delivery_mode", delivery)
            if (delivery == "pure_lsp") {
                put("hooked_apps", JSONArray(app.controller.pureLspHookedApps().toList()))
            }
            putTiming(this, pts, k, speedMps)
            val source = built?.source ?: plan?.source
            source?.let { put("source", it) }
            (built?.roadDistanceM?.let { round1(it / 1000) } ?: plan?.roadKm)?.let { put("road_distance_km", it) }
            if (repeat) put("eta_note", "repeat=true 时 eta 是跑完第一圈的时间")
            (built?.note ?: plan?.note)?.let { put("note", it) }
            if (built != null) putElevation(this, built)
            else ElevationHelper.stats(pts)?.let { putElevationStats(this, it) }
        }
        val started = planOf(
            id = plan?.id ?: RoutePlan.newId(), name = route.name,
            startName = route.startName, endName = route.endName, points = pts,
            args = args, timing = out, source = out.optString("source", "saved"),
            note = out.optString("note").ifBlank { null }, routeId = route.id
        )
        RoutePlanStore.put(started)
        out.put("plan_id", started.id)
        return out.toString()
    }

    private suspend fun planRoute(args: JSONObject): String {
        val profile = parseMode(args)
        val speedArg = if (args.has("speed_kmh")) (args.getDouble("speed_kmh") / 3.6).toFloat().coerceIn(0.3f, maxSpeedMps(profile)) else null
        val baseSpeed = speedArg ?: profile?.let { defaultSpeedMps(it) } ?: app.prefs.routeSpeedMps
        val target = targetSeconds(args)
        val b = buildRoute(args, profile, baseSpeed)
        if (GeoMath.totalDistanceMeters(b.points) < 5.0) {
            return err("起点和终点距离过近（< 5m），请用 set_location 或重新确认地点坐标")
        }
        val k = GeoMath.cornerWeightedLength(b.points)
        val speedMps = if (target != null) solveSpeed(k, target, profile) else baseSpeed
        val out = JSONObject().apply {
            put("ok", true)
            put("started", false)
            put("source", b.source)
            put("points", b.points.size)
            if (b.source == "straight") {
                put("is_straight_fallback", true)
                put("warning", "路网服务不可用，当前路线已回退为直线！请明确告知用户，建议稍后重试或在设置中填写免费高德 Web Key。")
            }
            b.roadDistanceM?.let { put("road_distance_km", round1(it / 1000)) }
            b.routerSec?.let { if (it > 0) put("router_estimate_hours", round2(it / 3600)) }
            putTiming(this, b.points, k, speedMps)
            putElevation(this, b)
            b.note?.let { put("note", it) }
        }
        val (startName, endName) = endNames(b.points)
        // 只保留启动时要用的参数，points 已经吸附到路网，不再存原始点
        val keep = JSONObject()
        for (key in listOf("mode", "speed_kmh", "duration_hours", "arrive_at", "repeat", "cruise_altitude_m")) {
            if (args.has(key)) keep.put(key, args.get(key))
        }
        val plan = planOf(
            id = RoutePlan.newId(),
            name = args.optString("name").trim().ifBlank { "$startName → $endName" },
            startName = startName, endName = endName, points = b.points,
            args = keep, timing = out, source = b.source, note = b.note, routeId = 0L
        )
        RoutePlanStore.put(plan)
        out.put("plan_id", plan.id)
        out.put("ui", "聊天里已显示这条路线的卡片和地图，带「确认启动」「不满意」按钮")
        return out.toString()
    }

    private fun planOf(
        id: String, name: String, startName: String, endName: String, points: List<RoutePoint>,
        args: JSONObject, timing: JSONObject, source: String, note: String?, routeId: Long
    ) = RoutePlan(
        id = id, name = name, startName = startName, endName = endName, points = points,
        argsJson = args.toString(),
        distanceKm = timing.optDouble("distance_km", 0.0),
        roadKm = if (timing.has("road_distance_km")) timing.getDouble("road_distance_km") else null,
        speedKmh = timing.optDouble("speed_kmh", 0.0),
        durationText = timing.optString("duration_text"),
        eta = timing.optString("eta"),
        source = source, note = note, routeId = routeId
    )

    private suspend fun endNames(pts: List<RoutePoint>): Pair<String, String> {
        val first = pts.first(); val last = pts.last()
        val s = runCatching { GeocoderService.reverseGeocode(context, first.latitude, first.longitude)?.first }.getOrNull()
        val e = runCatching { GeocoderService.reverseGeocode(context, last.latitude, last.longitude)?.first }.getOrNull()
        return s.orEmpty().ifBlank { fmt(first.latitude, first.longitude) } to e.orEmpty().ifBlank { fmt(last.latitude, last.longitude) }
    }

    // ---------------- 路线规划与按时长定速 ----------------

    private class BuiltRoute(
        val points: List<RoutePoint>,
        val roadDistanceM: Double?,
        val routerSec: Double?,
        val source: String,
        val note: String?,
        val elevation: ElevationHelper.Stats? = null,
        val cruiseM: Double? = null
    )

    private fun parseMode(args: JSONObject): String? = when (args.optString("mode").trim().lowercase(Locale.US)) {
        "walk", "foot", "run" -> "foot"
        "bike", "cycle", "bicycle" -> "bike"
        "drive", "car" -> "car"
        "fly", "flight", "plane", "air" -> "fly"
        else -> null
    }

    private fun defaultSpeedMps(profile: String): Float = when (profile) {
        "foot" -> 5f / 3.6f
        "bike" -> 15f / 3.6f
        "fly" -> (FlightProfile.DEFAULT_CRUISE_KMH / 3.6).toFloat()
        else -> 50f / 3.6f
    }

    private suspend fun buildRoute(args: JSONObject, profile: String?, speedMps: Float): BuiltRoute {
        if (profile == "fly") return buildFlight(args)
        val raw = buildGroundRoute(args, profile, speedMps)
        if (raw.elevation != null || raw.points.any { it.altitude != 0.0 }) return raw
        // 给路线配上真实地形海拔（Open-Meteo，免 key）；失败就保持 0，不影响模拟
        val filled = withContext(AppDispatchers.io) { ElevationHelper.fillRoute(raw.points) }
        val out = if (filled != null) {
            BuiltRoute(filled, raw.roadDistanceM, raw.routerSec, raw.source, raw.note, ElevationHelper.stats(filled))
        } else {
            BuiltRoute(raw.points, raw.roadDistanceM, raw.routerSec, raw.source,
                listOfNotNull(raw.note, "地形海拔服务暂不可用，本次不模拟海拔").joinToString("；"))
        }
        if (filled != null) cachedPlan?.let { (k, v) -> if (v === raw) cachedPlan = k to out }
        return out
    }

    /** 飞行：points 是机场，查机场地面海拔后生成爬升-巡航-下降航迹。 */
    private suspend fun buildFlight(args: JSONObject): BuiltRoute {
        val airports = readRoutePoints(args)
        val cruiseArg = if (args.has("cruise_altitude_m")) args.getDouble("cruise_altitude_m").coerceIn(300.0, 13_000.0) else null
        val key = "fly|$cruiseArg|" + airports.joinToString(";") { String.format(Locale.US, "%.5f,%.5f", it.latitude, it.longitude) }
        cachedPlan?.let { (k, v) -> if (k == key) return v }
        val ground = withContext(AppDispatchers.io) { ElevationHelper.fetch(airports.map { it.latitude to it.longitude }) }
        val withGround = airports.mapIndexed { i, p -> p.copy(altitude = ground?.getOrNull(i)?.coerceAtLeast(0.0) ?: 0.0) }
        val flight = FlightProfile.build(withGround, cruiseArg)
        val note = listOfNotNull(
            "飞行航迹：大圆航线，起飞机场海拔 ${withGround.first().altitude.toInt()} m → 巡航 ${flight.legCruiseM.max().toInt()} m → 落地机场海拔 ${withGround.last().altitude.toInt()} m，起降阶段自动减速",
            if (ground == null) "机场海拔查询失败，按 0 m 处理" else null
        ).joinToString("；")
        return BuiltRoute(flight.points, null, null, "flight_profile", note, ElevationHelper.stats(flight.points, 10.0), flight.legCruiseM.max())
            .also { cachedPlan = key to it }
    }

    private fun readRoutePoints(args: JSONObject): List<RoutePoint> {
        val arr = args.optJSONArray("points") ?: throw IllegalArgumentException("需要 points 或 route_id")
        val sys = CoordSystem.fromPref(args.optString("coord_system", "wgs84"))
        val pts = (0 until arr.length()).map { i ->
            val p = arr.getJSONObject(i)
            val rawLat = p.getDouble("lat")
            val rawLng = p.getDouble("lng")
            val effectiveSys = if (sys == CoordSystem.GCJ02 && isRecentGeocodedWgs84(rawLat, rawLng)) {
                CoordSystem.WGS84
            } else {
                sys
            }
            val (lat, lng) = CoordTransform.toWgs84(rawLat, rawLng, effectiveSys)
            checkLatLng(lat, lng)
            RoutePoint(lat, lng)
        }
        require(pts.size >= 2) { "路线至少需要 2 个点" }
        return pts
    }

    private suspend fun buildGroundRoute(args: JSONObject, profile: String?, speedMps: Float): BuiltRoute {
        val pts = readRoutePoints(args)
        if (!args.optBoolean("snap_to_roads", true)) return BuiltRoute(pts, null, null, "straight", null)
        val altIdx = args.optInt("alternative_index", 0).coerceAtLeast(0)
        if (profile != null) {
            val amapKey = app.prefs.amapWebKey
            val key = "$profile|$altIdx|${amapKey.isNotBlank()}|" + pts.joinToString(";") { String.format(Locale.US, "%.5f,%.5f", it.latitude, it.longitude) }
            cachedPlan?.let { (k, v) -> if (k == key) return v }
            val plan = withContext(AppDispatchers.io) { OsrmRouteHelper.planRoute(pts, profile, amapKey, altIdx) }
            return plan.fold(
                onSuccess = { r ->
                    BuiltRoute(r.points, r.distanceMeters, r.routerDurationSec, r.source, r.note).also { cachedPlan = key to it }
                },
                onFailure = { e -> BuiltRoute(pts, null, null, "straight", "路网规划失败，按直线行进: ${e.message}") }
            )
        }
        return withContext(AppDispatchers.io) { OsrmRouteHelper.snapToRoads(pts, speedMps) }.fold(
            onSuccess = { BuiltRoute(it, null, null, "router.project-osrm.org", null) },
            onFailure = { e -> BuiltRoute(pts, null, null, "straight", "道路吸附失败，按直线行进: ${e.message}") }
        )
    }

    /** duration_hours 或 arrive_at 换算成剩余秒数；都没给返回 null。 */
    private fun targetSeconds(args: JSONObject): Double? {
        if (args.has("duration_hours")) {
            val h = args.getDouble("duration_hours")
            require(h > 0) { "duration_hours 必须大于 0" }
            return h * 3600
        }
        val at = args.optString("arrive_at").trim()
        if (at.isEmpty()) return null
        val sec = (parseArrival(at) - System.currentTimeMillis()) / 1000.0
        require(sec > 60) { "到达时间 $at 已经过了或离现在不到 1 分钟" }
        return sec
    }

    private fun parseArrival(s: String): Long {
        Regex("""^(\d{1,2})[:：](\d{2})$""").matchEntire(s)?.let { m ->
            val h = m.groupValues[1].toInt(); val min = m.groupValues[2].toInt()
            require(h in 0..23 && min in 0..59) { "arrive_at 时间不合法: $s" }
            val now = Calendar.getInstance()
            val c = (now.clone() as Calendar).apply {
                set(Calendar.HOUR_OF_DAY, h); set(Calendar.MINUTE, min)
                set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            }
            if (c.timeInMillis <= now.timeInMillis) c.add(Calendar.DAY_OF_YEAR, 1)
            return c.timeInMillis
        }
        for (pattern in listOf("yyyy-MM-dd HH:mm", "yyyy-MM-dd'T'HH:mm", "yyyy/MM/dd HH:mm")) {
            val d = runCatching { SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(s) }.getOrNull()
            if (d != null) return d.time
        }
        throw IllegalArgumentException("arrive_at 格式应为 HH:mm 或 yyyy-MM-dd HH:mm，收到: $s")
    }

    private fun solveSpeed(weightedLength: Double, targetSec: Double, profile: String? = null): Float {
        val v = weightedLength / targetSec
        val max = maxSpeedMps(profile).toDouble()
        require(v in 0.3..max) { "按这个时长需要 ${round1(v * 3.6)} km/h，超出可模拟范围 1.1–${(max * 3.6).toInt()} km/h" }
        return v.toFloat()
    }

    private fun maxSpeedMps(profile: String?): Float = if (profile == "fly") 300f else 70f

    private fun putElevation(o: JSONObject, b: BuiltRoute) {
        b.elevation?.let { putElevationStats(o, it) }
        b.cruiseM?.let { o.put("cruise_altitude_m", it.toInt()) }
    }

    private fun putElevationStats(o: JSONObject, st: ElevationHelper.Stats) {
        o.put("elevation", JSONObject().apply {
            put("start_m", st.startM.toInt()); put("end_m", st.endM.toInt())
            put("min_m", st.minM.toInt()); put("max_m", st.maxM.toInt())
            put("climb_m", st.climbM.toInt()); put("descent_m", st.descentM.toInt())
        })
    }

    private fun putTiming(o: JSONObject, pts: List<RoutePoint>, weightedLength: Double, speedMps: Float) {
        val sec = weightedLength / speedMps
        val h = (sec / 3600).toInt(); val m = ((sec % 3600) / 60).toInt()
        o.put("distance_km", round1(GeoMath.totalDistanceMeters(pts) / 1000))
        o.put("speed_kmh", round1(speedMps * 3.6))
        o.put("duration_hours", round2(sec / 3600))
        o.put("duration_text", "${h}小时${m}分")
        o.put("eta", SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(System.currentTimeMillis() + (sec * 1000).toLong()))
    }

    // ---------------- 重命名与诊断日志 ----------------

    private suspend fun renameLocation(args: JSONObject): String {
        val id = args.getLong("location_id")
        val name = args.optString("name").trim()
        if (name.isEmpty()) return err("名称不能为空")
        val item = app.repo.location(id) ?: return err("没有 id=$id 的位置")
        app.repo.updateLocation(item.copy(name = name))
        return JSONObject().apply { put("ok", true); put("location_id", id); put("name", name) }.toString()
    }

    private suspend fun renameRoute(args: JSONObject): String {
        val id = args.getLong("route_id")
        val name = args.optString("name").trim()
        if (name.isEmpty()) return err("名称不能为空")
        val item = app.repo.route(id) ?: return err("没有 id=$id 的路线")
        app.repo.updateRoute(item.copy(name = name))
        return JSONObject().apply { put("ok", true); put("route_id", id); put("name", name) }.toString()
    }

    private suspend fun readDiagnostics(args: JSONObject): String {
        val n = args.optInt("lines", 80).coerceIn(1, 300)
        val lines = withContext(AppDispatchers.io) { BugReport.tail(DiagnosticLogger.logFile(context)) }.takeLast(n)
        if (lines.isEmpty()) return err("没有诊断日志。请用户到 设置 里打开诊断日志，复现一次问题后再问。")
        return JSONObject().apply {
            put("ok", true)
            put("lines", lines.size)
            put("log", lines.joinToString("\n"))
        }.toString()
    }

    private fun pauseResume(): String {
        if (!app.controller.snapshot.value.isMockingRoute) return err("当前没有在模拟路线")
        app.controller.toggleRoutePause()
        return ok()
    }

    private suspend fun listLocations(args: JSONObject): String {
        val limit = args.optInt("limit", 20).coerceIn(1, 100)
        val items = app.repo.locations(args.optString("query").trim())
        return JSONObject().apply {
            put("ok", true)
            put("total", items.size)
            put("items", JSONArray().apply { items.take(limit).forEach { put(locJson(it)) } })
        }.toString()
    }

    private suspend fun listRoutes(args: JSONObject): String {
        val limit = args.optInt("limit", 20).coerceIn(1, 100)
        val items = app.repo.routes(args.optString("query").trim())
        return JSONObject().apply {
            put("ok", true)
            put("total", items.size)
            put("items", JSONArray().apply {
                items.take(limit).forEach { r ->
                    put(JSONObject().apply {
                        put("id", r.id); put("name", r.name)
                        put("start", r.startName); put("end", r.endName)
                        put("points", r.allPoints().size)
                        put("speed_kmh", round1(r.speedMps * 3.6))
                    })
                }
            })
        }.toString()
    }

    private suspend fun saveLocation(args: JSONObject): String {
        val (lat, lng) = readWgs(args)
        val addr = GeocoderService.reverseGeocode(context, lat, lng)
        val item = MockLocationItem(
            name = args.getString("name").trim().ifBlank { fmt(lat, lng) },
            address = addr?.first.orEmpty(), city = addr?.second.orEmpty(), country = addr?.third.orEmpty(),
            latitude = lat, longitude = lng, accuracy = app.prefs.mockGpsAccuracy
        )
        val id = app.repo.addLocation(item)
        return JSONObject().apply { put("ok", true); put("location_id", id) }.toString()
    }

    private fun setJoystick(args: JSONObject): String {
        val on = args.getBoolean("enabled")
        if (on && !Settings.canDrawOverlays(context)) {
            return err("没有悬浮窗权限，请用户在系统设置里给 LocLab 开启“显示在其他应用上层”")
        }
        app.controller.setJoystickActive(on)
        return ok()
    }

    private suspend fun listWifi(): String {
        val items = app.repo.wifis()
        return JSONObject().apply {
            put("ok", true)
            put("items", JSONArray().apply {
                items.forEach { w -> put(JSONObject().apply { put("id", w.id); put("ssid", w.ssid); put("bssid", w.bssid) }) }
            })
        }.toString()
    }

    private suspend fun startWifi(args: JSONObject): String {
        val wifi: MockWifiItem = when {
            args.has("wifi_id") -> {
                val id = args.getLong("wifi_id")
                app.repo.wifi(id) ?: return err("没有 id=$id 的 WiFi")
            }
            args.optString("ssid").isNotBlank() -> {
                val bssid = args.optString("bssid").trim().ifBlank { randomBssid() }
                val draft = MockWifiItem(ssid = args.getString("ssid").trim(), bssid = bssid)
                val id = app.repo.addWifi(draft)
                draft.copy(id = id)
            }
            else -> return err("需要 wifi_id 或 ssid")
        }
        return when (val res = app.controller.startWifiMock(wifi)) {
            is EngineResult.Ok -> JSONObject().apply { put("ok", true); put("ssid", wifi.ssid); put("bssid", wifi.bssid) }.toString()
            is EngineResult.Error -> err(res.message)
        }
    }

    // ---------------- 前置检查：与 MockLocationFragment 的开始流程保持一致 ----------------

    /** 返回 null 表示可以开始；否则返回给模型/用户看的原因。 */
    private suspend fun preflight(): String? {
        val mode = app.prefs.runMode
            ?: return "还没选择运行模式。先用 request_permission 试 root，拿到就用 set_run_mode 选 root，拿不到就选 noroot，然后重试。"
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED) {
            return "缺少定位权限。先用 request_permission 申请 location，然后重试。"
        }
        if (mode == RunMode.ROOT) {
            val env = withContext(AppDispatchers.io) { RootShell.detectEnvironment() }
            app.controller.updateRootStatus(env.summaryLine())
            val pureLspReady = app.prefs.pureLspStealth && LocLabXposedStatus.isModuleActive()
            return if (env.hasRootAccess || pureLspReady) null
            else "ROOT 不可用（${env.summaryLine()}），可以用 set_run_mode 切到 noroot 再试。"
        }
        if (!NoRootMockEngine.isMockLocationPermitted(context)) {
            return "LocLab 还不是系统的“模拟位置信息应用”。先用 request_permission 申请 mock_location，然后重试。"
        }
        return null
    }

    // ---------------- 工具函数 ----------------

    private fun readWgs(args: JSONObject): Pair<Double, Double> {
        if (!args.has("lat") || !args.has("lng")) throw IllegalArgumentException("需要 lat 和 lng")
        val rawLat = args.getDouble("lat")
        val rawLng = args.getDouble("lng")
        val sys = CoordSystem.fromPref(args.optString("coord_system", "wgs84"))
        val effectiveSys = if (sys == CoordSystem.GCJ02 && isRecentGeocodedWgs84(rawLat, rawLng)) {
            CoordSystem.WGS84
        } else {
            sys
        }
        val (lat, lng) = CoordTransform.toWgs84(rawLat, rawLng, effectiveSys)
        checkLatLng(lat, lng)
        return lat to lng
    }

    private fun checkLatLng(lat: Double, lng: Double) {
        require(lat in -90.0..90.0 && lng in -180.0..180.0) { "坐标超出范围: $lat, $lng" }
    }

    private fun locJson(it: MockLocationItem) = JSONObject().apply {
        put("id", it.id)
        put("name", it.name)
        put("lat", round6(it.latitude))
        put("lng", round6(it.longitude))
        if (it.address.isNotBlank()) put("address", it.address)
        if (it.altitude != 0.0) put("altitude_m", it.altitude.toInt())
    }

    private fun randomBssid(): String {
        val r = java.util.Random()
        // 第一个字节设为本地管理的单播地址
        val first = (r.nextInt(256) and 0xFC) or 0x02
        val rest = (0 until 5).map { r.nextInt(256) }
        return (listOf(first) + rest).joinToString(":") { String.format(Locale.US, "%02x", it) }
    }

    private fun fmt(lat: Double, lng: Double) = String.format(Locale.US, "%.6f, %.6f", lat, lng)
    private fun round6(v: Double) = Math.round(v * 1e6) / 1e6
    private fun round1(v: Double) = Math.round(v * 10) / 10.0
    private fun round2(v: Double) = Math.round(v * 100) / 100.0
    private fun ok() = """{"ok":true}"""
    private fun err(msg: String) = JSONObject().apply { put("ok", false); put("error", msg) }.toString()

    // ---------------- JSON Schema 小工具 ----------------

    private fun fn(name: String, desc: String, params: JSONObject) = JSONObject().apply {
        put("type", "function")
        put("function", JSONObject().apply {
            put("name", name)
            put("description", desc)
            put("parameters", params)
        })
    }

    private fun req(vararg names: String) = names.toList()

    private fun obj(required: List<String> = emptyList(), vararg props: Pair<String, JSONObject>) = JSONObject().apply {
        put("type", "object")
        put("properties", JSONObject().apply { props.forEach { (k, v) -> put(k, v) } })
        if (required.isNotEmpty()) put("required", JSONArray(required))
    }

    private fun str(desc: String) = JSONObject().put("type", "string").put("description", desc)
    private fun num(desc: String) = JSONObject().put("type", "number").put("description", desc)
    private fun int(desc: String) = JSONObject().put("type", "integer").put("description", desc)
    private fun bool(desc: String) = JSONObject().put("type", "boolean").put("description", desc)
    private fun modeSchema() = JSONObject().apply {
        put("type", "string")
        put("enum", JSONArray(listOf("walk", "bike", "drive", "fly")))
        put("description", "交通方式：walk 步行道，bike 骑行道，drive 机动车道（都走真实路网并带真实地形海拔）；fly 飞行，points 给起飞/经停/落地机场，走大圆航线，自动模拟爬升-巡航-下降的高度和速度。可选")
    }

    private fun coordSys() = JSONObject().apply {
        put("type", "string")
        put("enum", JSONArray(listOf("wgs84", "gcj02", "bd09")))
        put("description", "输入坐标的坐标系。geocode 返回的是 wgs84；从高德/腾讯地图复制的是 gcj02；百度地图是 bd09。默认 wgs84")
    }

    companion object {
        /** 最近一次路网规划，plan_route 之后 start_route 同样的点和方式直接复用，不再请求一次。 */
        @Volatile
        private var cachedPlan: Pair<String, BuiltRoute>? = null

        private const val RECENT_GEO_CAP = 64
        private val STREET_ADDR_RE = Regex(
            """[\u4e00-\u9fff]{1,6}(?:区|县)[\u4e00-\u9fff0-9]{2,14}(?:大道|大街|东路|西路|南路|北路|中路|路|街|巷)(?:[0-9]+号)?"""
        )
        private val recentGeocoded = LinkedHashMap<String, Pair<Double, Double>>(32, 0.75f, true)

        @Synchronized
        internal fun rememberGeocodedWgs84(lat: Double, lng: Double) {
            val key = String.format(Locale.US, "%.5f,%.5f", lat, lng)
            recentGeocoded[key] = lat to lng
            while (recentGeocoded.size > RECENT_GEO_CAP) {
                recentGeocoded.remove(recentGeocoded.keys.first())
            }
        }

        @Synchronized
        internal fun isRecentGeocodedWgs84(lat: Double, lng: Double): Boolean {
            return recentGeocoded.values.any { (rLat, rLng) ->
                abs(lat - rLat) < 1e-4 && abs(lng - rLng) < 1e-4
            }
        }
    }
}

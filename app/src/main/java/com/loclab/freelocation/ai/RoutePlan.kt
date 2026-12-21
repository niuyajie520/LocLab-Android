package com.loclab.freelocation.ai

import com.loclab.freelocation.data.model.RoutePoint
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * plan_route 的结果：已经吸附到路网的点 + 当时的参数（交通方式、用时、到达时间）。
 * 聊天里的路线卡片、地图预览和「确认启动」都用它，启动时不必再请求一次路网。
 */
data class RoutePlan(
    val id: String,
    val name: String,
    val startName: String,
    val endName: String,
    val points: List<RoutePoint>,
    /** 规划时的参数（mode / speed_kmh / duration_hours / arrive_at / repeat），启动时据此重新算速度。 */
    val argsJson: String,
    val distanceKm: Double,
    val roadKm: Double?,
    val speedKmh: Double,
    val durationText: String,
    val eta: String,
    val source: String,
    val note: String?,
    val routeId: Long = 0L,
) {
    val mode: String? get() = runCatching { JSONObject(argsJson).optString("mode") }.getOrNull()?.takeIf { it.isNotBlank() }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("name", name); put("start", startName); put("end", endName)
        put("args", argsJson)
        put("dist", distanceKm); roadKm?.let { put("road", it) }
        put("speed", speedKmh); put("dur", durationText); put("eta", eta)
        put("src", source); note?.let { put("note", it) }
        put("route_id", routeId)
        // 只存 6 位小数的扁平数组，几千个点也就几十 KB
        put("pts", JSONArray().apply {
            points.forEach { put(Math.round(it.latitude * 1e6) / 1e6); put(Math.round(it.longitude * 1e6) / 1e6) }
        })
        // 海拔（0.1 m）和速度倍数只在有值时存，旧卡片没有这两个字段
        if (points.any { it.altitude != 0.0 }) {
            put("alts", JSONArray().apply { points.forEach { put(Math.round(it.altitude * 10) / 10.0) } })
        }
        if (points.any { it.speedFactor != 1f }) {
            put("spd", JSONArray().apply { points.forEach { put(Math.round(it.speedFactor * 1000) / 1000.0) } })
        }
    }

    companion object {
        fun newId(): String = UUID.randomUUID().toString().substring(0, 8)

        fun fromJson(o: JSONObject): RoutePlan {
            val arr = o.getJSONArray("pts")
            val pts = ArrayList<RoutePoint>(arr.length() / 2)
            var i = 0
            val alts = o.optJSONArray("alts")
            val spd = o.optJSONArray("spd")
            while (i + 1 < arr.length()) {
                val n = i / 2
                pts.add(RoutePoint(
                    arr.getDouble(i), arr.getDouble(i + 1),
                    alts?.optDouble(n, 0.0) ?: 0.0,
                    spd?.optDouble(n, 1.0)?.toFloat() ?: 1f
                ))
                i += 2
            }
            return RoutePlan(
                id = o.getString("id"),
                name = o.optString("name"),
                startName = o.optString("start"),
                endName = o.optString("end"),
                points = pts,
                argsJson = o.optString("args", "{}"),
                distanceKm = o.optDouble("dist", 0.0),
                roadKm = if (o.has("road")) o.getDouble("road") else null,
                speedKmh = o.optDouble("speed", 0.0),
                durationText = o.optString("dur"),
                eta = o.optString("eta"),
                source = o.optString("src"),
                note = if (o.has("note")) o.getString("note") else null,
                routeId = o.optLong("route_id", 0L),
            )
        }
    }
}

/** 进程内的规划缓存：AiTools 按 plan_id 取点；会话载入时把卡片里的规划登记回来。 */
object RoutePlanStore {
    private const val CAP = 60
    private val map = LinkedHashMap<String, RoutePlan>(16, 0.75f, true)

    @Synchronized fun put(plan: RoutePlan) {
        map[plan.id] = plan
        while (map.size > CAP) map.remove(map.keys.first())
    }

    @Synchronized fun get(id: String): RoutePlan? = map[id]
}

package com.loclab.freelocation.util

import com.loclab.freelocation.data.model.RoutePoint
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

object OsrmRouteHelper {

    private const val MAX_POINTS = 400
    private const val CONNECT_TIMEOUT_MS = 8000
    private const val READ_TIMEOUT_MS = 8000
    private const val USER_AGENT = "LocLab-Android/1.5.5"

    fun snapToRoads(waypoints: List<RoutePoint>, speedMps: Float): Result<List<RoutePoint>> = runCatching {
        require(waypoints.size >= 2) { "Need at least 2 waypoints" }
        val profile = when {
            speedMps <= 2.5f -> "foot"
            speedMps <= 7.0f -> "bike"
            else -> "driving"
        }
        val coords = waypoints.joinToString(";") { p ->
            String.format(Locale.US, "%.6f,%.6f", p.longitude, p.latitude)
        }
        val urlStr = "https://router.project-osrm.org/route/v1/$profile/$coords?overview=full&geometries=geojson"
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                error("OSRM HTTP $code")
            }
            val root = JSONObject(body)
            val routes = root.optJSONArray("routes") ?: error("No routes returned")
            if (routes.length() == 0) error("Empty routes array")
            val geometry = routes.getJSONObject(0).getJSONObject("geometry")
            val coordsArr = geometry.getJSONArray("coordinates")
            val raw = ArrayList<RoutePoint>(coordsArr.length())
            for (i in 0 until coordsArr.length()) {
                val pair = coordsArr.getJSONArray(i)
                val lng = pair.getDouble(0)
                val lat = pair.getDouble(1)
                raw.add(RoutePoint(latitude = lat, longitude = lng))
            }
            if (raw.size < 2) error("Route too short")
            downsample(raw, MAX_POINTS)
        } finally {
            conn.disconnect()
        }
    }

    /** 路网规划结果。distanceMeters 是路网距离，routerDurationSec 是路由服务按该交通方式估算的用时。 */
    data class PlannedRoute(
        val points: List<RoutePoint>,
        val distanceMeters: Double,
        val routerDurationSec: Double,
        val profile: String,
        val source: String,
        val note: String? = null
    )

    private const val PLAN_TIMEOUT_MS = 15000
    /** 规划路线保留更多点：长距离山路按 400 点抽稀会把弯道拉直，里程少 5–10%。 */
    private const val PLAN_MAX_POINTS = 1500

    /**
     * 按交通方式规划路线：profile 为 foot / bike / car。
     * 先用 FOSSGIS 的分方式路由（routing.openstreetmap.de，真正有骑行/步行路网），
     * 失败再退回 project-osrm（只有机动车路网）并在 note 里说明。
     */
    fun planRoute(waypoints: List<RoutePoint>, profile: String): Result<PlannedRoute> = runCatching {
        require(waypoints.size >= 2) { "Need at least 2 waypoints" }
        require(profile in setOf("foot", "bike", "car")) { "Unknown profile: $profile" }
        val coords = waypoints.joinToString(";") { p ->
            String.format(Locale.US, "%.6f,%.6f", p.longitude, p.latitude)
        }
        val primary = "https://routing.openstreetmap.de/routed-$profile/route/v1/driving/$coords?overview=full&geometries=geojson"
        val first = runCatching { fetchRoute(primary, PLAN_TIMEOUT_MS, PLAN_MAX_POINTS) }
        first.getOrNull()?.let { (pts, dist, dur) ->
            return@runCatching PlannedRoute(pts, dist, dur, profile, "routing.openstreetmap.de/$profile")
        }
        val fallback = "https://router.project-osrm.org/route/v1/driving/$coords?overview=full&geometries=geojson"
        val (pts, dist, dur) = fetchRoute(fallback, PLAN_TIMEOUT_MS, PLAN_MAX_POINTS)
        PlannedRoute(
            pts, dist, dur, "car", "router.project-osrm.org/driving",
            note = if (profile == "car") null
            else "分方式路由不可用（${first.exceptionOrNull()?.message}），改用机动车路网，路线可能走机动车道"
        )
    }

    private fun fetchRoute(urlStr: String, timeoutMs: Int, maxPoints: Int): Triple<List<RoutePoint>, Double, Double> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("Accept", "application/json")
        }
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("HTTP $code")
            val root = JSONObject(body)
            val routes = root.optJSONArray("routes") ?: error("No routes returned")
            if (routes.length() == 0) error("Empty routes array")
            val r0 = routes.getJSONObject(0)
            val coordsArr = r0.getJSONObject("geometry").getJSONArray("coordinates")
            val raw = ArrayList<RoutePoint>(coordsArr.length())
            for (i in 0 until coordsArr.length()) {
                val pair = coordsArr.getJSONArray(i)
                raw.add(RoutePoint(latitude = pair.getDouble(1), longitude = pair.getDouble(0)))
            }
            if (raw.size < 2) error("Route too short")
            return Triple(downsample(raw, maxPoints), r0.optDouble("distance", 0.0), r0.optDouble("duration", 0.0))
        } finally {
            conn.disconnect()
        }
    }

    private fun downsample(points: List<RoutePoint>, maxPoints: Int): List<RoutePoint> {
        if (points.size <= maxPoints) return points
        val out = ArrayList<RoutePoint>(maxPoints)
        val lastIdx = points.lastIndex
        for (i in 0 until maxPoints - 1) {
            val idx = ((i.toLong() * lastIdx) / (maxPoints - 1)).toInt()
            out.add(points[idx])
        }
        out.add(points.last())
        return out
    }
}

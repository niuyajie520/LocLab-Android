package com.loclab.freelocation.util

import com.loclab.freelocation.data.model.RoutePoint
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.TimeUnit

object OsrmRouteHelper {

    private const val MAX_POINTS = 400
    private const val PLAN_MAX_POINTS = 1500
    private const val TIMEOUT_MS = 10_000L
    private const val PLAN_TIMEOUT_MS = 15_000L
    private const val USER_AGENT = "LocLab-Android/1.5.5"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    /** 路网规划结果。distanceMeters 是路网距离，routerDurationSec 是路由服务按该交通方式估算的用时。 */
    data class PlannedRoute(
        val points: List<RoutePoint>,
        val distanceMeters: Double,
        val routerDurationSec: Double,
        val profile: String,
        val source: String,
        val note: String? = null
    )

    private fun httpClient(timeoutMs: Long) = TileHttp.client.newBuilder()
        .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
        .build()

    fun snapToRoads(waypoints: List<RoutePoint>, speedMps: Float): Result<List<RoutePoint>> = runCatching {
        require(waypoints.size >= 2) { "Need at least 2 waypoints" }
        val profile = when {
            speedMps <= 2.5f -> "foot"
            speedMps <= 7.0f -> "bike"
            else -> "car"
        }
        val primary = runCatching { fetchOsrmSnap(waypoints, profile) }.getOrNull()
        if (primary != null) return@runCatching downsample(primary, MAX_POINTS)
        val valhalla = fetchValhallaRoute(waypoints, profile, alternativeIndex = 0, timeoutMs = TIMEOUT_MS, maxPoints = MAX_POINTS)
        valhalla.first
    }

    /**
     * Multi-engine real-road route planning:
     * 1. AMap Directions (when key is set and points are in China)
     * 2. FOSSGIS OSRM (supports foot / bike / car + alternatives)
     * 3. Valhalla FOSSGIS (precision-6 polyline + pedestrian/bicycle/auto + alternates)
     * 4. Project OSRM (final road-network fallback)
     */
    fun planRoute(
        waypoints: List<RoutePoint>,
        profile: String,
        amapWebKey: String = "",
        alternativeIndex: Int = 0
    ): Result<PlannedRoute> = runCatching {
        require(waypoints.size >= 2) { "Need at least 2 waypoints" }
        require(profile in setOf("foot", "bike", "car")) { "Unknown profile: $profile" }
        val altIdx = alternativeIndex.coerceAtLeast(0)

        // Engine 1: AMap Directions API (China priority when key provided)
        if (amapWebKey.isNotBlank() && waypoints.all { CoordTransform.isInChina(it.latitude, it.longitude) }) {
            val amapRes = runCatching { fetchAmapRoute(waypoints, profile, amapWebKey, altIdx) }
            amapRes.getOrNull()?.let { (pts, dist, dur) ->
                return@runCatching PlannedRoute(pts, dist, dur, profile, "amap/$profile")
            }
        }

        // Engine 2: FOSSGIS OSRM
        val coords = waypoints.joinToString(";") { p ->
            String.format(Locale.US, "%.6f,%.6f", p.longitude, p.latitude)
        }
        val fossgisUrl = "https://routing.openstreetmap.de/routed-$profile/route/v1/driving/$coords" +
            "?overview=full&geometries=geojson&alternatives=true"
        val fossgis = runCatching { fetchOsrmRoute(fossgisUrl, altIdx, PLAN_TIMEOUT_MS, PLAN_MAX_POINTS) }
        fossgis.getOrNull()?.let { (pts, dist, dur) ->
            return@runCatching PlannedRoute(pts, dist, dur, profile, "routing.openstreetmap.de/$profile")
        }

        // Engine 3: Valhalla FOSSGIS (supports true pedestrian / bicycle / auto + alternates)
        val valhalla = runCatching { fetchValhallaRoute(waypoints, profile, altIdx, PLAN_TIMEOUT_MS, PLAN_MAX_POINTS) }
        valhalla.getOrNull()?.let { (pts, dist, dur) ->
            return@runCatching PlannedRoute(pts, dist, dur, profile, "valhalla/$profile")
        }

        // Engine 4: Project OSRM driving fallback
        val fallbackUrl = "https://router.project-osrm.org/route/v1/driving/$coords" +
            "?overview=full&geometries=geojson&alternatives=true"
        val (pts, dist, dur) = fetchOsrmRoute(fallbackUrl, altIdx, PLAN_TIMEOUT_MS, PLAN_MAX_POINTS)
        PlannedRoute(
            pts, dist, dur, "car", "router.project-osrm.org/driving",
            note = if (profile == "car") null
            else "分方式路由暂不可用，已回退至机动车路网"
        )
    }

    private fun fetchOsrmSnap(waypoints: List<RoutePoint>, profile: String): List<RoutePoint> {
        val osrmProfile = when (profile) {
            "foot" -> "foot"
            "bike" -> "bike"
            else -> "driving"
        }
        val coords = waypoints.joinToString(";") { p ->
            String.format(Locale.US, "%.6f,%.6f", p.longitude, p.latitude)
        }
        val url = "https://router.project-osrm.org/route/v1/$osrmProfile/$coords?overview=full&geometries=geojson"
        return fetchOsrmRoute(url, alternativeIndex = 0, timeoutMs = TIMEOUT_MS, maxPoints = MAX_POINTS).first
    }

    private fun fetchOsrmRoute(
        urlStr: String,
        alternativeIndex: Int,
        timeoutMs: Long,
        maxPoints: Int
    ): Triple<List<RoutePoint>, Double, Double> {
        val req = Request.Builder()
            .url(urlStr)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        httpClient(timeoutMs).newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            val root = JSONObject(body)
            val routes = root.optJSONArray("routes") ?: error("No routes returned")
            if (routes.length() == 0) error("Empty routes array")
            val pickedIdx = alternativeIndex.coerceIn(0, routes.length() - 1)
            val r = routes.getJSONObject(pickedIdx)
            val coordsArr = r.getJSONObject("geometry").getJSONArray("coordinates")
            val raw = ArrayList<RoutePoint>(coordsArr.length())
            for (i in 0 until coordsArr.length()) {
                val pair = coordsArr.getJSONArray(i)
                raw.add(RoutePoint(latitude = pair.getDouble(1), longitude = pair.getDouble(0)))
            }
            if (raw.size < 2) error("Route too short")
            return Triple(downsample(raw, maxPoints), r.optDouble("distance", 0.0), r.optDouble("duration", 0.0))
        }
    }

    private fun fetchValhallaRoute(
        waypoints: List<RoutePoint>,
        profile: String,
        alternativeIndex: Int,
        timeoutMs: Long,
        maxPoints: Int
    ): Triple<List<RoutePoint>, Double, Double> {
        val costing = when (profile) {
            "foot" -> "pedestrian"
            "bike" -> "bicycle"
            else -> "auto"
        }
        val payload = JSONObject().apply {
            put("locations", JSONArray().apply {
                waypoints.forEach { p ->
                    put(JSONObject().put("lat", p.latitude).put("lon", p.longitude))
                }
            })
            put("costing", costing)
            if (alternativeIndex > 0) put("alternates", 2)
        }
        val req = Request.Builder()
            .url("https://valhalla1.openstreetmap.de/route")
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        httpClient(timeoutMs).newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) error("Valhalla HTTP ${resp.code}")
            val root = JSONObject(body)
            val tripObj = if (alternativeIndex > 0) {
                val alts = root.optJSONArray("alternates")
                if (alts != null && alts.length() > 0) {
                    val idx = (alternativeIndex - 1).coerceIn(0, alts.length() - 1)
                    alts.getJSONObject(idx).optJSONObject("trip") ?: root.getJSONObject("trip")
                } else {
                    root.getJSONObject("trip")
                }
            } else {
                root.getJSONObject("trip")
            }
            val legs = tripObj.getJSONArray("legs")
            val combined = ArrayList<RoutePoint>()
            for (i in 0 until legs.length()) {
                val shape = legs.getJSONObject(i).getString("shape")
                val decoded = decodePolyline6(shape)
                if (combined.isNotEmpty() && decoded.isNotEmpty() && combined.last() == decoded.first()) {
                    combined.addAll(decoded.subList(1, decoded.size))
                } else {
                    combined.addAll(decoded)
                }
            }
            if (combined.size < 2) error("Valhalla route too short")
            val summary = tripObj.optJSONObject("summary")
            val distM = (summary?.optDouble("length", 0.0) ?: 0.0) * 1000.0
            val durSec = summary?.optDouble("time", 0.0) ?: 0.0
            return Triple(downsample(combined, maxPoints), distM, durSec)
        }
    }

    private fun fetchAmapRoute(
        waypoints: List<RoutePoint>,
        profile: String,
        key: String,
        alternativeIndex: Int
    ): Triple<List<RoutePoint>, Double, Double> {
        val gcjPts = waypoints.map { p ->
            val (gLat, gLng) = CoordTransform.wgs84ToGcj02(p.latitude, p.longitude)
            gLat to gLng
        }
        val encKey = URLEncoder.encode(key, "UTF-8")
        if (profile == "car") {
            val origin = fmtLngLat(gcjPts.first().second, gcjPts.first().first)
            val dest = fmtLngLat(gcjPts.last().second, gcjPts.last().first)
            val mid = if (gcjPts.size > 2) {
                "&waypoints=" + gcjPts.subList(1, gcjPts.lastIndex)
                    .joinToString(";") { fmtLngLat(it.second, it.first) }
            } else ""
            val url = "https://restapi.amap.com/v3/direction/driving?origin=$origin&destination=$dest$mid&strategy=10&key=$encKey"
            val body = httpGet(url, PLAN_TIMEOUT_MS) ?: error("AMap driving request failed")
            val root = JSONObject(body)
            if (root.optString("status") != "1") error("AMap driving error")
            val paths = root.optJSONObject("route")?.optJSONArray("paths") ?: error("No AMap paths")
            if (paths.length() == 0) error("Empty AMap paths")
            val path = paths.getJSONObject(alternativeIndex.coerceIn(0, paths.length() - 1))
            val pts = decodeAmapSteps(path.getJSONArray("steps"))
            if (pts.size < 2) error("AMap route too short")
            return Triple(
                downsample(pts, PLAN_MAX_POINTS),
                path.optString("distance").toDoubleOrNull() ?: GeoMath.totalDistanceMeters(pts),
                path.optString("duration").toDoubleOrNull() ?: 0.0
            )
        }

        // For foot / bike, chain consecutive waypoint legs cleanly
        val combined = ArrayList<RoutePoint>()
        var totalDist = 0.0
        var totalDur = 0.0
        for (i in 0 until gcjPts.lastIndex) {
            val origin = fmtLngLat(gcjPts[i].second, gcjPts[i].first)
            val dest = fmtLngLat(gcjPts[i + 1].second, gcjPts[i + 1].first)
            val url = if (profile == "bike") {
                "https://restapi.amap.com/v4/direction/bicycling?origin=$origin&destination=$dest&key=$encKey"
            } else {
                "https://restapi.amap.com/v3/direction/walking?origin=$origin&destination=$dest&key=$encKey"
            }
            val body = httpGet(url, PLAN_TIMEOUT_MS) ?: error("AMap $profile leg failed")
            val root = JSONObject(body)
            val path = if (profile == "bike") {
                if (root.optInt("errcode", -1) != 0) error("AMap bike error")
                root.optJSONObject("data")?.optJSONArray("paths")?.optJSONObject(0) ?: error("No AMap bike path")
            } else {
                if (root.optString("status") != "1") error("AMap walk error")
                root.optJSONObject("route")?.optJSONArray("paths")?.optJSONObject(0) ?: error("No AMap walk path")
            }
            val legPts = decodeAmapSteps(path.getJSONArray("steps"))
            if (combined.isNotEmpty() && legPts.isNotEmpty() && combined.last() == legPts.first()) {
                combined.addAll(legPts.subList(1, legPts.size))
            } else {
                combined.addAll(legPts)
            }
            totalDist += path.optDouble("distance", path.optString("distance").toDoubleOrNull() ?: 0.0)
            totalDur += path.optDouble("duration", path.optString("duration").toDoubleOrNull() ?: 0.0)
        }
        if (combined.size < 2) error("AMap $profile route too short")
        return Triple(downsample(combined, PLAN_MAX_POINTS), totalDist, totalDur)
    }

    private fun decodeAmapSteps(steps: JSONArray): List<RoutePoint> {
        val out = ArrayList<RoutePoint>()
        for (i in 0 until steps.length()) {
            val poly = steps.getJSONObject(i).optString("polyline")
            if (poly.isBlank()) continue
            poly.split(';').forEach { pair ->
                val parts = pair.split(',')
                if (parts.size < 2) return@forEach
                val gLng = parts[0].toDoubleOrNull() ?: return@forEach
                val gLat = parts[1].toDoubleOrNull() ?: return@forEach
                val (wLat, wLng) = CoordTransform.gcj02ToWgs84(gLat, gLng)
                val pt = RoutePoint(wLat, wLng)
                if (out.isEmpty() || out.last() != pt) out.add(pt)
            }
        }
        return out
    }

    private fun httpGet(url: String, timeoutMs: Long): String? = runCatching {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json")
            .get()
            .build()
        httpClient(timeoutMs).newCall(req).execute().use { resp ->
            if (resp.isSuccessful) resp.body?.string() else null
        }
    }.getOrNull()

    private fun fmtLngLat(lng: Double, lat: Double): String =
        String.format(Locale.US, "%.6f,%.6f", lng, lat)

    /** Decodes Google/Valhalla encoded polyline with precision 6 (1e-6 degrees). */
    internal fun decodePolyline6(encoded: String): List<RoutePoint> {
        val out = ArrayList<RoutePoint>()
        var index = 0
        var lat = 0L
        var lng = 0L
        val len = encoded.length
        while (index < len) {
            var result = 0L
            var shift = 0
            var b: Int
            do {
                if (index >= len) return out
                b = encoded[index++].code - 63
                result = result or ((b and 0x1F).toLong() shl shift)
                shift += 5
            } while (b >= 0x20)
            val dLat = if ((result and 1L) != 0L) (result shr 1).inv() else (result shr 1)
            lat += dLat

            result = 0L
            shift = 0
            do {
                if (index >= len) return out
                b = encoded[index++].code - 63
                result = result or ((b and 0x1F).toLong() shl shift)
                shift += 5
            } while (b >= 0x20)
            val dLng = if ((result and 1L) != 0L) (result shr 1).inv() else (result shr 1)
            lng += dLng

            out.add(RoutePoint(lat / 1e6, lng / 1e6))
        }
        return out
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

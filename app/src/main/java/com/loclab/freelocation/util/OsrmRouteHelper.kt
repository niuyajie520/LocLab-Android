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

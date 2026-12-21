package com.loclab.freelocation.util

import com.loclab.freelocation.data.model.RoutePoint
import okhttp3.Request
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * 给路线点补真实地形海拔。数据来自 Open-Meteo Elevation API（Copernicus DEM，约 90 m 分辨率，
 * 免费、不用 key，每次最多 100 个坐标）。路线先按距离抽样，查完再按里程插值回每个点。
 * 网络部分失败时返回 null，调用方保持海拔为 0。
 */
object ElevationHelper {

    private const val ENDPOINT = "https://api.open-meteo.com/v1/elevation"
    private const val BATCH = 100
    private const val USER_AGENT = "LocLab-Android"

    /** 一条路线最多查多少个抽样点（3 次请求）。 */
    const val MAX_SAMPLES = 300

    /** 抽样点最小间距；DEM 本身约 90 m，再密没有意义。 */
    const val MIN_SPACING_M = 90.0

    data class Stats(
        val startM: Double,
        val endM: Double,
        val minM: Double,
        val maxM: Double,
        val climbM: Double,
        val descentM: Double,
    )

    /** 查一组坐标的地形海拔（米），顺序与输入一致；任何一批失败返回 null。 */
    fun fetch(coords: List<Pair<Double, Double>>, timeoutMs: Long = 8000): List<Double>? {
        if (coords.isEmpty()) return emptyList()
        val client = TileHttp.client.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()
        val out = ArrayList<Double>(coords.size)
        for (chunk in coords.chunked(BATCH)) {
            val lat = chunk.joinToString(",") { String.format(Locale.US, "%.5f", it.first) }
            val lng = chunk.joinToString(",") { String.format(Locale.US, "%.5f", it.second) }
            val req = Request.Builder()
                .url("$ENDPOINT?latitude=$lat&longitude=$lng")
                .header("User-Agent", USER_AGENT)
                .header("Accept", "application/json")
                .get()
                .build()
            val body = runCatching {
                client.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null }
            }.getOrNull() ?: return null
            val arr = runCatching { JSONObject(body).getJSONArray("elevation") }.getOrNull() ?: return null
            if (arr.length() != chunk.size) return null
            for (i in 0 until arr.length()) {
                val v = arr.optDouble(i, 0.0)
                out.add(if (v.isFinite()) v else 0.0)
            }
        }
        return out
    }

    /** 给整条路线补海拔；失败返回 null。 */
    fun fillRoute(points: List<RoutePoint>): List<RoutePoint>? {
        if (points.isEmpty()) return points
        val idx = sampleIndices(points)
        val elev = fetch(idx.map { points[it].latitude to points[it].longitude }) ?: return null
        return applyElevations(points, idx, smooth(elev))
    }

    /** 单点海拔；失败返回 null。 */
    fun pointElevation(lat: Double, lng: Double): Double? = fetch(listOf(lat to lng), 5000)?.firstOrNull()

    /** 每个点离起点的累计距离（米）。 */
    fun cumulative(points: List<RoutePoint>): DoubleArray {
        val d = DoubleArray(points.size)
        for (i in 1 until points.size) {
            val a = points[i - 1]; val b = points[i]
            d[i] = d[i - 1] + GeoMath.distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)
        }
        return d
    }

    /**
     * 按里程等距抽样，返回点下标（升序、不重复，首尾必在）。间距取 总长/(maxSamples-1) 和 minSpacing 的较大者。
     */
    fun sampleIndices(
        points: List<RoutePoint>,
        maxSamples: Int = MAX_SAMPLES,
        minSpacingM: Double = MIN_SPACING_M,
    ): List<Int> {
        if (points.size <= 2) return points.indices.toList()
        val cum = cumulative(points)
        val total = cum.last()
        val spacing = maxOf(minSpacingM, total / (maxSamples - 1).coerceAtLeast(1))
        val out = ArrayList<Int>()
        out.add(0)
        var next = spacing
        for (i in 1 until points.lastIndex) {
            if (cum[i] >= next) {
                out.add(i)
                while (next <= cum[i]) next += spacing
            }
        }
        out.add(points.lastIndex)
        return out
    }

    /** 抽样点的海拔按里程线性插值到全部点上。 */
    fun applyElevations(points: List<RoutePoint>, idx: List<Int>, elev: List<Double>): List<RoutePoint> {
        require(idx.size == elev.size && idx.isNotEmpty()) { "抽样下标和海拔数量不一致" }
        val cum = cumulative(points)
        var k = 0
        return points.mapIndexed { i, p ->
            while (k + 1 < idx.size && idx[k + 1] <= i) k++
            val alt = if (k + 1 >= idx.size || idx[k] == i) {
                elev[k]
            } else {
                val d0 = cum[idx[k]]; val d1 = cum[idx[k + 1]]
                val f = if (d1 - d0 > 1e-6) ((cum[i] - d0) / (d1 - d0)).coerceIn(0.0, 1.0) else 0.0
                elev[k] + (elev[k + 1] - elev[k]) * f
            }
            p.copy(altitude = alt)
        }
    }

    /** 3 点滑动平均，压掉 DEM 在路边陡坡上的单点跳变；首尾保持原值。 */
    fun smooth(values: List<Double>): List<Double> {
        if (values.size < 3) return values
        return values.indices.map { i ->
            if (i == 0 || i == values.lastIndex) values[i]
            else (values[i - 1] + values[i] * 2 + values[i + 1]) / 4
        }
    }

    /** 起终点、最高最低、累计爬升/下降。小于 threshold 的起伏不计，免得噪声把爬升算多。 */
    fun stats(points: List<RoutePoint>, threshold: Double = 3.0): Stats? {
        if (points.isEmpty()) return null
        var climb = 0.0; var descent = 0.0
        var ref = points[0].altitude
        var min = ref; var max = ref
        for (p in points) {
            val a = p.altitude
            if (a < min) min = a
            if (a > max) max = a
            val diff = a - ref
            if (abs(diff) >= threshold) {
                if (diff > 0) climb += diff else descent -= diff
                ref = a
            }
        }
        return Stats(points.first().altitude, points.last().altitude, min, max, climb, descent)
    }
}

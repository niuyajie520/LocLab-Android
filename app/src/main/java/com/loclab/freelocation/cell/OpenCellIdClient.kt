package com.loclab.freelocation.cell

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * OpenCelliD `cell/getInArea` 在线查询（可选，需要用户自己的 API Key）。
 * 只在后台协程里调用；结果按约 500 m 网格缓存在 [CellTowerResolver] 里，这里不再缓存。
 */
class OpenCellIdClient(
    private val apiKey: String,
    private val baseUrl: String = "https://opencellid.org",
    private val client: OkHttpClient = defaultClient
) {

    sealed class Result {
        data class Ok(val cells: List<CellRecord>) : Result()
        /** [detail]：HTTP 状态码或 API 返回的错误说明，不含 URL 和 Key。 */
        data class Failed(val detail: String) : Result()
    }

    suspend fun query(lat: Double, lng: Double, limit: Int = 12): Result = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) return@withContext Result.Failed("no key")
        if (!CellGeo.isValidCoord(lat, lng)) return@withContext Result.Failed("bad coord")
        val bbox = String.format(
            Locale.US, "%.6f,%.6f,%.6f,%.6f",
            lat - RADIUS_DEG, lng - RADIUS_DEG, lat + RADIUS_DEG, lng + RADIUS_DEG
        )
        val url = "${baseUrl.trimEnd('/')}/cell/getInArea".toHttpUrl().newBuilder()
            .addQueryParameter("key", apiKey)
            .addQueryParameter("BBOX", bbox)
            .addQueryParameter("format", "json")
            .addQueryParameter("limit", limit.coerceIn(1, 50).toString())
            .build()
        try {
            client.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                if (!resp.isSuccessful) return@use Result.Failed("HTTP ${resp.code}")
                parseResponse(resp.body?.string().orEmpty(), lat, lng)
            }
        } catch (e: IOException) {
            Result.Failed(e.javaClass.simpleName)
        }
    }

    companion object {
        /**
         * getInArea 要求 BBOX 面积 ≤ 4 km²。±0.008° 在赤道约 1.78 km × 1.78 km = 3.2 km²，
         * 纬度越高经度方向越窄，面积只会更小。
         */
        const val RADIUS_DEG = 0.008

        internal fun parseResponse(json: String, lat: Double, lng: Double): Result {
            val text = json.trim()
            if (text.isEmpty()) return Result.Ok(emptyList())
            val arr: JSONArray = try {
                if (text.startsWith("[")) {
                    JSONArray(text)
                } else {
                    val root = JSONObject(text)
                    if (root.has("error")) return Result.Failed(root.optString("error").take(80))
                    root.optJSONArray("cells") ?: return Result.Ok(emptyList())
                }
            } catch (e: JSONException) {
                return Result.Failed(e.javaClass.simpleName)
            }
            val out = ArrayList<Pair<Double, CellRecord>>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cLat = o.optDouble("lat", Double.NaN)
                val cLng = o.optDouble("lon", o.optDouble("lng", Double.NaN))
                if (!CellGeo.isValidCoord(cLat, cLng)) continue
                val ci = o.optLong("cellid", o.optLong("cid", 0L))
                val d = CellGeo.haversineMeters(lat, lng, cLat, cLng)
                val unit = o.optInt("unit", o.optInt("pci", -1))
                val rec = CellRecord(
                    radio = o.optString("radio", "LTE").ifBlank { "LTE" },
                    mcc = o.optInt("mcc", 0),
                    mnc = o.optInt("mnc", o.optInt("net", -1)),
                    tac = o.optInt("lac", o.optInt("tac", 0)),
                    ci = ci,
                    pci = if (unit in 1..503) unit else (ci % 504L).toInt(),
                    lat = cLat,
                    lng = cLng,
                    rangeMeters = o.optInt("range", 1000).coerceAtLeast(100),
                    avgSignalDbm = CellGeo.estimateRsrpDbm(d, o.optInt("averageSignalStrength", 0)),
                    source = CellSource.OPENCELLID_API
                )
                if (rec.mcc in 1..999 && rec.mnc >= 0 && rec.usableAsLte) out += d to rec
            }
            return Result.Ok(out.sortedBy { it.first }.map { it.second })
        }

        private val defaultClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .callTimeout(10, TimeUnit.SECONDS)
                .build()
        }
    }
}

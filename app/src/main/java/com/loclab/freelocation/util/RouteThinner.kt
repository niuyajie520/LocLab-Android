package com.loclab.freelocation.util

import com.loclab.freelocation.data.model.RoutePoint

/**
 * 录制真实轨迹时的抽稀：只在离上一个保留点足够远时才记一个点，丢掉精度太差的定位和明显的 GPS 跳点。
 * 纯 JVM，便于单测。不是线程安全的，由录制服务在主线程调用。
 */
class RouteThinner(
    private val minDistanceM: Double = 8.0,
    private val maxAccuracyM: Float = 35f,
    /** 两点之间隐含速度超过它就当作跳点（约 290 km/h）。 */
    private val maxSpeedMps: Double = 80.0
) {
    private val kept = ArrayList<RoutePoint>()
    private var lastKeptTimeMs = 0L
    private var lastRaw: Triple<RoutePoint, Long, Float>? = null

    var distanceM: Double = 0.0
        private set

    val points: List<RoutePoint> get() = kept
    private var firstTime = 0L

    /** 送入一个原始定位；返回 true 表示它被保留。 */
    fun offer(lat: Double, lng: Double, alt: Double, accuracyM: Float, timeMs: Long): Boolean {
        if (!lat.isFinite() || !lng.isFinite() || (lat == 0.0 && lng == 0.0)) return false
        if (accuracyM > maxAccuracyM) return false
        val p = RoutePoint(lat, lng, alt)
        val last = kept.lastOrNull()
        if (last == null) {
            keep(p, timeMs, 0.0)
            firstTime = timeMs
            return true
        }
        val d = GeoMath.distanceMeters(last.latitude, last.longitude, lat, lng)
        val dt = (timeMs - lastKeptTimeMs).coerceAtLeast(1L) / 1000.0
        if (d / dt > maxSpeedMps) return false
        lastRaw = Triple(p, timeMs, accuracyM)
        if (d < minDistanceM) return false
        keep(p, timeMs, d)
        return true
    }

    /** 停止录制：最后一个原始点离上个保留点超过 2 m 就补上，保证终点准确。 */
    fun finish(): List<RoutePoint> {
        val raw = lastRaw
        val last = kept.lastOrNull()
        if (raw != null && last != null && raw.first != last) {
            val d = GeoMath.distanceMeters(last.latitude, last.longitude, raw.first.latitude, raw.first.longitude)
            if (d >= 2.0) keep(raw.first, raw.second, d)
        }
        lastRaw = null
        return kept.toList()
    }

    /** 平均速度（m/s），用作回放这条路线的默认速度。 */
    fun averageSpeedMps(): Float {
        val secs = (lastKeptTimeMs - firstTime) / 1000.0
        if (secs <= 0.0 || distanceM <= 0.0) return 0f
        return (distanceM / secs).toFloat()
    }

    private fun keep(p: RoutePoint, timeMs: Long, d: Double) {
        kept += p
        lastKeptTimeMs = timeMs
        distanceM += d
    }
}

package com.loclab.freelocation.run

import com.loclab.freelocation.data.model.RoutePoint
import com.loclab.freelocation.util.GeoMath
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 跑圈用的轨迹：闭环（操场一圈）或开放折返（去了再回来）。
 *
 * 位置是「沿轨迹累计距离」的纯函数：闭环按圈长取余；折返按 2 倍单程取余、后半段反向走回。
 * 每圈的横向偏移由 [LateralDeviation] 按累计距离算出，和圈长不成整数比，所以每圈都不一样，
 * 但始终不超过设定幅度。
 */
class RunTrack(points: List<RoutePoint>, mode: Mode? = null, closeThresholdM: Double = CLOSE_THRESHOLD_M) {

    enum class Mode { LOOP, OUT_AND_BACK }

    data class Position(
        val lat: Double,
        val lng: Double,
        val alt: Double,
        val bearing: Float,
        /** 已完成的整圈 / 整趟数 */
        val lap: Int,
        /** 本圈进度 0..1 */
        val lapFraction: Double
    )

    val points: List<RoutePoint>
    val mode: Mode
    /** 沿 [points] 的累计距离，points.size 个元素，首元素为 0 */
    private val cumulative: DoubleArray
    /** 单程长度（闭环含首尾闭合段） */
    val legLength: Double
    /** 一圈的长度：闭环 = 单程，折返 = 往返 */
    val lapLength: Double

    init {
        require(points.size >= 2) { "track needs at least 2 points" }
        val gap = GeoMath.distanceMeters(points.first().latitude, points.first().longitude, points.last().latitude, points.last().longitude)
        val autoMode = if (gap <= closeThresholdM && GeoMath.totalDistanceMeters(points) > gap * 4) Mode.LOOP else Mode.OUT_AND_BACK
        this.mode = mode ?: autoMode
        // 闭环但首尾没完全重合：补一段闭合线，跑完一圈正好回到起点
        this.points = if (this.mode == Mode.LOOP && gap > 0.5) points + points.first() else points
        cumulative = DoubleArray(this.points.size)
        for (i in 1 until this.points.size) {
            val a = this.points[i - 1]
            val b = this.points[i]
            cumulative[i] = cumulative[i - 1] + GeoMath.distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)
        }
        legLength = cumulative.last()
        require(legLength >= 1.0) { "track too short" }
        lapLength = if (this.mode == Mode.LOOP) legLength else 2 * legLength
    }

    /** 沿轨迹累计 [distance] 米处（不含横向偏移）。 */
    fun positionAt(distance: Double): Position {
        val d = distance.coerceAtLeast(0.0)
        val lap = (d / lapLength).toInt()
        val inLap = d - lap * lapLength
        val forward = mode == Mode.LOOP || inLap <= legLength
        val along = if (forward) inLap else 2 * legLength - inLap
        val i = segmentIndex(along)
        val a = points[i]
        val b = points[i + 1]
        val segLen = cumulative[i + 1] - cumulative[i]
        val t = if (segLen > 0) ((along - cumulative[i]) / segLen).coerceIn(0.0, 1.0) else 0.0
        val lat = a.latitude + (b.latitude - a.latitude) * t
        val lng = a.longitude + (b.longitude - a.longitude) * t
        val alt = a.altitude + (b.altitude - a.altitude) * t
        var bearing = GeoMath.bearingDegrees(a.latitude, a.longitude, b.latitude, b.longitude)
        if (!forward) bearing = (bearing + 180f) % 360f
        return Position(lat, lng, alt, bearing, lap, inLap / lapLength)
    }

    /**
     * 带横向偏移的位置：向行进方向右侧偏 [offsetM] 米（负数向左）。
     * 偏移方向按前后 [SMOOTH_M] 米的弦算，拐角处平滑转过去，不会因为折线的直角突然横跳；
     * 折返点前后 [SMOOTH_M] 米内偏移收到 0，掉头时不会从路的一侧瞬移到另一侧。
     */
    fun positionAt(distance: Double, offsetM: Double): Position {
        val p = positionAt(distance)
        if (offsetM == 0.0) return p
        var offset = offsetM
        if (mode == Mode.OUT_AND_BACK) {
            val inLap = distance.coerceAtLeast(0.0) % lapLength
            val toTurn = minOf(inLap, abs(inLap - legLength), lapLength - inLap)
            offset *= (toTurn / SMOOTH_M).coerceIn(0.0, 1.0)
            if (offset == 0.0) return p
        }
        val a = positionAt(distance - SMOOTH_M)
        val b = positionAt(distance + SMOOTH_M)
        val chord = GeoMath.distanceMeters(a.lat, a.lng, b.lat, b.lng)
        val heading = if (chord >= 1.0) GeoMath.bearingDegrees(a.lat, a.lng, b.lat, b.lng) else p.bearing
        val rad = Math.toRadians(heading + 90.0)
        val dNorth = offset * cos(rad)
        val dEast = offset * sin(rad)
        val lat = p.lat + dNorth / METERS_PER_DEG_LAT
        val lng = p.lng + dEast / (METERS_PER_DEG_LAT * cos(Math.toRadians(p.lat)).coerceAtLeast(1e-6))
        return p.copy(lat = lat, lng = lng, bearing = heading)
    }

    private fun segmentIndex(along: Double): Int {
        var lo = 0
        var hi = cumulative.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) ushr 1
            if (cumulative[mid] <= along) lo = mid else hi = mid
        }
        return lo.coerceAtMost(points.size - 2)
    }

    companion object {
        /** 首尾相距不超过这么多米视为闭环 */
        const val CLOSE_THRESHOLD_M = 30.0
        /** 横向偏移的平滑半径 */
        const val SMOOTH_M = 4.0
        private const val METERS_PER_DEG_LAT = 111_320.0
    }
}

/**
 * 每圈防重合的横向摆动：按累计距离的平滑噪声，|偏移| ≤ [amplitudeM]。
 * 周期 60~400 米，和 400 米跑道之类的圈长不成整数比，跑 5 圈也不会像素级重合。
 */
class LateralDeviation(seed: Long, val amplitudeM: Double) {
    private val noise = MotionRealism.SmoothNoise(seed xor 0x1A7E4A1L, 60.0, 400.0)

    fun offsetAt(distance: Double): Double = if (amplitudeM <= 0.0) 0.0 else amplitudeM * noise.value(distance)
}

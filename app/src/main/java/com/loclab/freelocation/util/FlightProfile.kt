package com.loclab.freelocation.util

import com.loclab.freelocation.data.model.RoutePoint
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 飞行模式的航迹：机场之间走大圆航线，每个点带海拔和速度倍数（相对巡航速度）。
 * 海拔：机场地面 → 爬升（初段陡、接近巡航高度时变缓）→ 巡航 → 下降（约 3°）→ 落地机场地面。
 * 速度：地面约 280 km/h（起飞/接地），离地越高越快，到巡航高度为巡航速度。
 * 航程太短到不了巡航高度时，在爬升线和下降线的交点改平。
 */
object FlightProfile {

    const val DEFAULT_CRUISE_KMH = 850.0
    const val TAKEOFF_KMH = 280.0

    /** 爬升平均梯度（高度/水平距离，约 3.4°）。 */
    const val CLIMB_GRADIENT = 0.06

    /** 下降平均梯度（约 3°）。 */
    const val DESCENT_GRADIENT = 0.052

    /** 离地这么高之后按巡航速度飞。 */
    private const val FULL_SPEED_AGL_M = 8000.0

    data class Result(
        val points: List<RoutePoint>,
        /** 各航段实际达到的最高高度（米）。 */
        val legCruiseM: List<Double>,
    )

    /** 按航段长度给一个典型巡航高度。 */
    fun defaultCruiseAltitude(legMeters: Double): Double = when {
        legMeters < 150_000 -> 4_500.0
        legMeters < 400_000 -> 7_500.0
        legMeters < 900_000 -> 9_200.0
        else -> 10_700.0
    }

    /**
     * @param airports 起飞、经停、落地机场，altitude 是机场地面海拔（米）
     * @param cruiseAltM 指定巡航高度（米）；null 按每段长度自动取
     * @param cruiseKmh 巡航地速，用来换算速度倍数
     */
    fun build(airports: List<RoutePoint>, cruiseAltM: Double? = null, cruiseKmh: Double = DEFAULT_CRUISE_KMH): Result {
        require(airports.size >= 2) { "飞行至少需要起飞和落地两个机场" }
        val out = ArrayList<RoutePoint>()
        val cruises = ArrayList<Double>()
        for (i in 0 until airports.lastIndex) {
            val a = airports[i]; val b = airports[i + 1]
            val leg = GeoMath.distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)
            val wanted = cruiseAltM ?: defaultCruiseAltitude(leg)
            val c = levelOff(leg, a.altitude, b.altitude, wanted)
            cruises.add(c)
            val n = segmentsFor(leg)
            for (k in 0..n) {
                if (i > 0 && k == 0) continue // 经停机场只保留一次
                val f = k.toDouble() / n
                val (lat, lng) = greatCircle(a.latitude, a.longitude, b.latitude, b.longitude, f)
                val s = leg * f
                val alt = altitudeAt(s, leg, a.altitude, b.altitude, c)
                val ground = if (s < leg / 2) a.altitude else b.altitude
                out.add(RoutePoint(lat, lng, alt, speedFactor(alt - ground, cruiseKmh)))
            }
        }
        return Result(out, cruises)
    }

    /** 实际改平高度：不超过爬升线和下降线的交点，也不低于两端机场。 */
    fun levelOff(legM: Double, g0: Double, g1: Double, wanted: Double): Double {
        val meet = (legM + g0 / CLIMB_GRADIENT + g1 / DESCENT_GRADIENT) / (1 / CLIMB_GRADIENT + 1 / DESCENT_GRADIENT)
        return min(wanted, meet).coerceAtLeast(maxOf(g0, g1))
    }

    /** 航段上离起点 s 米处的海拔。 */
    fun altitudeAt(s: Double, legM: Double, g0: Double, g1: Double, cruise: Double): Double {
        val climbLen = (cruise - g0).coerceAtLeast(0.0) / CLIMB_GRADIENT
        val descLen = (cruise - g1).coerceAtLeast(0.0) / DESCENT_GRADIENT
        return when {
            climbLen > 0 && s < climbLen -> {
                val p = (s / climbLen).coerceIn(0.0, 1.0)
                g0 + (cruise - g0) * (1 - (1 - p).pow(1.6))
            }
            descLen > 0 && s > legM - descLen -> {
                val q = ((legM - s) / descLen).coerceIn(0.0, 1.0)
                g1 + (cruise - g1) * (1 - (1 - q).pow(1.25))
            }
            else -> cruise
        }
    }

    /** 离地 agl 米时的速度，换算成巡航速度的倍数。 */
    fun speedFactor(aglM: Double, cruiseKmh: Double = DEFAULT_CRUISE_KMH): Float {
        val frac = (aglM / FULL_SPEED_AGL_M).coerceIn(0.0, 1.0).pow(0.8)
        val kmh = TAKEOFF_KMH + (cruiseKmh - TAKEOFF_KMH).coerceAtLeast(0.0) * frac
        return (kmh / cruiseKmh).toFloat().coerceIn(0.05f, 1f)
    }

    /** 点距约 200 m–3 km，每段 20–700 个点。 */
    private fun segmentsFor(legM: Double): Int = (legM / (legM / 300).coerceIn(200.0, 3000.0)).toInt().coerceIn(20, 700)

    /** 大圆航线上比例 f 处的点。 */
    fun greatCircle(lat1: Double, lng1: Double, lat2: Double, lng2: Double, f: Double): Pair<Double, Double> {
        val p1 = lat1 * PI / 180; val l1 = lng1 * PI / 180
        val p2 = lat2 * PI / 180; val l2 = lng2 * PI / 180
        val d = 2 * asin(sqrt(sin((p2 - p1) / 2).pow(2) + cos(p1) * cos(p2) * sin((l2 - l1) / 2).pow(2)))
        if (d < 1e-12) return lat1 to lng1
        val a = sin((1 - f) * d) / sin(d)
        val b = sin(f * d) / sin(d)
        val x = a * cos(p1) * cos(l1) + b * cos(p2) * cos(l2)
        val y = a * cos(p1) * sin(l1) + b * cos(p2) * sin(l2)
        val z = a * sin(p1) + b * sin(p2)
        val lat = atan2(z, sqrt(x * x + y * y)) * 180 / PI
        val lng = atan2(y, x) * 180 / PI
        return lat to lng
    }
}

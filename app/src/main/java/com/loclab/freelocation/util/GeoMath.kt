package com.loclab.freelocation.util

import com.loclab.freelocation.data.model.RoutePoint
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

object GeoMath {
    private const val EARTH_RADIUS_METERS = 6_371_000.0

    fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = (lat2 - lat1) * PI / 180.0
        val dLng = (lng2 - lng1) * PI / 180.0
        val rLat1 = lat1 * PI / 180.0
        val rLat2 = lat2 * PI / 180.0
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(rLat1) * cos(rLat2) * sin(dLng / 2) * sin(dLng / 2)
        val c = 2 * atan2(sqrt(a), sqrt(1 - a))
        return EARTH_RADIUS_METERS * c
    }

    fun bearingDegrees(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val rLat1 = lat1 * PI / 180.0
        val rLat2 = lat2 * PI / 180.0
        val dLng = (lng2 - lng1) * PI / 180.0
        val y = sin(dLng) * cos(rLat2)
        val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLng)
        val deg = atan2(y, x) * 180.0 / PI
        return ((deg + 360.0) % 360.0).toFloat()
    }

    fun movePoint(lat: Double, lng: Double, bearingDeg: Double, distanceMeters: Double): RoutePoint {
        val angularDist = distanceMeters / EARTH_RADIUS_METERS
        val brng = bearingDeg * PI / 180.0
        val rLat1 = lat * PI / 180.0
        val rLng1 = lng * PI / 180.0

        val rLat2 = asin(
            sin(rLat1) * cos(angularDist) + cos(rLat1) * sin(angularDist) * cos(brng)
        )
        val rLng2 = rLng1 + atan2(
            sin(brng) * sin(angularDist) * cos(rLat1),
            cos(angularDist) - sin(rLat1) * sin(rLat2)
        )
        return RoutePoint(rLat2 * 180.0 / PI, ((rLng2 * 180.0 / PI + 540.0) % 360.0) - 180.0)
    }

    fun totalDistanceMeters(points: List<RoutePoint>): Double {
        if (points.size < 2) return 0.0
        var sum = 0.0
        for (i in 0 until points.lastIndex) {
            sum += distanceMeters(points[i].latitude, points[i].longitude, points[i + 1].latitude, points[i + 1].longitude)
        }
        return sum
    }

    data class InterpolatedPoint(
        val point: RoutePoint,
        val bearingDeg: Float,
        val finished: Boolean,
        val turnAngleDeg: Float = 0f
    )

    private fun angularDiffDeg(a: Float, b: Float): Float {
        val diff = abs(a - b) % 360f
        return if (diff > 180f) 360f - diff else diff
    }

    private fun cornerFactor(turnAngleDeg: Float): Float = when {
        turnAngleDeg <= 20f -> 1.0f
        turnAngleDeg >= 100f -> 0.45f
        else -> 1.0f - ((turnAngleDeg - 20f) / 80f) * 0.55f
    }

    /**
     * 「弯道加权长度」K：路线模拟在弯道前 30 m、弯后 15 m 会按 cornerFactor 减速，
     * 所以以基准速度 v 跑完全程约需 K / v 秒（速度的正弦波动均值为 1）。
     * 要在 T 秒内跑完，基准速度取 K / T。区间划分与 interpolateAlongRoute 保持一致。
     */
    fun cornerWeightedLength(points: List<RoutePoint>): Double {
        if (points.size < 2) return 0.0
        var total = 0.0
        for (i in 0 until points.lastIndex) {
            val a = points[i]
            val b = points[i + 1]
            val segLen = distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)
            if (segLen <= 0.001) continue
            // 飞行路线每段有速度倍数，基准速度 v 下这段实际以 v·factor 前进
            val segFactor = ((a.speedFactor + b.speedFactor) / 2f).toDouble().coerceAtLeast(0.05)
            val brng = bearingDegrees(a.latitude, a.longitude, b.latitude, b.longitude)
            val outAngle = if (i + 1 < points.lastIndex) {
                val c = points[i + 2]
                angularDiffDeg(brng, bearingDegrees(b.latitude, b.longitude, c.latitude, c.longitude))
            } else null
            val inAngle = if (i > 0) {
                val p = points[i - 1]
                angularDiffDeg(bearingDegrees(p.latitude, p.longitude, a.latitude, a.longitude), brng)
            } else null
            val inEnd = if (inAngle != null) minOf(15.0, segLen) else 0.0
            val outStart = if (outAngle != null) maxOf(0.0, segLen - 30.0) else segLen
            val cuts = listOf(0.0, inEnd, outStart, segLen).distinct().sorted()
            for (k in 0 until cuts.lastIndex) {
                val len = cuts[k + 1] - cuts[k]
                if (len <= 0.0) continue
                val mid = (cuts[k] + cuts[k + 1]) / 2
                var angle = 0f
                if (inAngle != null && mid <= inEnd) angle = maxOf(angle, inAngle)
                if (outAngle != null && mid >= outStart) angle = maxOf(angle, outAngle)
                total += len / cornerFactor(angle) / segFactor
            }
        }
        return total
    }

    fun effectiveSpeedMps(baseSpeedMps: Float, turnAngleDeg: Float, phaseRadians: Double): Float {
        val factor = cornerFactor(turnAngleDeg)
        val variance = 1.0 + 0.08 * sin(phaseRadians) + 0.04 * cos(phaseRadians * 2.3)
        return (baseSpeedMps * factor * variance).toFloat().coerceAtLeast(0.4f)
    }

    class CorrelatedDrift(private val rho: Double = 0.78) {
        private var dxMeters: Double = 0.0
        private var dyMeters: Double = 0.0

        fun reset() {
            dxMeters = 0.0
            dyMeters = 0.0
        }

        fun nextOffsetLatLng(
            lat: Double,
            maxRadiusMeters: Double,
            rng: Random = Random.Default
        ): Pair<Double, Double> {
            val radius = maxRadiusMeters.coerceAtLeast(0.0)
            if (radius <= 0.0) return 0.0 to 0.0

            val sigma = radius * 0.35
            val stepScale = sqrt((1.0 - rho * rho).coerceAtLeast(0.0)) * sigma
            val nx = ((rng.nextDouble(-1.0, 1.0) + rng.nextDouble(-1.0, 1.0) + rng.nextDouble(-1.0, 1.0)) / sqrt(3.0))
            val ny = ((rng.nextDouble(-1.0, 1.0) + rng.nextDouble(-1.0, 1.0) + rng.nextDouble(-1.0, 1.0)) / sqrt(3.0))
            dxMeters = rho * dxMeters + stepScale * nx
            dyMeters = rho * dyMeters + stepScale * ny

            val dist = sqrt(dxMeters * dxMeters + dyMeters * dyMeters)
            if (dist > radius && dist > 0.0) {
                val scale = radius / dist
                dxMeters *= scale
                dyMeters *= scale
            }

            val dLat = dyMeters / 111_320.0
            val cosLat = cos(lat * PI / 180.0).coerceAtLeast(0.01)
            val dLng = dxMeters / (111_320.0 * cosLat)
            return dLat to dLng
        }
    }

    fun interpolateAlongRoute(points: List<RoutePoint>, distanceMeters: Double): InterpolatedPoint {
        if (points.isEmpty()) return InterpolatedPoint(RoutePoint(0.0, 0.0), 0f, true)
        if (points.size == 1) return InterpolatedPoint(points[0], 0f, true)
        if (distanceMeters <= 0.0) {
            return InterpolatedPoint(
                points[0],
                bearingDegrees(points[0].latitude, points[0].longitude, points[1].latitude, points[1].longitude),
                false,
                0f
            )
        }

        var remaining = distanceMeters
        for (i in 0 until points.lastIndex) {
            val a = points[i]
            val b = points[i + 1]
            val segLen = distanceMeters(a.latitude, a.longitude, b.latitude, b.longitude)
            val brng = bearingDegrees(a.latitude, a.longitude, b.latitude, b.longitude)
            if (segLen <= 0.001) continue
            if (remaining <= segLen) {
                val frac = remaining / segLen
                val lat = a.latitude + (b.latitude - a.latitude) * frac
                val lng = a.longitude + (b.longitude - a.longitude) * frac
                val alt = a.altitude + (b.altitude - a.altitude) * frac
                val sf = a.speedFactor + (b.speedFactor - a.speedFactor) * frac.toFloat()
                var turnAngle = 0f
                val distToNextVertex = segLen - remaining
                if (i + 1 < points.lastIndex && distToNextVertex <= 30.0) {
                    val c = points[i + 2]
                    val nextBrng = bearingDegrees(b.latitude, b.longitude, c.latitude, c.longitude)
                    turnAngle = maxOf(turnAngle, angularDiffDeg(brng, nextBrng))
                }
                if (i > 0 && remaining <= 15.0) {
                    val p = points[i - 1]
                    val prevBrng = bearingDegrees(p.latitude, p.longitude, a.latitude, a.longitude)
                    turnAngle = maxOf(turnAngle, angularDiffDeg(prevBrng, brng))
                }
                return InterpolatedPoint(RoutePoint(lat, lng, alt, sf), brng, false, turnAngle)
            }
            remaining -= segLen
        }

        val last = points.last()
        val prev = points[points.lastIndex - 1]
        return InterpolatedPoint(
            last,
            bearingDegrees(prev.latitude, prev.longitude, last.latitude, last.longitude),
            true,
            0f
        )
    }
}

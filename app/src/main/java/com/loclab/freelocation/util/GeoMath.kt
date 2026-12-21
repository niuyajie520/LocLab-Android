package com.loclab.freelocation.util

import com.loclab.freelocation.data.model.RoutePoint
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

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

    data class InterpolatedPoint(val point: RoutePoint, val bearingDeg: Float, val finished: Boolean)

    fun interpolateAlongRoute(points: List<RoutePoint>, distanceMeters: Double): InterpolatedPoint {
        if (points.isEmpty()) return InterpolatedPoint(RoutePoint(0.0, 0.0), 0f, true)
        if (points.size == 1) return InterpolatedPoint(points[0], 0f, true)
        if (distanceMeters <= 0.0) {
            return InterpolatedPoint(
                points[0],
                bearingDegrees(points[0].latitude, points[0].longitude, points[1].latitude, points[1].longitude),
                false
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
                return InterpolatedPoint(RoutePoint(lat, lng), brng, false)
            }
            remaining -= segLen
        }

        val last = points.last()
        val prev = points[points.lastIndex - 1]
        return InterpolatedPoint(
            last,
            bearingDegrees(prev.latitude, prev.longitude, last.latitude, last.longitude),
            true
        )
    }
}

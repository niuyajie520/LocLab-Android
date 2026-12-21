package com.loclab.freelocation.util

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

enum class CoordSystem(val prefValue: String, val label: String) {
    WGS84("wgs84", "WGS-84"),
    GCJ02("gcj02", "GCJ-02"),
    BD09("bd09", "BD-09");

    companion object {
        fun fromPref(value: String?): CoordSystem = when (value?.lowercase()) {
            "gcj02", "gcj-02" -> GCJ02
            "bd09", "bd-09" -> BD09
            else -> WGS84
        }
    }
}

/**
 * Pure Kotlin coordinate system transformations between WGS-84, GCJ-02, and BD-09.
 * Coordinates outside mainland China are returned unchanged for WGS-84 <-> GCJ-02.
 */
object CoordTransform {

    private const val A = 6378245.0
    private const val EE = 0.00669342162296594323
    private const val X_PI = PI * 3000.0 / 180.0

    fun isInChina(lat: Double, lng: Double): Boolean {
        return lng in 72.004..137.8347 && lat in 0.8293..55.8271
    }

    fun wgs84ToGcj02(lat: Double, lng: Double): Pair<Double, Double> {
        if (!isInChina(lat, lng)) return lat to lng
        val (dLat, dLng) = delta(lat, lng)
        return (lat + dLat) to (lng + dLng)
    }

    fun gcj02ToWgs84(lat: Double, lng: Double): Pair<Double, Double> {
        if (!isInChina(lat, lng)) return lat to lng
        // Fixed-point iterative inversion converges to < 1e-8 deg in ~3 iterations.
        var wLat = lat
        var wLng = lng
        for (i in 0 until 8) {
            val (gLat, gLng) = wgs84ToGcj02(wLat, wLng)
            val errLat = gLat - lat
            val errLng = gLng - lng
            wLat -= errLat
            wLng -= errLng
            if (abs(errLat) < 1e-8 && abs(errLng) < 1e-8) break
        }
        return wLat to wLng
    }

    fun gcj02ToBd09(lat: Double, lng: Double): Pair<Double, Double> {
        val z = sqrt(lng * lng + lat * lat) + 0.00002 * sin(lat * X_PI)
        val theta = atan2(lat, lng) + 0.000003 * cos(lng * X_PI)
        val bdLng = z * cos(theta) + 0.0065
        val bdLat = z * sin(theta) + 0.006
        return bdLat to bdLng
    }

    fun bd09ToGcj02(lat: Double, lng: Double): Pair<Double, Double> {
        val x = lng - 0.0065
        val y = lat - 0.006
        val z = sqrt(x * x + y * y) - 0.00002 * sin(y * X_PI)
        val theta = atan2(y, x) - 0.000003 * cos(x * X_PI)
        val gLng = z * cos(theta)
        val gLat = z * sin(theta)
        return gLat to gLng
    }

    fun wgs84ToBd09(lat: Double, lng: Double): Pair<Double, Double> {
        val (gLat, gLng) = wgs84ToGcj02(lat, lng)
        return gcj02ToBd09(gLat, gLng)
    }

    fun bd09ToWgs84(lat: Double, lng: Double): Pair<Double, Double> {
        val (gLat, gLng) = bd09ToGcj02(lat, lng)
        return gcj02ToWgs84(gLat, gLng)
    }

    fun toWgs84(lat: Double, lng: Double, from: CoordSystem): Pair<Double, Double> = when (from) {
        CoordSystem.WGS84 -> lat to lng
        CoordSystem.GCJ02 -> gcj02ToWgs84(lat, lng)
        CoordSystem.BD09 -> bd09ToWgs84(lat, lng)
    }

    fun fromWgs84(lat: Double, lng: Double, to: CoordSystem): Pair<Double, Double> = when (to) {
        CoordSystem.WGS84 -> lat to lng
        CoordSystem.GCJ02 -> wgs84ToGcj02(lat, lng)
        CoordSystem.BD09 -> wgs84ToBd09(lat, lng)
    }

    private fun delta(lat: Double, lng: Double): Pair<Double, Double> {
        var dLat = transformLat(lng - 105.0, lat - 35.0)
        var dLng = transformLng(lng - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * PI
        var magic = sin(radLat)
        magic = 1.0 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        dLat = (dLat * 180.0) / ((A * (1.0 - EE)) / (magic * sqrtMagic) * PI)
        dLng = (dLng * 180.0) / (A / sqrtMagic * cos(radLat) * PI)
        return dLat to dLng
    }

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * PI) + 40.0 * sin(y / 3.0 * PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * PI) + 320.0 * sin(y * PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLng(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * PI) + 20.0 * sin(2.0 * x * PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * PI) + 40.0 * sin(x / 3.0 * PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * PI) + 300.0 * sin(x / 30.0 * PI)) * 2.0 / 3.0
        return ret
    }
}

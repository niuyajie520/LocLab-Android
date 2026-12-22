package com.loclab.freelocation.cell

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

enum class CellSource { OFFLINE_DB, OPENCELLID_API }

/** 一座真实基站（OpenCelliD 数据）。[ci] 是 28 位 LTE ECI。 */
data class CellRecord(
    val radio: String,
    val mcc: Int,
    val mnc: Int,
    val tac: Int,
    val ci: Long,
    val pci: Int,
    val lat: Double,
    val lng: Double,
    val rangeMeters: Int = 1000,
    /** 数据集里的平均信号（dBm），没有时为 0。 */
    val avgSignalDbm: Int = 0,
    val source: CellSource
) {
    /** Hook 端构造的是 CellInfoLte：只要 LTE、CI 在 28 位内、TAC 在 16 位内。 */
    val usableAsLte: Boolean
        get() = radio.equals("LTE", ignoreCase = true) && ci in 1L..0x0FFFFFFFL && tac in 1..0xFFFF
}

interface CellLookupIndex {
    /** 以 (lat, lng) 为中心、边长 2×[radiusDeg] 的方框里最近的 [limit] 个基站，近的在前。 */
    fun findNearest(lat: Double, lng: Double, radiusDeg: Double = 0.015, limit: Int = 6): List<CellRecord>
}

object CellGeo {
    private const val EARTH_RADIUS_M = 6_371_000.0

    fun haversineMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val s1 = sin(dLat / 2)
        val s2 = sin(dLng / 2)
        val a = s1 * s1 + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * s2 * s2
        return 2.0 * EARTH_RADIUS_M * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
    }

    /** 数据集没有信号值时按距离估一个合理的 LTE RSRP。 */
    fun estimateRsrpDbm(distanceMeters: Double, datasetDbm: Int = 0): Int {
        if (datasetDbm in -140..-44) return datasetDbm
        val d = distanceMeters.coerceIn(50.0, 10_000.0)
        return (-68.0 - 18.0 * log10(d / 100.0)).roundToInt().coerceIn(-120, -55)
    }

    /** LTE 时间提前量：1 TA ≈ 78.12 m。 */
    fun timingAdvance(distanceMeters: Double): Int = (distanceMeters / 78.12).toInt().coerceIn(0, 1282)

    fun isValidCoord(lat: Double, lng: Double): Boolean =
        lat.isFinite() && lng.isFinite() && lat in -90.0..90.0 && lng in -180.0..180.0
}

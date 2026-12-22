package com.loclab.freelocation.env

import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.store.SnapshotCodec
import com.loclab.freelocation.util.GeoMath

/**
 * 当前「套用中」的环境快照。模拟引擎每次同步桥接配置都会读它，所以常驻内存、预先编码好，
 * 不在同步路径上查数据库。只有模拟位置在快照附近 [MATCH_RADIUS_M] 内时才注入快照里的
 * Wi‑Fi/基站/蓝牙；走远了（比如路线跑出去）就回到原来的行为（清空真实 Wi‑Fi、按坐标合成基站）。
 */
object ActiveEnvironment {

    const val MATCH_RADIUS_M = 3_000.0

    /** 写进桥接文件的编码结果；三个字段都是 [SnapshotCodec] 的 JSON 数组。 */
    data class Payload(val id: Long, val wifiJson: String, val cellJson: String, val btJson: String)

    @Volatile
    private var current: EnvironmentSnapshot? = null

    @Volatile
    private var payload: Payload? = null

    fun get(): EnvironmentSnapshot? = current

    fun set(snapshot: EnvironmentSnapshot?) {
        current = snapshot
        payload = snapshot?.let {
            Payload(
                id = it.id,
                wifiJson = SnapshotCodec.encodeWifi(it.wifi),
                cellJson = SnapshotCodec.encodeCells(it.cells),
                btJson = SnapshotCodec.encodeBluetooth(it.bluetooth)
            )
        }
    }

    /** 模拟位置 ([lat], [lng]) 该注入的快照；没有套用快照或离得太远返回 null。 */
    fun payloadFor(lat: Double, lng: Double): Payload? {
        val snap = current ?: return null
        val p = payload ?: return null
        return if (isNear(snap.latitude, snap.longitude, lat, lng)) p else null
    }

    fun isNear(snapLat: Double, snapLng: Double, lat: Double, lng: Double, radiusM: Double = MATCH_RADIUS_M): Boolean =
        GeoMath.distanceMeters(snapLat, snapLng, lat, lng) <= radiusM
}

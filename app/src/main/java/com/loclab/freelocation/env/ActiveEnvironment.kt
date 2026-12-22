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

    /** 校园跑沿途绑定的快照：模拟位置在某个快照 [BOUND_RADIUS_M] 内时用离得最近的那个。 */
    const val BOUND_RADIUS_M = 50.0

    /** 写进桥接文件的编码结果；三个字段都是 [SnapshotCodec] 的 JSON 数组。 */
    data class Payload(val id: Long, val wifiJson: String, val cellJson: String, val btJson: String)

    @Volatile
    private var current: EnvironmentSnapshot? = null

    @Volatile
    private var payload: Payload? = null

    @Volatile
    private var bound: List<Pair<EnvironmentSnapshot, Payload>> = emptyList()

    fun get(): EnvironmentSnapshot? = current

    fun set(snapshot: EnvironmentSnapshot?) {
        current = snapshot
        payload = snapshot?.let { encode(it) }
    }

    /** 校园跑开始时绑定沿途快照，结束时传空列表解绑。 */
    fun bind(snapshots: List<EnvironmentSnapshot>) {
        bound = snapshots.map { it to encode(it) }
    }

    fun boundCount(): Int = bound.size

    private fun encode(it: EnvironmentSnapshot) = Payload(
        id = it.id,
        wifiJson = SnapshotCodec.encodeWifi(it.wifi),
        cellJson = SnapshotCodec.encodeCells(it.cells),
        btJson = SnapshotCodec.encodeBluetooth(it.bluetooth)
    )

    /**
     * 模拟位置 ([lat], [lng]) 该注入的快照：先找 [BOUND_RADIUS_M] 内最近的绑定快照，
     * 再看套用中的快照是否在 [MATCH_RADIUS_M] 内；都没有返回 null。
     */
    fun payloadFor(lat: Double, lng: Double): Payload? {
        var best: Payload? = null
        var bestD = BOUND_RADIUS_M
        for ((snap, p) in bound) {
            val d = GeoMath.distanceMeters(snap.latitude, snap.longitude, lat, lng)
            if (d <= bestD) {
                bestD = d
                best = p
            }
        }
        if (best != null) return best
        val snap = current ?: return null
        val p = payload ?: return null
        return if (isNear(snap.latitude, snap.longitude, lat, lng)) p else null
    }

    fun isNear(snapLat: Double, snapLng: Double, lat: Double, lng: Double, radiusM: Double = MATCH_RADIUS_M): Boolean =
        GeoMath.distanceMeters(snapLat, snapLng, lat, lng) <= radiusM
}

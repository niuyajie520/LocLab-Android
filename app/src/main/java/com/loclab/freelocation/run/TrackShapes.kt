package com.loclab.freelocation.run

import com.loclab.freelocation.data.model.RoutePoint
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** 常见跑道形状，作为「地图画一圈」的起点，之后可以在路线编辑里再调。 */
object TrackShapes {

    /** 标准 400 米跑道第一道计量线：两条 84.39 米直道 + 两个半径 36.8 米（内沿 36.5 米外 0.3 米）的弯道 */
    const val STRAIGHT_M = 84.39
    const val RADIUS_M = 36.8

    /**
     * 以 ([centerLat], [centerLng]) 为中心、直道朝 [bearingDeg] 方向的标准跑道，逆时针一圈，首尾相同。
     * 弯道每 10° 一个点，共约 40 个点。
     */
    fun standard400(centerLat: Double, centerLng: Double, bearingDeg: Double = 90.0): List<RoutePoint> {
        // 局部坐标：x 沿直道，y 垂直；先生成，再旋转到 bearing，再换成经纬度
        val local = ArrayList<Pair<Double, Double>>()
        val half = STRAIGHT_M / 2
        // 下直道（y = -R），从左到右
        local += -half to -RADIUS_M
        local += half to -RADIUS_M
        // 右弯道：圆心 (half, 0)，角度 -90° → 90°
        for (deg in -80..80 step 10) {
            val a = deg * PI / 180
            local += (half + RADIUS_M * cos(a)) to (RADIUS_M * sin(a))
        }
        // 上直道，从右到左
        local += half to RADIUS_M
        local += -half to RADIUS_M
        // 左弯道：圆心 (-half, 0)，角度 90° → 270°
        for (deg in 100..260 step 10) {
            val a = deg * PI / 180
            local += (-half + RADIUS_M * cos(a)) to (RADIUS_M * sin(a))
        }
        local += -half to -RADIUS_M

        // x 轴（直道方向）指向 bearing：东 = sin(b)，北 = cos(b)
        val b = bearingDeg * PI / 180
        val ex = sin(b)
        val nx = cos(b)
        // y 轴（左侧）= x 轴逆时针转 90°
        val ey = -nx
        val ny = ex
        val mPerDegLat = 111_320.0
        val mPerDegLng = 111_320.0 * cos(centerLat * PI / 180).coerceAtLeast(1e-6)
        return local.map { (x, y) ->
            val east = x * ex + y * ey
            val north = x * nx + y * ny
            RoutePoint(centerLat + north / mPerDegLat, centerLng + east / mPerDegLng)
        }
    }
}

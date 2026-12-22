package com.loclab.freelocation.run

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Real-time physical gravity / orientation tracker inspired by 3.1.5 `linked_motion`.
 *
 * Tracks the phone's actual gravity unit vector via exponential low-pass filtering (or directly
 * from `TYPE_GRAVITY` / `TYPE_ROTATION_VECTOR` quaternion) and builds an orthonormal device basis
 * so synthetic walking/running gait waveforms align seamlessly with however the phone is held
 * (flat on a desk, tilted in hand, inverted in pocket, or any arbitrary 3D angle).
 *
 * Zero heap allocation on hot sensor paths.
 */
class PoseGravityAligner(
    private val staleAfterMs: Long = 10_000L,
    private val lpfAlpha: Float = 0.12f
) {
    @Volatile private var gx = 0f
    @Volatile private var gy = 0f
    @Volatile private var gz = 1f
    @Volatile private var lastObservedMs = 0L
    @Volatile private var initialized = false

    fun observeAccel(ax: Float, ay: Float, az: Float, nowMs: Long = System.currentTimeMillis()) {
        val mag = sqrt(ax * ax + ay * ay + az * az)
        if (!mag.isFinite() || mag < 1.0f) return
        updateFiltered(ax / mag, ay / mag, az / mag, nowMs)
    }

    fun observeGravity(x: Float, y: Float, z: Float, nowMs: Long = System.currentTimeMillis()) {
        val mag = sqrt(x * x + y * y + z * z)
        if (!mag.isFinite() || mag < 1.0f) return
        updateFiltered(x / mag, y / mag, z / mag, nowMs)
    }

    /** Updates gravity direction in device frame from a unit rotation-vector quaternion `(qx, qy, qz, qw)`. */
    fun observeQuaternion(
        qx: Float,
        qy: Float,
        qz: Float,
        qw: Float,
        nowMs: Long = System.currentTimeMillis()
    ) {
        val norm = sqrt(qx * qx + qy * qy + qz * qz + qw * qw)
        if (!norm.isFinite() || norm < 1e-4f) return
        val x = qx / norm
        val y = qy / norm
        val z = qz / norm
        val w = qw / norm
        // World +Z (0, 0, 1) transformed by R^T into device frame = 3rd row of R
        val devGx = 2f * (x * z - w * y)
        val devGy = 2f * (y * z + w * x)
        val devGz = 1f - 2f * (x * x + y * y)
        observeGravity(devGx, devGy, devGz, nowMs)
    }

    fun hasFreshPose(nowMs: Long = System.currentTimeMillis()): Boolean =
        initialized && (nowMs - lastObservedMs) in 0..staleAfterMs

    fun currentGravityUnit(out: FloatArray, nowMs: Long = System.currentTimeMillis()) {
        if (out.size < 3) return
        if (hasFreshPose(nowMs)) {
            out[0] = gx
            out[1] = gy
            out[2] = gz
        } else {
            out[0] = 0f
            out[1] = 0f
            out[2] = 1f
        }
    }

    /**
     * Rotates world-gait acceleration `(latAccel, fwdAccel, vertAccel)` into the device's
     * physical coordinate frame aligned with the tracked gravity vector. Writes in-place into [out].
     */
    fun rotateGaitIntoDeviceFrame(
        out: FloatArray,
        latAccel: Float,
        fwdAccel: Float,
        vertAccel: Float,
        includeGravity: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ) {
        if (out.size < 3) return
        val fresh = hasFreshPose(nowMs)
        val zx = if (fresh) gx else 0f
        val zy = if (fresh) gy else 0f
        val zz = if (fresh) gz else 1f

        val rx: Float
        val ry: Float
        val rz: Float
        if (abs(zx) < 0.85f) {
            rx = 1f; ry = 0f; rz = 0f
        } else {
            rx = 0f; ry = 1f; rz = 0f
        }

        // xHat = normalize(ref × zHat)
        var xx = ry * zz - rz * zy
        var xy = rz * zx - rx * zz
        var xz = rx * zy - ry * zx
        val xLen = sqrt(xx * xx + xy * xy + xz * xz).coerceAtLeast(1e-5f)
        xx /= xLen; xy /= xLen; xz /= xLen

        // yHat = zHat × xHat (already unit length)
        val yx = zy * xz - zz * xy
        val yy = zz * xx - zx * xz
        val yz = zx * xy - zy * xx

        val totalVert = (if (includeGravity) GRAVITY else 0f) + vertAccel

        out[0] = latAccel * xx + fwdAccel * yx + totalVert * zx
        out[1] = latAccel * xy + fwdAccel * yy + totalVert * zy
        out[2] = latAccel * xz + fwdAccel * yz + totalVert * zz
    }

    /**
     * Projects dynamic gait acceleration `(latAccel, fwdAccel, vertAccel)` into the device's
     * observed physical gravity frame and **adds** it into [out] without allocating.
     * Returns `false` if [out] is too short or no fresh pose has been observed yet.
     */
    fun addDynamicInto(
        out: FloatArray,
        latAccel: Float,
        fwdAccel: Float,
        vertAccel: Float,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (out.size < 3 || !hasFreshPose(nowMs)) return false
        val zx = gx
        val zy = gy
        val zz = gz

        val rx: Float
        val ry: Float
        val rz: Float
        if (abs(zx) < 0.85f) {
            rx = 1f; ry = 0f; rz = 0f
        } else {
            rx = 0f; ry = 1f; rz = 0f
        }

        var xx = ry * zz - rz * zy
        var xy = rz * zx - rx * zz
        var xz = rx * zy - ry * zx
        val xLen = sqrt(xx * xx + xy * xy + xz * xz).coerceAtLeast(1e-5f)
        xx /= xLen; xy /= xLen; xz /= xLen

        val yx = zy * xz - zz * xy
        val yy = zz * xx - zx * xz
        val yz = zx * xy - zy * xx

        out[0] += latAccel * xx + fwdAccel * yx + vertAccel * zx
        out[1] += latAccel * xy + fwdAccel * yy + vertAccel * zy
        out[2] += latAccel * xz + fwdAccel * yz + vertAccel * zz
        return true
    }

    fun reset() {
        gx = 0f; gy = 0f; gz = 1f
        lastObservedMs = 0L
        initialized = false
    }

    private fun updateFiltered(nx: Float, ny: Float, nz: Float, nowMs: Long) {
        if (!initialized || (nowMs - lastObservedMs) > staleAfterMs) {
            gx = nx; gy = ny; gz = nz
            initialized = true
        } else {
            val a = lpfAlpha
            val bx = gx * (1f - a) + nx * a
            val by = gy * (1f - a) + ny * a
            val bz = gz * (1f - a) + nz * a
            val len = sqrt(bx * bx + by * by + bz * bz).coerceAtLeast(1e-5f)
            gx = bx / len
            gy = by / len
            gz = bz / len
        }
        lastObservedMs = nowMs
    }

    companion object {
        const val GRAVITY = 9.80665f
    }
}

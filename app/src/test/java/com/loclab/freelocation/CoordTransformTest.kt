package com.loclab.freelocation

import com.loclab.freelocation.util.CoordSystem
import com.loclab.freelocation.util.CoordTransform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CoordTransformTest {

    @Test
    fun chinaRoundTripGcj02AndBd09() {
        val points = listOf(
            31.2304 to 121.4737, // Shanghai
            39.9042 to 116.4074  // Beijing
        )
        for ((lat, lng) in points) {
            assertTrue(CoordTransform.isInChina(lat, lng))

            val (gLat, gLng) = CoordTransform.wgs84ToGcj02(lat, lng)
            assertTrue(abs(gLat - lat) > 0.0001 || abs(gLng - lng) > 0.0001)
            val (backLat, backLng) = CoordTransform.gcj02ToWgs84(gLat, gLng)
            assertEquals(lat, backLat, 1e-5)
            assertEquals(lng, backLng, 1e-5)

            val (bLat, bLng) = CoordTransform.wgs84ToBd09(lat, lng)
            assertTrue(abs(bLat - gLat) > 0.0001 || abs(bLng - gLng) > 0.0001)
            val (backBdLat, backBdLng) = CoordTransform.bd09ToWgs84(bLat, bLng)
            assertEquals(lat, backBdLat, 2e-5)
            assertEquals(lng, backBdLng, 2e-5)

            val (viaToLat, viaToLng) = CoordTransform.toWgs84(bLat, bLng, CoordSystem.BD09)
            assertEquals(lat, viaToLat, 2e-5)
            assertEquals(lng, viaToLng, 2e-5)
        }
    }

    @Test
    fun outsideChinaIsIdentity() {
        val outside = listOf(
            51.5074 to -0.1278, // London
            40.7128 to -74.0060 // New York
        )
        for ((lat, lng) in outside) {
            assertFalse(CoordTransform.isInChina(lat, lng))
            val (gLat, gLng) = CoordTransform.wgs84ToGcj02(lat, lng)
            assertEquals(lat, gLat, 0.0)
            assertEquals(lng, gLng, 0.0)
            val (backLat, backLng) = CoordTransform.gcj02ToWgs84(lat, lng)
            assertEquals(lat, backLat, 0.0)
            assertEquals(lng, backLng, 0.0)
        }
    }
}

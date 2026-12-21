package com.loclab.freelocation

import com.loclab.freelocation.data.parser.CoordinateParser
import com.loclab.freelocation.util.CoordSystem
import com.loclab.freelocation.util.CoordTransform
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class CoordinateParserCoordSysTest {

    @Test
    fun explicitCoordSystemConvertsToWgs84() {
        val (expectedGcjLat, expectedGcjLng) = CoordTransform.toWgs84(31.2304, 121.4737, CoordSystem.GCJ02)
        val gcj = CoordinateParser.parse("31.2304,121.4737", CoordSystem.GCJ02)
        assertNotNull(gcj)
        assertEquals(expectedGcjLat, gcj!!.latitude, 1e-6)
        assertEquals(expectedGcjLng, gcj.longitude, 1e-6)

        val (expectedBdLat, expectedBdLng) = CoordTransform.toWgs84(31.2304, 121.4737, CoordSystem.BD09)
        val bd = CoordinateParser.parse("31.2304,121.4737", CoordSystem.BD09)
        assertNotNull(bd)
        assertEquals(expectedBdLat, bd!!.latitude, 1e-6)
        assertEquals(expectedBdLng, bd.longitude, 1e-6)
    }

    @Test
    fun autoDetectsAmapAndBaiduUrls() {
        val (expectedGcjLat, expectedGcjLng) = CoordTransform.toWgs84(31.2304, 121.4737, CoordSystem.GCJ02)
        val amapMarker = CoordinateParser.parse("https://uri.amap.com/marker?position=121.4737,31.2304")
        assertNotNull(amapMarker)
        assertEquals(expectedGcjLat, amapMarker!!.latitude, 1e-6)
        assertEquals(expectedGcjLng, amapMarker.longitude, 1e-6)

        val amapQuery = CoordinateParser.parse("https://ditu.amap.com/?lat=31.2304&lng=121.4737")
        assertNotNull(amapQuery)
        assertEquals(expectedGcjLat, amapQuery!!.latitude, 1e-6)
        assertEquals(expectedGcjLng, amapQuery.longitude, 1e-6)

        val (expectedBdLat, expectedBdLng) = CoordTransform.toWgs84(31.2304, 121.4737, CoordSystem.BD09)
        val baidu = CoordinateParser.parse("https://map.baidu.com/?lat=31.2304&lng=121.4737")
        assertNotNull(baidu)
        assertEquals(expectedBdLat, baidu!!.latitude, 1e-6)
        assertEquals(expectedBdLng, baidu.longitude, 1e-6)
    }
}

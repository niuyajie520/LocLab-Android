package com.loclab.freelocation

import com.loclab.freelocation.ai.AiTools
import com.loclab.freelocation.util.CoordTransform
import com.loclab.freelocation.util.GeoMath
import com.loclab.freelocation.util.GeocoderService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GeocodeCalibrationTest {

    @Test
    fun beijingAxisClassifiesWgs84AndGcj02() {
        // Tiananmen Gate exact WGS-84 vs GCJ-02
        assertEquals(false, GeocoderService.classifyBeijingAxisCoord(39.90872, 116.39139))
        assertEquals(true, GeocoderService.classifyBeijingAxisCoord(39.90923, 116.39747))
        // Off-axis / wrong city returns inconclusive null
        assertNull(GeocoderService.classifyBeijingAxisCoord(30.2705, 120.1147))
        assertNull(GeocoderService.classifyBeijingAxisCoord(39.90872, 116.50))
    }

    @Test
    fun recentGeocodedPreventsDoubleGcj02Conversion() {
        val lat = 30.270512
        val lng = 120.114738
        AiTools.rememberGeocodedWgs84(lat, lng)
        assertTrue(AiTools.isRecentGeocodedWgs84(lat, lng))
        assertTrue(AiTools.isRecentGeocodedWgs84(lat + 0.00002, lng - 0.00002))
        assertFalse(AiTools.isRecentGeocodedWgs84(lat + 0.01, lng + 0.01))
    }

    @Test
    fun hangzhouGcj02RoundTripWithinOneMeter() {
        // Approximate Hangzhou urban area
        val wgsLat = 30.270500
        val wgsLng = 120.114700
        val (gLat, gLng) = CoordTransform.wgs84ToGcj02(wgsLat, wgsLng)
        val offset = GeoMath.distanceMeters(wgsLat, wgsLng, gLat, gLng)
        assertTrue("Expected GCJ-02 shift in Hangzhou > 300m, got $offset", offset > 300.0)
        val (backLat, backLng) = CoordTransform.gcj02ToWgs84(gLat, gLng)
        val err = GeoMath.distanceMeters(wgsLat, wgsLng, backLat, backLng)
        assertTrue("Expected round-trip error < 1m, got $err", err < 1.0)
    }

    @Test
    fun extractChineseRegionPrefixHandlesAdminUnitsAndAvoidsPoiSuffixes() {
        assertEquals("杭州市", GeocoderService.extractChineseRegionPrefix("杭州市示例花园小区"))
        assertEquals("浙江省桐庐县", GeocoderService.extractChineseRegionPrefix("浙江省桐庐县城南街道"))
        assertEquals("遵义市播州区", GeocoderService.extractChineseRegionPrefix("遵义市播州区龙坑街道"))
        assertEquals("佛山市顺德区", GeocoderService.extractChineseRegionPrefix("佛山市顺德区容桂渔人码头"))
        assertEquals("上海市浦东新区", GeocoderService.extractChineseRegionPrefix("上海市浦东新区陆家嘴"))
        assertNull(GeocoderService.extractChineseRegionPrefix("大理喜洲古镇严家大院"))
        assertNull(GeocoderService.extractChineseRegionPrefix("示例花园小区"))
    }

    @Test
    fun parseGoogleMapsTbmResponseAndConvertHangzhouGcj02ToWgs84() {
        // Real structure returned by Google Maps tbm=map for 杭州市示例花园小区
        val raw = ")]}'\n" +
            """[[null,[[null,null,null,null,null,null,null,null,null,null,null,null,null,null,[null,null,null,null,null,null,null,null,null,[null,null,30.284065,120.113836],null,"示例花园（南门）",null,null,null,null,null,null,"浙江省杭州市西湖区示范西路示例花园（南门） 邮政编码: 310000"]]]],[[114969.88,120.157213,30.276871]]]"""
        val parsed = GeocoderService.parseGoogleMapsTbmResponse(raw)
        assertEquals(30.276871, parsed.centerLat!!, 1e-5)
        assertEquals(120.157213, parsed.centerLng!!, 1e-5)
        assertEquals(114969.88, parsed.centerSpan!!, 1.0)
        assertEquals(1, parsed.places.size)

        val candidates = GeocoderService.buildGoogleMapsCandidates("杭州市示例花园小区", "杭州市", parsed.places, 5)
        assertEquals(1, candidates.size)
        val best = candidates.first()
        assertEquals("google_maps", best.source)
        assertTrue(best.coordConverted)
        assertTrue(best.precise)
        assertEquals("示例花园（南门）", best.name)
        assertEquals(30.2873, best.lat, 0.001)
        assertEquals(120.1086, best.lng, 0.001)
    }

    @Test
    fun googleMapsCandidateMarksWrongDistrictImprecise() {
        val wrongDistrict = GeocoderService.TbmRawPlace(
            lat = 23.0215,
            lng = 113.1214,
            name = "渔人码头",
            address = "广东省佛山市禅城区某路1号",
            category = ""
        )
        val list = GeocoderService.buildGoogleMapsCandidates("佛山市顺德区容桂渔人码头", "佛山市顺德区", listOf(wrongDistrict), 5)
        assertEquals(1, list.size)
        assertFalse(list.first().precise)
    }

    @Test
    fun googleMapsCandidatePrefersPoiOverTransitStop() {
        val busStop = GeocoderService.TbmRawPlace(
            lat = 30.2835,
            lng = 120.1140,
            name = "示例花园站",
            address = "浙江省杭州市西湖区示范西路",
            category = "公交车站"
        )
        val poi = GeocoderService.TbmRawPlace(
            lat = 30.284065,
            lng = 120.113836,
            name = "示例花园（南门）",
            address = "浙江省杭州市西湖区示范西路示例花园（南门）",
            category = "住宅小区"
        )
        val list = GeocoderService.buildGoogleMapsCandidates("杭州市示例花园小区", "杭州市", listOf(busStop, poi), 5)
        assertEquals("示例花园（南门）", list.first().name)
    }
}

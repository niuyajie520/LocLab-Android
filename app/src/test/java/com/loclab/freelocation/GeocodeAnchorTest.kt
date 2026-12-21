package com.loclab.freelocation

import com.loclab.freelocation.ai.GeocodeAnchor
import com.loclab.freelocation.util.CoordTransform
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class GeocodeAnchorTest {

    @Before fun setUp() = GeocodeAnchor.resetForTest()
    @After fun tearDown() = GeocodeAnchor.resetForTest()

    @Test
    fun detectsBareHouseNumberAddresses() {
        assertTrue(GeocodeAnchor.isHouseNumberAddress("杭州市西湖区示范路16号"))
        assertTrue(GeocodeAnchor.isHouseNumberAddress("示范路 16 号"))
        assertTrue(GeocodeAnchor.isHouseNumberAddress("人民大道16-22号"))
        assertFalse(GeocodeAnchor.isHouseNumberAddress("杭州市西湖区示范路16号示例花园小区"))
        assertFalse(GeocodeAnchor.isHouseNumberAddress("杭州市西湖区 示例花园小区"))
        assertFalse(GeocodeAnchor.isHouseNumberAddress("西湖"))
    }

    @Test
    fun roadCoreIgnoresDirectionVariants() {
        assertEquals("示范", GeocodeAnchor.roadCore("杭州市西湖区示范路16号"))
        assertEquals("示范", GeocodeAnchor.roadCore("示范西路16号"))
        assertNull(GeocodeAnchor.roadCore("示例花园小区"))
    }

    @Test
    fun subjectComesFromSearchQuery() {
        assertEquals("示例花园小区", GeocodeAnchor.subjectOf("杭州市西湖区 示例花园小区 地址"))
        assertEquals("示例花园小区", GeocodeAnchor.subjectOf("杭州市 西湖区 示例花园小区 在哪"))
        assertEquals("西湖游客中心", GeocodeAnchor.subjectOf("西湖区 西湖游客中心 地址"))
        assertNull(GeocodeAnchor.subjectOf("杭州市西湖区示范路16号"))
        assertNull(GeocodeAnchor.subjectOf("地址"))
    }

    @Test
    fun matchesSubjectByCoreName() {
        assertEquals("示例花园", GeocodeAnchor.subjectCore("示例花园小区"))
        assertTrue(GeocodeAnchor.matchesSubject("示例花园", "示范西路", "示例花园小区"))
        assertTrue(GeocodeAnchor.matchesSubject("杭州示例花园小区南门", "", "示例花园小区"))
        assertFalse(GeocodeAnchor.matchesSubject("示范路16-22号", "杭州市西湖区", "示例花园小区"))
        assertFalse(GeocodeAnchor.matchesSubject("示例苑", "示范路", "示例花园小区"))
    }

    @Test
    fun interpolatedHouseNumberIsReplacedByCommunity() {
        // 小区本体（WGS-84）与 Google 对「杭州 示范路16号」的插值点（GCJ-02 → WGS-84）
        val anchorLat = 30.287052
        val anchorLng = 120.10835
        val (addrLat, addrLng) = CoordTransform.gcj02ToWgs84(30.28407, 120.12766)
        val (decision, meters) = GeocodeAnchor.decide(addrLat, addrLng, anchorLat, anchorLng)
        assertEquals(GeocodeAnchor.Decision.USE_ANCHOR, decision)
        assertTrue("distance=$meters", meters in 1200.0..1600.0)
    }

    @Test
    fun nearbyAddressKeptAndFarAnchorRejected() {
        assertEquals(
            GeocodeAnchor.Decision.KEEP_ADDRESS,
            GeocodeAnchor.decide(30.287052, 120.10835, 30.2875, 120.1089).first,
        )
        assertEquals(
            GeocodeAnchor.Decision.TOO_FAR,
            GeocodeAnchor.decide(30.287052, 120.10835, 30.40, 120.20).first,
        )
    }

    @Test
    fun remembersWhichPlaceAnAddressCameFrom() {
        GeocodeAnchor.rememberSearch("杭州市西湖区 示例花园小区 地址", listOf("杭州市西湖区示范路16号"))
        assertEquals("示例花园小区", GeocodeAnchor.lastSearchSubject)
        assertEquals("示例花园小区", GeocodeAnchor.subjectForAddress("杭州市西湖区示范路16号"))
        assertEquals("示例花园小区", GeocodeAnchor.subjectForAddress("西湖区 示范路 16 号"))
        assertNull(GeocodeAnchor.subjectForAddress("杭州市西湖区国庆北路16号"))
    }
}

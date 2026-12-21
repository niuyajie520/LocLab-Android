package com.loclab.freelocation

import com.loclab.freelocation.util.CellTowerSynthesizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CellTowerSynthesizerTest {

    @Test
    fun mainlandChinaCarriersAndCities() {
        val cities = listOf(
            39.9042 to 116.4074, // Beijing
            31.2304 to 121.4737, // Shanghai
            30.9221 to 118.3346, // Wuhu
            23.1291 to 113.2644, // Guangzhou
            40.1290 to 124.3947, // Dandong (border China side)
            42.8913 to 129.5090  // Yanji (border China side)
        )
        for ((lat, lng) in cities) {
            val cmcc = CellTowerSynthesizer.synthesizeCluster(lat, lng, "cmcc")
            assertEquals(3, cmcc.size)
            assertTrue(cmcc[0].registered)
            assertEquals(460, cmcc[0].mcc)
            assertEquals("00", cmcc[0].mncString)
            assertEquals("cn", cmcc[0].countryIso)
            assertEquals("China Mobile", cmcc[0].operatorName)
            assertNotEquals(cmcc[0].pci, cmcc[1].pci)
            assertNotEquals(cmcc[0].ci, cmcc[1].ci)

            val cucc = CellTowerSynthesizer.synthesizeCluster(lat, lng, "cucc")[0]
            assertEquals(460, cucc.mcc)
            assertEquals("01", cucc.mncString)
            assertEquals("China Unicom", cucc.operatorName)

            val ctcc = CellTowerSynthesizer.synthesizeCluster(lat, lng, "ctcc")[0]
            assertEquals(460, ctcc.mcc)
            assertEquals("11", ctcc.mncString)
            assertEquals("China Telecom", ctcc.operatorName)
        }
    }

    @Test
    fun northKoreaKoryolinkCells() {
        val dprkCities = listOf(
            39.0392 to 125.7625, // Pyongyang
            37.9708 to 126.5544, // Kaesong
            39.1528 to 127.4436, // Wonsan
            41.7956 to 129.7758  // Chongjin
        )
        for ((lat, lng) in dprkCities) {
            val cluster = CellTowerSynthesizer.synthesizeCluster(lat, lng, "cmcc")
            assertEquals(3, cluster.size)
            val s = cluster[0]
            assertEquals("Wrong MCC at $lat,$lng", 467, s.mcc)
            assertEquals("05", s.mncString)
            assertEquals("kp", s.countryIso)
            assertEquals("koryolink", s.operatorName)
            assertEquals("DPRK", s.regionLabel)
        }
        val pyongyangTac = CellTowerSynthesizer.synthesizeCluster(39.0392, 125.7625)[0].tac
        assertTrue(pyongyangTac in 1001..1099)
    }

    @Test
    fun internationalRegions() {
        val cases = listOf(
            Triple(22.3193 to 114.1694, 454, "hk"), // Hong Kong
            Triple(22.1987 to 113.5439, 455, "mo"), // Macau
            Triple(25.0330 to 121.5654, 466, "tw"), // Taiwan
            Triple(37.5665 to 126.9780, 450, "kr"), // Seoul
            Triple(35.6762 to 139.6503, 440, "jp"), // Tokyo
            Triple(49.2827 to -123.1207, 302, "ca"), // Vancouver
            Triple(40.7128 to -74.0060, 310, "us"), // New York
            Triple(51.5074 to -0.1278, 234, "gb")   // London
        )
        for ((coords, expectedMcc, expectedIso) in cases) {
            val s = CellTowerSynthesizer.synthesizeCluster(coords.first, coords.second)[0]
            assertEquals("MCC mismatch for $expectedIso", expectedMcc, s.mcc)
            assertEquals(expectedIso, s.countryIso)
        }
    }

    @Test
    fun neighborEncodeDecodeAndGridStability() {
        val c1 = CellTowerSynthesizer.synthesizeCluster(31.2304, 121.4737, "cmcc")
        val c2 = CellTowerSynthesizer.synthesizeCluster(31.2305, 121.4738, "cmcc")
        assertEquals(c1[0].ci, c2[0].ci)
        assertEquals(c1[0].tac, c2[0].tac)

        val encoded = CellTowerSynthesizer.encodeNeighbors(c1)
        val decoded = CellTowerSynthesizer.decodeNeighbors(encoded)
        assertEquals(2, decoded.size)
        assertEquals(c1[1].ci, decoded[0].ci)
        assertEquals(c1[2].pci, decoded[1].pci)
    }
}

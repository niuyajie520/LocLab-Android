package com.loclab.freelocation.util

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot

data class MockCellTower(
    val mcc: Int,
    val mnc: Int,
    val mncString: String,
    val countryIso: String,
    val operatorName: String,
    val tac: Int,
    val ci: Int,
    val pci: Int,
    val earfcn: Int,
    val band: Int,
    val rsrpDbm: Int,
    val rsrqDb: Int,
    val timingAdvance: Int,
    val registered: Boolean,
    val regionLabel: String
)

data class NeighborSeed(
    val tac: Int,
    val ci: Int,
    val pci: Int,
    val rsrpDbm: Int,
    val rsrqDb: Int
)

private data class CarrierProfile(
    val mcc: Int,
    val mnc: Int,
    val mncString: String,
    val countryIso: String,
    val operatorName: String,
    val band: Int,
    val earfcn: Int,
    val regionLabel: String
)

private data class CityTac(
    val lat: Double,
    val lng: Double,
    val radiusDeg: Double,
    val baseTac: Int
)

/**
 * Pure JVM deterministic LTE cell cluster synthesizer covering Mainland China,
 * North Korea (DPRK), HK/MO/TW, South Korea, Japan, North America, Europe, and global fallback.
 */
object CellTowerSynthesizer {

    private val CHINA_CITY_TACS = listOf(
        CityTac(39.9042, 116.4074, 0.70, 4101),  // Beijing
        CityTac(31.2304, 121.4737, 0.65, 6101),  // Shanghai
        CityTac(23.1291, 113.2644, 0.55, 9501),  // Guangzhou
        CityTac(22.5431, 114.0579, 0.30, 9701),  // Shenzhen
        CityTac(30.2741, 120.1551, 0.50, 22501), // Hangzhou
        CityTac(32.0603, 118.7969, 0.50, 21101), // Nanjing
        CityTac(31.3529, 118.4331, 0.65, 23101), // Wuhu / Hefei
        CityTac(31.8206, 117.2272, 0.60, 23101), // Hefei
        CityTac(30.5728, 104.0668, 0.65, 33101), // Chengdu
        CityTac(29.5630, 106.5516, 0.65, 34101), // Chongqing
        CityTac(30.5928, 114.3055, 0.60, 27101), // Wuhan
        CityTac(34.3416, 108.9398, 0.60, 31101), // Xi'an
        CityTac(39.3434, 117.3616, 0.50, 4301),  // Tianjin
        CityTac(31.2989, 120.5853, 0.45, 21501), // Suzhou
        CityTac(34.7466, 113.6254, 0.55, 25101), // Zhengzhou
        CityTac(41.8057, 123.4315, 0.55, 11101), // Shenyang
        CityTac(36.0671, 120.3826, 0.50, 17101), // Qingdao
        CityTac(24.4798, 118.0894, 0.45, 24101), // Xiamen
        CityTac(26.0745, 119.2965, 0.50, 24101), // Fuzhou
        CityTac(25.0389, 102.7183, 0.55, 37101), // Kunming
        CityTac(45.8038, 126.5350, 0.60, 15101)  // Harbin
    )

    fun synthesizeCluster(
        lat: Double,
        lng: Double,
        chinaCarrier: String = "cmcc"
    ): List<MockCellTower> {
        val profile = resolveProfile(lat, lng, chinaCarrier)
        val gridLat = floor(lat * 200.0).toLong()
        val gridLng = floor(lng * 200.0).toLong()
        val h0 = mixHash(gridLat, gridLng, profile.mcc * 100 + profile.mnc)

        val baseTac = resolveTac(lat, lng, profile, h0)
        val baseEnb = 10000 + positiveMod(h0, 900_000)
        val servingSector = 1 + positiveMod(h0 ushr 12, 3)
        val servingCi = ((baseEnb shl 8) or servingSector) and 0x0FFFFFFF
        val servingPci = positiveMod(h0 ushr 6, 504)
        val servingRsrp = -74 - positiveMod(h0 ushr 18, 13) // -74..-86
        val servingRsrq = -7 - positiveMod(h0 ushr 22, 4)   // -7..-10
        val servingTa = 1 + positiveMod(h0 ushr 25, 5)      // 1..5

        val serving = MockCellTower(
            mcc = profile.mcc,
            mnc = profile.mnc,
            mncString = profile.mncString,
            countryIso = profile.countryIso,
            operatorName = profile.operatorName,
            tac = baseTac,
            ci = servingCi,
            pci = servingPci,
            earfcn = profile.earfcn,
            band = profile.band,
            rsrpDbm = servingRsrp,
            rsrqDb = servingRsrq,
            timingAdvance = servingTa,
            registered = true,
            regionLabel = profile.regionLabel
        )

        val out = ArrayList<MockCellTower>(3)
        out.add(serving)
        for (i in 1..2) {
            val hi = mixHash(gridLat + i, gridLng - i, profile.mcc * 100 + profile.mnc + i * 31)
            val nEnb = baseEnb + i
            val nSector = 1 + positiveMod((servingSector + i).toLong(), 3)
            val nCi = ((nEnb shl 8) or nSector) and 0x0FFFFFFF
            val nPci = positiveMod((servingPci + i * 37).toLong(), 504)
            val nRsrp = -89 - positiveMod(hi ushr 8, 14) // -89..-102
            val nRsrq = -11 - positiveMod(hi ushr 14, 5) // -11..-15
            val nTa = servingTa + i + positiveMod(hi ushr 18, 4)
            out.add(
                serving.copy(
                    ci = nCi,
                    pci = nPci,
                    rsrpDbm = nRsrp,
                    rsrqDb = nRsrq,
                    timingAdvance = nTa,
                    registered = false
                )
            )
        }
        return out
    }

    fun encodeNeighbors(cluster: List<MockCellTower>): String =
        cluster.drop(1).joinToString(";") { c ->
            "${c.tac},${c.ci},${c.pci},${c.rsrpDbm},${c.rsrqDb}"
        }

    fun decodeNeighbors(encoded: String?): List<NeighborSeed> {
        if (encoded.isNullOrBlank()) return emptyList()
        return encoded.split(";").mapNotNull { part ->
            val fields = part.trim().split(",")
            if (fields.size < 5) return@mapNotNull null
            val tac = fields[0].toIntOrNull() ?: return@mapNotNull null
            val ci = fields[1].toIntOrNull() ?: return@mapNotNull null
            val pci = fields[2].toIntOrNull() ?: return@mapNotNull null
            val rsrp = fields[3].toIntOrNull() ?: return@mapNotNull null
            val rsrq = fields[4].toIntOrNull() ?: return@mapNotNull null
            NeighborSeed(tac, ci, pci, rsrp, rsrq)
        }
    }

    private fun resolveProfile(lat: Double, lng: Double, chinaCarrier: String): CarrierProfile {
        // 1. Hong Kong
        if (lat in 22.14..22.56 && lng in 113.82..114.45) {
            return CarrierProfile(454, 0, "00", "hk", "CSL", 3, 1575, "Hong Kong")
        }
        // 2. Macau
        if (lat in 22.10..22.22 && lng in 113.52..113.60) {
            return CarrierProfile(455, 1, "01", "mo", "CTM", 3, 1500, "Macau")
        }
        // 3. Taiwan
        if (lat in 21.85..25.35 && lng in 119.95..122.05) {
            return CarrierProfile(466, 92, "92", "tw", "Chunghwa", 3, 1650, "Taiwan")
        }
        // 4. North Korea (DPRK)
        if (isNorthKorea(lat, lng)) {
            return CarrierProfile(467, 5, "05", "kp", "koryolink", 3, 1300, "DPRK")
        }
        // 5. South Korea
        if (lat in 33.10..38.62 && lng in 124.60..130.95) {
            return CarrierProfile(450, 5, "05", "kr", "SKTelecom", 3, 1350, "South Korea")
        }
        // 6. Mainland China
        if (CoordTransform.isInChina(lat, lng)) {
            return when (chinaCarrier.lowercase()) {
                "cucc" -> CarrierProfile(460, 1, "01", "cn", "China Unicom", 3, 1650, "China Mainland")
                "ctcc" -> CarrierProfile(460, 11, "11", "cn", "China Telecom", 1, 100, "China Mainland")
                else -> CarrierProfile(460, 0, "00", "cn", "China Mobile", 39, 38400, "China Mainland")
            }
        }
        // 7. Japan
        if (lat in 24.0..45.8 && lng in 122.9..146.5) {
            return CarrierProfile(440, 10, "10", "jp", "NTT DOCOMO", 1, 150, "Japan")
        }
        // 8. Singapore
        if (lat in 1.15..1.48 && lng in 103.60..104.05) {
            return CarrierProfile(525, 1, "01", "sg", "Singtel", 3, 1300, "Singapore")
        }
        // 9. Canada (checked before US because northern border overlaps latitude bands)
        if (lat in 48.3..72.0 && lng in -141.0..-52.0 ||
            (lat in 41.7..48.3 && lng in -95.2..-74.0 && lat > 43.0 + (lng + 79.0) * 0.08)
        ) {
            return CarrierProfile(302, 720, "720", "ca", "Rogers", 4, 2100, "Canada")
        }
        // 10. United States
        if ((lat in 24.5..49.4 && lng in -125.0..-66.9) ||
            (lat in 54.0..71.5 && lng in -170.0..-141.0) ||
            (lat in 18.8..22.4 && lng in -160.3..-154.7)
        ) {
            return CarrierProfile(310, 410, "410", "us", "AT&T", 2, 700, "United States")
        }
        // 11. United Kingdom
        if (lat in 49.9..59.0 && lng in -8.2..1.8) {
            return CarrierProfile(234, 15, "15", "gb", "Vodafone UK", 3, 1450, "United Kingdom")
        }
        // 12. Germany
        if (lat in 47.2..55.1 && lng in 5.8..15.1) {
            return CarrierProfile(262, 1, "01", "de", "Telekom.de", 3, 1300, "Germany")
        }
        // 13. France
        if (lat in 41.3..51.1 && lng in -5.2..9.6) {
            return CarrierProfile(208, 1, "01", "fr", "Orange F", 3, 1400, "France")
        }
        // 14. Russia
        if (lat in 41.2..75.0 && lng in 27.0..180.0) {
            return CarrierProfile(250, 1, "01", "ru", "MTS RUS", 3, 1500, "Russia")
        }
        // 15. Australia
        if (lat in -44.0..-10.0 && lng in 112.0..154.5) {
            return CarrierProfile(505, 1, "01", "au", "Telstra", 3, 1600, "Australia")
        }
        // 16. India
        if (lat in 6.5..35.7 && lng in 68.0..97.4) {
            return CarrierProfile(404, 10, "10", "in", "Airtel", 3, 1400, "India")
        }
        // 17. Thailand
        if (lat in 5.6..20.5 && lng in 97.3..105.7) {
            return CarrierProfile(520, 3, "03", "th", "AIS", 3, 1300, "Thailand")
        }
        // 18. Vietnam
        if (lat in 8.4..23.4 && lng in 102.1..109.5) {
            return CarrierProfile(452, 4, "04", "vn", "Viettel", 3, 1500, "Vietnam")
        }
        // 19. Malaysia
        if (lat in 0.8..7.4 && lng in 99.6..119.3) {
            return CarrierProfile(502, 12, "12", "my", "Maxis", 3, 1450, "Malaysia")
        }
        // 20. Brazil
        if (lat in -33.8..5.3 && lng in -74.0..-34.7) {
            return CarrierProfile(724, 10, "10", "br", "Vivo", 3, 1550, "Brazil")
        }
        // Global fallback
        return CarrierProfile(310, 410, "410", "us", "LTE", 3, 1600, "Global")
    }

    private fun isNorthKorea(lat: Double, lng: Double): Boolean {
        if (lat !in 37.65..43.01 || lng !in 124.20..130.69) return false
        val dmzLat = 37.92 + (lng - 126.50) * 0.28
        if (lat <= dmzLat) return false
        val northBorderLat = when {
            lng < 126.9 -> 39.98 + (lng - 124.2) * 0.65
            lng < 128.1 -> 41.74 + (lng - 126.9) * 0.28
            else -> 42.08 + (lng - 128.1) * 0.35
        }
        return lat < northBorderLat
    }

    private fun resolveTac(lat: Double, lng: Double, profile: CarrierProfile, hash: Long): Int {
        if (profile.mcc == 467) {
            // Pyongyang metro around 39.0392, 125.7625
            return if (hypot(lat - 39.0392, lng - 125.7625) < 0.35) {
                1001 + positiveMod(hash ushr 4, 99)
            } else {
                2001 + positiveMod(hash ushr 4, 999)
            }
        }
        if (profile.mcc == 460) {
            for (city in CHINA_CITY_TACS) {
                if (hypot(lat - city.lat, lng - city.lng) <= city.radiusDeg) {
                    return city.baseTac + positiveMod(hash ushr 4, 48)
                }
            }
            // Deterministic regional TAC for other Mainland China cities/counties
            val latBucket = positiveMod(floor(lat * 2.0).toLong(), 40)
            val lngBucket = positiveMod(floor(lng * 2.0).toLong(), 40)
            return 10000 + (latBucket * 1000 + lngBucket * 23) % 50000
        }
        return 1000 + positiveMod(hash ushr 4, 59_000)
    }

    private fun mixHash(a: Long, b: Long, salt: Int): Long {
        var h = a * 6364136223846793005L + b * 1442695040888963407L + salt.toLong() * 2654435761L
        h = h xor (h ushr 33)
        h *= -0xae502812aa7333L
        h = h xor (h ushr 33)
        h *= -0x3b314601e57a13adL
        h = h xor (h ushr 33)
        return h
    }

    private fun positiveMod(value: Long, mod: Int): Int {
        if (mod <= 0) return 0
        return (abs(value % mod.toLong())).toInt()
    }
}

package com.loclab.freelocation

import com.loclab.freelocation.xposed.NmeaSpoofer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NmeaSpooferTest {

    @Test
    fun checksumAndVerifyWorkForValidAndCorruptedSentences() {
        val sample = NmeaSpoofer.wrap("GPGGA,123519.00,4807.0380,N,01131.0000,E,1,12,0.8,545.4,M,0.0,M,,")
        assertTrue(NmeaSpoofer.verifyChecksum(sample))
        assertFalse(NmeaSpoofer.verifyChecksum(sample.dropLast(1) + if (sample.last() == '0') '1' else '0'))
        assertFalse(NmeaSpoofer.verifyChecksum("INVALID"))
    }

    @Test
    fun buildersEmitValidChecksumsAndHemispheres() {
        val utc = 1_700_000_000_000L
        val gga = NmeaSpoofer.buildGga(lat = -33.8688, lng = -70.6693, altitudeM = 520.0, utcMillis = utc, satellites = 14)
        assertTrue(gga.startsWith("\$GPGGA,"))
        assertTrue(gga.contains(",S,"))
        assertTrue(gga.contains(",W,"))
        assertTrue(NmeaSpoofer.verifyChecksum(gga))

        val rmc = NmeaSpoofer.buildRmc(lat = 31.2304, lng = 121.4737, speedMps = 3.0, bearingDeg = -90f, utcMillis = utc)
        assertTrue(rmc.startsWith("\$GPRMC,"))
        assertTrue(rmc.contains(",N,"))
        assertTrue(rmc.contains(",E,"))
        assertTrue(rmc.contains(",270.0,"))
        assertTrue(NmeaSpoofer.verifyChecksum(rmc))

        val gll = NmeaSpoofer.buildGll(lat = 39.9042, lng = 116.4074, utcMillis = utc)
        assertTrue(gll.startsWith("\$GPGLL,"))
        assertTrue(gll.contains(",N,"))
        assertTrue(gll.contains(",E,"))
        assertTrue(gll.contains(",A,A*"))
        assertTrue(NmeaSpoofer.verifyChecksum(gll))

        val gsa = NmeaSpoofer.buildGsa(satellites = 10)
        assertTrue(gsa.startsWith("\$GPGSA,A,3,"))
        assertTrue(NmeaSpoofer.verifyChecksum(gsa))

        val gsv = NmeaSpoofer.buildGsvSet(satellites = 12)
        assertEquals(3, gsv.size)
        gsv.forEach { assertTrue(NmeaSpoofer.verifyChecksum(it)) }
    }

    @Test
    fun rewriteSentenceReplacesRealCoordinatesAcrossGgaRmcGllGsa() {
        val utc = 1_700_000_000_000L
        val realGga = "\$GNGGA,010203.00,9999.0000,S,99999.0000,W,1,05,2.5,10.0,M,0.0,M,,*00"
        val realRmc = "\$GNRMC,010203.00,A,9999.0000,S,99999.0000,W,0.00,0.0,141123,,,A*00"
        val realGll = "\$GNGLL,9999.0000,S,99999.0000,W,010203.00,A,A*00"
        val realGsa = "\$GNGSA,A,3,01,02,,,,,,,,,,,2.5,1.5,2.0*00"

        val spoofGga = NmeaSpoofer.rewriteSentence(realGga, 39.9042, 116.4074, 43.0, 2.5, 90f, utc, 12)
        val spoofRmc = NmeaSpoofer.rewriteSentence(realRmc, 39.9042, 116.4074, 43.0, 2.5, 90f, utc, 12)
        val spoofGll = NmeaSpoofer.rewriteSentence(realGll, 39.9042, 116.4074, 43.0, 2.5, 90f, utc, 12)
        val spoofGsa = NmeaSpoofer.rewriteSentence(realGsa, 39.9042, 116.4074, 43.0, 2.5, 90f, utc, 12)

        listOf(spoofGga, spoofRmc, spoofGll, spoofGsa).forEach {
            assertTrue("Bad checksum: $it", NmeaSpoofer.verifyChecksum(it))
            assertFalse("Leaked placeholder coords: $it", it.contains("9999"))
        }
        assertTrue(spoofGga.contains("3954.2520,N,11624.4440,E"))
        assertTrue(spoofGll.contains("3954.2520,N,11624.4440,E"))
        assertTrue(spoofGsa.startsWith("\$GPGSA,A,3,01,02,03,04,05,06,07,08,09,10,11,12,"))
    }
}

package com.loclab.freelocation

import com.loclab.freelocation.xposed.BleAdvRecordBuilder
import com.loclab.freelocation.xposed.OuiMacGenerator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioSpoofHelpersTest {

    @Test
    fun ouiMacGeneratorIsDeterministicAndUsesValidConsumerOui() {
        val mac1 = OuiMacGenerator.generate(123456L, 0)
        val mac2 = OuiMacGenerator.generate(123456L, 0)
        val mac3 = OuiMacGenerator.generate(123456L, 1)

        assertEquals(mac1, mac2)
        assertNotEquals(mac1, mac3)
        assertTrue(Regex("^[0-9A-F]{2}(:[0-9A-F]{2}){5}$").matches(mac1))

        val validOuis = setOf("C0:25:E9", "E4:AB:89", "64:09:80", "00:1A:A1", "2C:FD:A1", "A0:40:A0")
        assertTrue("Unexpected OUI in $mac1", mac1.take(8) in validOuis)
    }

    @Test
    fun bleAdvRecordBuilderEnforces31ByteLimitAndStructure() {
        val adv = BleAdvRecordBuilder.build(deviceName = "LocLab-Very-Long-Beacon-Device-Name-1234567890", txPowerDbm = -59)
        assertTrue("ADV length ${adv.size} exceeds 31", adv.size <= BleAdvRecordBuilder.MAX_LEGACY_ADV_BYTES)
        // Flags AD structure
        assertEquals(0x02.toByte(), adv[0])
        assertEquals(0x01.toByte(), adv[1])
        assertEquals(0x06.toByte(), adv[2])
        // Tx Power AD structure
        assertEquals(0x02.toByte(), adv[3])
        assertEquals(0x0A.toByte(), adv[4])
        assertEquals((-59).toByte(), adv[5])
        // Complete local name AD structure
        assertEquals(0x09.toByte(), adv[7])
        assertEquals(adv.size - 7, adv[6].toInt() and 0xFF)
    }

    @Test
    fun bleAdvRecordBuilderParseHexHandlesSeparatorsAndInvalidInput() {
        assertArrayEquals(byteArrayOf(0x02, 0x01, 0x06), BleAdvRecordBuilder.parseHex("02:01-06"))
        assertNull(BleAdvRecordBuilder.parseHex(""))
        assertNull(BleAdvRecordBuilder.parseHex("abc"))
        assertNull(BleAdvRecordBuilder.parseHex("zz"))
    }
}

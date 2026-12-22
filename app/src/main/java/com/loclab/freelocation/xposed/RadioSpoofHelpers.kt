package com.loclab.freelocation.xposed

import java.util.Locale

/**
 * Deterministic legitimate-OUI MAC address generator for non-captured Wi-Fi/BLE fallbacks.
 */
object OuiMacGenerator {

    private val CONSUMER_OUIS = listOf(
        "C0:25:E9", // TP-Link
        "E4:AB:89", // Huawei
        "64:09:80", // Xiaomi
        "00:1A:A1", // Cisco
        "2C:FD:A1", // ASUS
        "A0:40:A0"  // Netgear
    )

    fun generate(seed: Long, index: Int): String {
        var h = seed xor (index.toLong() * -0x61c8864680b583ebL)
        h = (h xor (h ushr 33)) * -0xae502812aa7333L
        h = h xor (h ushr 33)
        val oui = CONSUMER_OUIS[(index.and(0x7FFF) + ((h and 0xFFL).toInt())) % CONSUMER_OUIS.size]
        val b3 = ((h ushr 8) and 0xFFL).toInt()
        val b4 = ((h ushr 16) and 0xFFL).toInt()
        val b5 = ((h ushr 24) and 0xFFL).toInt()
        return String.format(Locale.US, "%s:%02X:%02X:%02X", oui, b3, b4, b5)
    }
}

/**
 * Builds standards-compliant ≤31-byte BLE advertising scan record payloads.
 */
object BleAdvRecordBuilder {

    const val MAX_LEGACY_ADV_BYTES = 31

    fun build(
        deviceName: String,
        txPowerDbm: Int = -59,
        flags: Byte = 0x06
    ): ByteArray {
        val out = ArrayList<Byte>(MAX_LEGACY_ADV_BYTES)
        // AD Structure 1: Flags (len=2, type=0x01, value=flags)
        out += 0x02.toByte()
        out += 0x01.toByte()
        out += flags

        // AD Structure 2: Tx Power Level (len=2, type=0x0A, value)
        out += 0x02.toByte()
        out += 0x0A.toByte()
        out += txPowerDbm.coerceIn(-127, 20).toByte()

        // AD Structure 3: Complete Local Name (type=0x09), truncated cleanly to fit 31 bytes
        val nameBytes = deviceName.trim().toByteArray(Charsets.UTF_8)
        val remaining = MAX_LEGACY_ADV_BYTES - out.size - 2
        if (nameBytes.isNotEmpty() && remaining > 0) {
            val takeLen = nameBytes.size.coerceAtMost(remaining)
            out += (takeLen + 1).toByte()
            out += 0x09.toByte()
            for (i in 0 until takeLen) out += nameBytes[i]
        }
        return out.toByteArray()
    }

    fun parseHex(hex: String): ByteArray? {
        val clean = hex.trim().replace(" ", "").replace(":", "").replace("-", "")
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        return runCatching {
            ByteArray(clean.length / 2) { i ->
                clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
        }.getOrNull()
    }
}

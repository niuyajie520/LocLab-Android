package com.loclab.freelocation

import com.loclab.freelocation.data.model.BluetoothSample
import com.loclab.freelocation.data.model.CellSample
import com.loclab.freelocation.data.model.CellType
import com.loclab.freelocation.data.model.EnvironmentSnapshot
import com.loclab.freelocation.data.model.WifiSample
import com.loclab.freelocation.data.store.SnapshotCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SnapshotCodecTest {

    private val wifi = listOf(
        WifiSample("Cafe 5G", "aa:bb:cc:dd:ee:01", -48, 5180, "[WPA2-PSK-CCMP][ESS]"),
        WifiSample("", "aa:bb:cc:dd:ee:02", -80, 2412)
    )
    private val cells = listOf(
        CellSample(CellType.LTE, "460", "00", 22801, 123456789L, 101, 1850, -88, -9, registered = true, operator = "CMCC"),
        CellSample(CellType.NR, "460", "01", 4660, 68719476734L, 501, 627264, -95, -11),
        CellSample(CellType.GSM, "460", "00", 9340, 4321L, 37, 75, -79),
        CellSample(CellType.WCDMA, "460", "01", 42100, 9876543L, 222, 10713, -90, -7)
    )
    private val bt = listOf(BluetoothSample("Headphones", "00:11:22:33:44:55", -60, bonded = true))

    @Test
    fun roundTripsAllThreeLists() {
        assertEquals(wifi, SnapshotCodec.decodeWifi(SnapshotCodec.encodeWifi(wifi)))
        assertEquals(cells, SnapshotCodec.decodeCells(SnapshotCodec.encodeCells(cells)))
        assertEquals(bt, SnapshotCodec.decodeBluetooth(SnapshotCodec.encodeBluetooth(bt)))
    }

    @Test
    fun nrCellIdKeepsAll36Bits() {
        val nr = SnapshotCodec.decodeCells(SnapshotCodec.encodeCells(cells)).first { it.type == CellType.NR }
        assertEquals(68719476734L, nr.cid)
    }

    @Test
    fun dropsInvalidEntriesInsteadOfFailing() {
        val json = """
            [{"t":"LTE","mcc":"460","mnc":"00","a":1,"id":2,"p":3,"ch":4,"d":-90},
             {"t":"CDMA","mcc":"460","mnc":"03"},
             {"t":"LTE","mcc":"46","mnc":"00"},
             {"t":"GSM","mcc":"460","mnc":"x1"},
             "not an object"]
        """.trimIndent()
        assertEquals(1, SnapshotCodec.decodeCells(json).size)
        assertEquals(emptyList<WifiSample>(), SnapshotCodec.decodeWifi("""[{"s":"no bssid"}]"""))
        assertEquals(emptyList<BluetoothSample>(), SnapshotCodec.decodeBluetooth("""[{"a":"not-a-mac"}]"""))
        assertTrue(SnapshotCodec.decodeWifi("{broken").isEmpty())
        assertTrue(SnapshotCodec.decodeCells(null).isEmpty())
    }

    @Test
    fun bluetoothAddressIsNormalisedToUpperCase() {
        val list = SnapshotCodec.decodeBluetooth("""[{"n":"Band","a":"aa:bb:cc:00:11:22","le":true}]""")
        assertEquals("AA:BB:CC:00:11:22", list.single().address)
    }

    @Test
    fun wholeSnapshotJsonRejectsBadCoordinates() {
        val s = EnvironmentSnapshot(label = "Office", latitude = 30.25, longitude = 120.15, wifi = wifi, cells = cells, bluetooth = bt, createdAt = 1L)
        val back = SnapshotCodec.fromJson(SnapshotCodec.toJson(s))!!
        assertEquals(s, back)
        assertNull(SnapshotCodec.fromJson(SnapshotCodec.toJson(s.copy(latitude = 95.0))))
    }

    @Test
    fun servingCellPrefersRegisteredThenStrongest() {
        val s = EnvironmentSnapshot(label = "x", latitude = 0.0, longitude = 0.0, cells = cells)
        assertEquals(CellType.LTE, s.servingCell()!!.type)
        val unregistered = s.copy(cells = cells.map { it.copy(registered = false) })
        assertEquals(-79, unregistered.servingCell()!!.dbm)
    }
}

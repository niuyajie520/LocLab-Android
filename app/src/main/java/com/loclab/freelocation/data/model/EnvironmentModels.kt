package com.loclab.freelocation.data.model

/** 采集到的一个 Wi‑Fi 热点。 */
data class WifiSample(
    val ssid: String,
    val bssid: String,
    val rssi: Int,
    val frequency: Int,
    val capabilities: String = ""
)

/** 基站制式。 */
enum class CellType { LTE, GSM, WCDMA, NR }

/**
 * 采集到的一个小区。不同制式的字段含义：
 * - [area]：LTE/NR 为 TAC，GSM/WCDMA 为 LAC
 * - [cid]：LTE 为 ECI（28 位），NR 为 NCI（36 位），GSM/WCDMA 为 CID
 * - [code]：LTE/NR 为 PCI，WCDMA 为 PSC，GSM 为 BSIC
 * - [channel]：EARFCN / NR-ARFCN / UARFCN / ARFCN
 * - [dbm]：LTE RSRP、NR SS-RSRP、WCDMA RSCP、GSM RSSI
 * - [quality]：LTE RSRQ、NR SS-RSRQ、WCDMA Ec/No，GSM 无（0）
 */
data class CellSample(
    val type: CellType,
    val mcc: String,
    val mnc: String,
    val area: Int,
    val cid: Long,
    val code: Int,
    val channel: Int,
    val dbm: Int,
    val quality: Int = 0,
    val registered: Boolean = false,
    val operator: String = ""
)

/** 采集到的一个蓝牙设备（已配对的经典蓝牙或附近扫描到的 BLE）。 */
data class BluetoothSample(
    val name: String,
    val address: String,
    val rssi: Int = 0,
    val bonded: Boolean = false,
    val le: Boolean = false
)

/** 某个位置的一整份周边无线环境，用于在模拟到该位置时原样回放。 */
data class EnvironmentSnapshot(
    val id: Long = 0L,
    val label: String,
    val latitude: Double,
    val longitude: Double,
    val wifi: List<WifiSample> = emptyList(),
    val cells: List<CellSample> = emptyList(),
    val bluetooth: List<BluetoothSample> = emptyList(),
    val createdAt: Long = System.currentTimeMillis()
) {
    val isEmpty: Boolean get() = wifi.isEmpty() && cells.isEmpty() && bluetooth.isEmpty()

    /** 主服务小区：标了 registered 的那个，没有就取信号最强的。 */
    fun servingCell(): CellSample? = cells.firstOrNull { it.registered } ?: cells.maxByOrNull { it.dbm }
}

package com.loclab.freelocation.env

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.CellIdentityNr
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellSignalStrengthNr
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.loclab.freelocation.data.model.BluetoothSample
import com.loclab.freelocation.data.model.CellSample
import com.loclab.freelocation.data.model.CellType
import com.loclab.freelocation.data.model.WifiSample
import com.loclab.freelocation.util.AppDispatchers
import com.loclab.freelocation.util.DiagnosticLogger
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * 采集当前位置周边真实的 Wi‑Fi、基站和蓝牙，供环境快照保存与回放。
 * 三类并行采集；每一类都按系统版本检查各自的权限，没权限或硬件不支持就返回空列表并在结果里说明，不抛异常。
 */
object EnvironmentScanner {

    private const val TAG = "EnvScan"
    private const val WIFI_SCAN_TIMEOUT_MS = 8_000L
    private const val CELL_TIMEOUT_MS = 5_000L
    private const val BLE_SCAN_MS = 6_000L
    private const val MAX_WIFI = 40
    private const val MAX_CELLS = 20
    private const val MAX_BT = 30

    /** 某一类没采到的原因，界面据此提示用户。 */
    enum class Skip { NO_PERMISSION, DISABLED, UNSUPPORTED }

    data class Result(
        val wifi: List<WifiSample>,
        val cells: List<CellSample>,
        val bluetooth: List<BluetoothSample>,
        val wifiSkip: Skip? = null,
        val cellSkip: Skip? = null,
        val bluetoothSkip: Skip? = null
    )

    /** 采集需要的运行时权限（按系统版本），界面在采集前统一申请。 */
    fun requiredPermissions(): Array<String> = buildList {
        add(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        }
    }.toTypedArray()

    suspend fun scan(context: Context): Result = coroutineScope {
        val app = context.applicationContext
        val wifi = async(AppDispatchers.io) { scanWifi(app) }
        val cells = async(AppDispatchers.io) { scanCells(app) }
        val bt = async(AppDispatchers.io) { scanBluetooth(app) }
        val (w, wSkip) = wifi.await()
        val (c, cSkip) = cells.await()
        val (b, bSkip) = bt.await()
        DiagnosticLogger.log(TAG, "scan done: wifi=${w.size} cells=${c.size} bt=${b.size} skips=$wSkip/$cSkip/$bSkip")
        Result(w, c, b, wSkip, cSkip, bSkip)
    }

    // ---------------- Wi‑Fi ----------------

    @SuppressLint("MissingPermission")
    private suspend fun scanWifi(ctx: Context): Pair<List<WifiSample>, Skip?> {
        if (!granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) return emptyList<WifiSample>() to Skip.NO_PERMISSION
        val wm = ctx.getSystemService(WifiManager::class.java) ?: return emptyList<WifiSample>() to Skip.UNSUPPORTED

        // 主动扫一次；Android 9+ 前台每 2 分钟最多 4 次，被节流时 startScan 返回 false，直接用系统缓存的最近结果
        val fresh = withTimeoutOrNull(WIFI_SCAN_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context, intent: Intent) {
                        runCatching { ctx.unregisterReceiver(this) }
                        if (cont.isActive) cont.resume(true)
                    }
                }
                ContextCompat.registerReceiver(
                    ctx, receiver, IntentFilter(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION), ContextCompat.RECEIVER_EXPORTED
                )
                cont.invokeOnCancellation { runCatching { ctx.unregisterReceiver(receiver) } }
                @Suppress("DEPRECATION")
                val started = runCatching { wm.startScan() }.getOrDefault(false)
                if (!started) {
                    runCatching { ctx.unregisterReceiver(receiver) }
                    if (cont.isActive) cont.resume(false)
                }
            }
        } ?: false

        val list = runCatching { wm.scanResults }.getOrNull().orEmpty()
            .asSequence()
            .filter { !it.BSSID.isNullOrBlank() && it.BSSID != "02:00:00:00:00:00" }
            .sortedByDescending { it.level }
            .distinctBy { it.BSSID.lowercase() }
            .take(MAX_WIFI)
            .map { r ->
                WifiSample(
                    ssid = wifiSsid(r),
                    bssid = r.BSSID.lowercase(),
                    rssi = r.level,
                    frequency = r.frequency,
                    capabilities = r.capabilities.orEmpty()
                )
            }
            .toList()
        DiagnosticLogger.log(TAG, "wifi: fresh=$fresh count=${list.size}")
        // Wi‑Fi 关着且没有「随时扫描」时系统不给结果，提示用户打开
        if (list.isEmpty() && !wm.isWifiEnabled) return list to Skip.DISABLED
        return list to null
    }

    private fun wifiSsid(r: android.net.wifi.ScanResult): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            r.wifiSsid?.toString()?.removeSurrounding("\"").orEmpty()
        } else {
            @Suppress("DEPRECATION")
            r.SSID.orEmpty()
        }

    // ---------------- 基站 ----------------

    @SuppressLint("MissingPermission")
    private suspend fun scanCells(ctx: Context): Pair<List<CellSample>, Skip?> {
        if (!granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) return emptyList<CellSample>() to Skip.NO_PERMISSION
        if (!ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) {
            return emptyList<CellSample>() to Skip.UNSUPPORTED
        }
        val tm = ctx.getSystemService(TelephonyManager::class.java) ?: return emptyList<CellSample>() to Skip.UNSUPPORTED
        // Android 10+ 让基带重新测一次，拿到的比 getAllCellInfo 的缓存新
        val infos: List<CellInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            withTimeoutOrNull(CELL_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    runCatching {
                        tm.requestCellInfoUpdate(ctx.mainExecutor, object : TelephonyManager.CellInfoCallback() {
                            override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                                if (cont.isActive) cont.resume(cellInfo.toList())
                            }

                            override fun onError(errorCode: Int, detail: Throwable?) {
                                if (cont.isActive) cont.resume(emptyList())
                            }
                        })
                    }.onFailure { if (cont.isActive) cont.resume(emptyList()) }
                }
            }.orEmpty().ifEmpty { runCatching { tm.allCellInfo }.getOrNull().orEmpty() }
        } else {
            runCatching { tm.allCellInfo }.getOrNull().orEmpty()
        }
        val operator = runCatching { tm.networkOperatorName }.getOrNull().orEmpty()
        val list = fillPlmn(infos.mapNotNull { toSample(it, operator) })
            .distinctBy { "${it.type}|${it.mcc}${it.mnc}|${it.area}|${it.cid}|${it.code}|${it.channel}" }
            .sortedWith(compareByDescending<CellSample> { it.registered }.thenByDescending { it.dbm })
            .take(MAX_CELLS)
        return list to null
    }

    /** 邻区常拿不到 MCC/MNC：用同制式的服务小区（没有就用任意服务小区）补上，补不上的丢掉。 */
    private fun fillPlmn(list: List<CellSample>): List<CellSample> {
        val serving = list.filter { it.registered && it.mcc.isNotEmpty() && it.mnc.isNotEmpty() }
        return list.mapNotNull { c ->
            if (c.mcc.isNotEmpty() && c.mnc.isNotEmpty()) return@mapNotNull c
            val src = serving.firstOrNull { it.type == c.type } ?: serving.firstOrNull() ?: return@mapNotNull null
            c.copy(mcc = src.mcc, mnc = src.mnc)
        }
    }

    /** 把系统的 CellInfo 换成快照格式。 */
    private fun toSample(info: CellInfo, operator: String): CellSample? = runCatching {
        val reg = info.isRegistered
        when (info) {
            is CellInfoLte -> {
                val id = info.cellIdentity
                val ss = info.cellSignalStrength
                CellSample(
                    type = CellType.LTE,
                    mcc = plmnPart(id, true), mnc = plmnPart(id, false),
                    area = id.tac.validOr(0), cid = id.ci.validOr(0).toLong(),
                    code = id.pci.validOr(0), channel = id.earfcn.validOr(0),
                    dbm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ss.rsrp.validOr(-110) else ss.dbm.validOr(-110),
                    quality = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ss.rsrq.validOr(-12) else -12,
                    registered = reg, operator = if (reg) operator else ""
                )
            }
            is CellInfoGsm -> {
                val id = info.cellIdentity
                val ss = info.cellSignalStrength
                CellSample(
                    type = CellType.GSM,
                    mcc = plmnPart(id, true), mnc = plmnPart(id, false),
                    area = id.lac.validOr(0), cid = id.cid.validOr(0).toLong(),
                    code = id.bsic.validOr(0), channel = id.arfcn.validOr(0),
                    dbm = ss.dbm.validOr(-100),
                    registered = reg, operator = if (reg) operator else ""
                )
            }
            is CellInfoWcdma -> {
                val id = info.cellIdentity
                val ss = info.cellSignalStrength
                CellSample(
                    type = CellType.WCDMA,
                    mcc = plmnPart(id, true), mnc = plmnPart(id, false),
                    area = id.lac.validOr(0), cid = id.cid.validOr(0).toLong(),
                    code = id.psc.validOr(0), channel = id.uarfcn.validOr(0),
                    dbm = ss.dbm.validOr(-100),
                    quality = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ss.ecNo.validOr(0) else 0,
                    registered = reg, operator = if (reg) operator else ""
                )
            }
            else -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && info is CellInfoNr) {
                val id = info.cellIdentity as CellIdentityNr
                val ss = info.cellSignalStrength as CellSignalStrengthNr
                CellSample(
                    type = CellType.NR,
                    mcc = mccOf(id.mccString), mnc = mncOf(id.mncString),
                    area = id.tac.validOr(0), cid = id.nci.takeIf { it != Long.MAX_VALUE } ?: 0L,
                    code = id.pci.validOr(0), channel = id.nrarfcn.validOr(0),
                    dbm = ss.ssRsrp.validOr(-110), quality = ss.ssRsrq.validOr(-12),
                    registered = reg, operator = if (reg) operator else ""
                )
            } else {
                null
            }
        }
    }.getOrNull()?.takeIf { it.mcc.isNotEmpty() || it.cid > 0 }

    private fun mccOf(s: String?): String = s?.takeIf { it.length == 3 && it.all(Char::isDigit) }.orEmpty()
    private fun mncOf(s: String?): String = s?.takeIf { it.length in 2..3 && it.all(Char::isDigit) }.orEmpty()

    /**
     * 取 LTE/GSM/WCDMA 小区的 MCC 或 MNC 字符串。Android 9 起有 mccString/mncString（保留 MNC 前导 0）；
     * 更早只有整数版本，MNC 按两位补 0（中国大陆运营商都是两位）。
     */
    // 参数用 Any：CellIdentity 这个父类 API 28 才有，minSdk 24 上不能出现在签名里
    private fun plmnPart(id: Any, mcc: Boolean): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val str = when (id) {
                is android.telephony.CellIdentityLte -> if (mcc) id.mccString else id.mncString
                is android.telephony.CellIdentityGsm -> if (mcc) id.mccString else id.mncString
                is android.telephony.CellIdentityWcdma -> if (mcc) id.mccString else id.mncString
                else -> null
            }
            return if (mcc) mccOf(str) else mncOf(str)
        }
        @Suppress("DEPRECATION")
        val num = when (id) {
            is android.telephony.CellIdentityLte -> if (mcc) id.mcc else id.mnc
            is android.telephony.CellIdentityGsm -> if (mcc) id.mcc else id.mnc
            is android.telephony.CellIdentityWcdma -> if (mcc) id.mcc else id.mnc
            else -> Int.MAX_VALUE
        }
        if (num == Int.MAX_VALUE || num < 0) return ""
        return if (mcc) num.toString().padStart(3, '0') else num.toString().padStart(2, '0')
    }
    private fun Int.validOr(fallback: Int): Int = if (this == Int.MAX_VALUE || this == Int.MIN_VALUE) fallback else this

    // ---------------- 蓝牙 ----------------

    @SuppressLint("MissingPermission")
    private suspend fun scanBluetooth(ctx: Context): Pair<List<BluetoothSample>, Skip?> {
        if (!ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH)) {
            return emptyList<BluetoothSample>() to Skip.UNSUPPORTED
        }
        val canConnect = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || granted(ctx, Manifest.permission.BLUETOOTH_CONNECT)
        val canScan = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            granted(ctx, Manifest.permission.BLUETOOTH_SCAN)
        } else {
            granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (!canConnect && !canScan) return emptyList<BluetoothSample>() to Skip.NO_PERMISSION
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
            ?: return emptyList<BluetoothSample>() to Skip.UNSUPPORTED
        if (!adapter.isEnabled) return emptyList<BluetoothSample>() to Skip.DISABLED

        val found = LinkedHashMap<String, BluetoothSample>()
        if (canConnect) {
            runCatching { adapter.bondedDevices }.getOrNull().orEmpty().forEach { d ->
                val addr = d.address?.uppercase() ?: return@forEach
                found[addr] = BluetoothSample(
                    name = runCatching { d.name }.getOrNull().orEmpty(),
                    address = addr,
                    bonded = true,
                    le = d.type == BluetoothDevice.DEVICE_TYPE_LE
                )
            }
        }
        if (canScan) {
            bleScan(adapter, canConnect).forEach { s -> if (s.address !in found) found[s.address] = s }
        }
        val list = found.values.sortedWith(compareByDescending<BluetoothSample> { it.bonded }.thenByDescending { it.rssi })
            .take(MAX_BT)
        return list to null
    }

    @SuppressLint("MissingPermission")
    private suspend fun bleScan(adapter: android.bluetooth.BluetoothAdapter, canReadName: Boolean): List<BluetoothSample> {
        val scanner = adapter.bluetoothLeScanner ?: return emptyList()
        val seen = ConcurrentHashMap<String, BluetoothSample>()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = record(result)
            override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::record)

            private fun record(r: ScanResult) {
                val addr = r.device?.address?.uppercase() ?: return
                val name = r.scanRecord?.deviceName
                    ?: if (canReadName) runCatching { r.device.name }.getOrNull() else null
                val prev = seen[addr]
                if (prev == null || r.rssi > prev.rssi) {
                    seen[addr] = BluetoothSample(name = name.orEmpty(), address = addr, rssi = r.rssi, le = true)
                }
            }
        }
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val started = withContext(AppDispatchers.main) {
            runCatching { scanner.startScan(null, settings, callback) }.isSuccess
        }
        if (!started) return emptyList()
        try {
            delay(BLE_SCAN_MS)
        } finally {
            withContext(AppDispatchers.main) { runCatching { scanner.stopScan(callback) } }
        }
        return seen.values.toList()
    }

    private fun granted(ctx: Context, perm: String): Boolean =
        ContextCompat.checkSelfPermission(ctx, perm) == PackageManager.PERMISSION_GRANTED
}

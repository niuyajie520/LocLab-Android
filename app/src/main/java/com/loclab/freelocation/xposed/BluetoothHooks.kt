package com.loclab.freelocation.xposed

import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.loclab.freelocation.data.model.BluetoothSample
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * 蓝牙（开关「蓝牙模拟」）：模拟期间
 * - 挡住真实的 BLE 扫描结果（商场/地铁的 iBeacon 会暴露真实位置）；
 * - 套用了环境快照时，按 1.5 秒间隔把快照里的 BLE 设备回放给正在扫描的回调，stopScan 后停止。
 * 只处理 ScanCallback 形式的扫描；PendingIntent 形式和经典蓝牙发现保持原样。
 */
internal object BluetoothHooks {

    private const val REPLAY_INTERVAL_MS = 1_500L
    private const val CALLBACK_TYPE_ALL_MATCHES = 1

    private val hookedCallbackClasses = ConcurrentHashMap.newKeySet<String>()
    private val activeScans: MutableSet<ScanCallback> = Collections.newSetFromMap(WeakHashMap())
    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** 自己回放时置位，避免被下面挡真实结果的 Hook 一并挡掉。 */
    private val replaying = ThreadLocal<Boolean>()

    private fun active(pkg: String): BridgeConfig? =
        XposedConfigReader.forPackage(pkg)?.takeIf { it.locActive && it.mockBluetooth }

    fun install(pkg: String, cl: ClassLoader) {
        val scanner = XposedHelpers.findClassIfExists("android.bluetooth.le.BluetoothLeScanner", cl) ?: return
        XposedBridge.hookAllMethods(scanner, "startScan", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cb = param.args.lastOrNull() as? ScanCallback ?: return
                hookCallbackClass(pkg, cb.javaClass)
                val cfg = active(pkg) ?: return
                synchronized(activeScans) { activeScans += cb }
                if (cfg.envBluetooth.any { it.le }) scheduleReplay(pkg, cb, 300L)
            }
        })
        XposedBridge.hookAllMethods(scanner, "stopScan", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val cb = param.args.lastOrNull() as? ScanCallback ?: return
                synchronized(activeScans) { activeScans -= cb }
            }
        })
    }

    private fun hookCallbackClass(pkg: String, cls: Class<*>) {
        if (!hookedCallbackClasses.add(cls.name)) return
        runCatching {
            XposedBridge.hookAllMethods(cls, "onScanResult", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (replaying.get() == true) return
                    if (active(pkg) != null) param.setResult(null)
                }
            })
        }
        runCatching {
            XposedBridge.hookAllMethods(cls, "onBatchScanResults", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (replaying.get() == true) return
                    if (active(pkg) != null) param.args[0] = ArrayList<ScanResult>()
                }
            })
        }
    }

    private fun scheduleReplay(pkg: String, cb: ScanCallback, delayMs: Long) {
        main.postDelayed({
            val still = synchronized(activeScans) { cb in activeScans }
            val cfg = active(pkg)
            if (!still || cfg == null) return@postDelayed
            val results = cfg.envBluetooth.filter { it.le }.mapNotNull(::scanResult)
            replaying.set(true)
            try {
                results.forEach { r -> runCatching { cb.onScanResult(CALLBACK_TYPE_ALL_MATCHES, r) } }
            } finally {
                replaying.set(false)
            }
            HookObjects.logOnce("bt:${results.size}", "ble replay ${results.size}/${cfg.envBluetooth.count { it.le }}")
            scheduleReplay(pkg, cb, REPLAY_INTERVAL_MS)
        }, delayMs)
    }

    /** 造一条 BLE 扫描结果：设备 + 只含 Flags 和完整名称的广播包；RSSI 每次 ±3 dB 抖动。 */
    @Suppress("DEPRECATION")
    private fun scanResult(s: BluetoothSample): ScanResult? = runCatching {
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return null
        val device = adapter.getRemoteDevice(s.address)
        val name = s.name.toByteArray(Charsets.UTF_8).take(26).toByteArray()
        val adv = byteArrayOf(2, 0x01, 0x06) +
            (if (name.isNotEmpty()) byteArrayOf((name.size + 1).toByte(), 0x09) + name else ByteArray(0))
        val record = runCatching {
            XposedHelpers.callStaticMethod(Class.forName("android.bluetooth.le.ScanRecord"), "parseFromBytes", adv)
        }.getOrNull() as? android.bluetooth.le.ScanRecord
        val rssi = (if (s.rssi != 0) s.rssi else -75) + ((SystemClock.uptimeMillis() / 97 % 7).toInt() - 3)
        ScanResult(device, record, rssi, SystemClock.elapsedRealtimeNanos())
    }.getOrNull()
}

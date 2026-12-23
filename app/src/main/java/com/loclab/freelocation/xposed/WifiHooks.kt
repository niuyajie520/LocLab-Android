package com.loclab.freelocation.xposed

import android.net.wifi.ScanResult
import android.os.Build
import com.loclab.freelocation.data.model.WifiSample
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers

/** Wi‑Fi：当前连接的 WifiInfo、附近扫描结果 ScanResults、NetworkCapabilities 的 TransportInfo。 */
internal object WifiHooks {

    /**
     * 模拟期间 App 看到的附近 Wi‑Fi：
     * - 模拟连接了某个 Wi‑Fi：它排第一；
     * - 套用了环境快照：快照里采到的整片热点；
     * - 都没有：空列表，防止高德/百度/钉钉用真实热点反查出真实位置。
     */
    internal fun effectiveBssid(cfg: BridgeConfig): String =
        cfg.wifiBssid.ifBlank { OuiMacGenerator.generate(cfg.wifiSsid.hashCode().toLong(), 0) }

    internal fun mockScanResults(cfg: BridgeConfig, real: Any?): List<ScanResult> {
        val out = ArrayList<ScanResult>()
        val connectedBssid = if (cfg.wifiActive && cfg.wifiSsid.isNotBlank()) effectiveBssid(cfg).lowercase() else cfg.wifiBssid.lowercase()
        if (cfg.wifiActive && cfg.wifiSsid.isNotBlank()) {
            val sample = WifiSample(cfg.wifiSsid, effectiveBssid(cfg), cfg.wifiLevel, cfg.wifiFreq, "[WPA2-PSK-CCMP][ESS]")
            val sr = HookObjects.scanResult(sample) ?: reuseFirst(real, cfg)
            if (sr != null) out += sr
        }
        if (cfg.useEnvWifi) {
            val wanted = cfg.envWifi.filter { it.bssid.lowercase() != connectedBssid }
            val built = wanted.mapNotNull(HookObjects::scanResult)
            out += built
            HookObjects.logOnce("wifi:${wanted.size}", "wifi replay ${built.size}/${wanted.size}")
        }
        return out
    }

    /** 造不出新 ScanResult 时的老办法：改写真实结果里的第一条。 */
    private fun reuseFirst(real: Any?, cfg: BridgeConfig): ScanResult? {
        @Suppress("UNCHECKED_CAST")
        val sr = (real as? List<ScanResult>)?.firstOrNull() ?: return null
        return runCatching {
            @Suppress("DEPRECATION")
            sr.SSID = cfg.wifiSsid
            sr.BSSID = cfg.wifiBssid.ifBlank { sr.BSSID }
            sr.frequency = cfg.wifiFreq
            sr.level = cfg.wifiLevel
            sr
        }.getOrNull()
    }

    fun install(pkg: String, cl: ClassLoader) {
        val wifiCls = "android.net.wifi.WifiInfo"
        XposedHelpers.findAndHookMethod(wifiCls, cl, "getSSID", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.wifiActive && cfg.wifiSsid.isNotBlank()) param.setResult("\"${cfg.wifiSsid}\"")
            }
        })
        XposedHelpers.findAndHookMethod(wifiCls, cl, "getBSSID", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.wifiActive && cfg.wifiSsid.isNotBlank()) {
                    param.setResult(effectiveBssid(cfg))
                } else if (cfg.wifiActive && cfg.wifiBssid.isNotBlank()) {
                    param.setResult(cfg.wifiBssid)
                } else if (cfg.locActive) {
                    param.setResult("02:00:00:00:00:00")
                }
            }
        })
        XposedHelpers.findAndHookMethod(wifiCls, cl, "getFrequency", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.wifiActive) param.setResult(cfg.wifiFreq)
            }
        })
        XposedHelpers.findAndHookMethod(wifiCls, cl, "getRssi", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.wifiActive) param.setResult(cfg.wifiLevel)
            }
        })
        runCatching {
            XposedHelpers.findAndHookMethod(
                "android.net.wifi.WifiManager",
                cl,
                "getScanResults",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (!cfg.locActive && !cfg.wifiActive) return
                        param.setResult(mockScanResults(cfg, param.getResult()))
                    }
                }
            )
        }
        // API 29+ NetworkCapabilities.getTransportInfo() also exposes WifiInfo on Android 12+.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                XposedHelpers.findAndHookMethod(
                    "android.net.NetworkCapabilities",
                    cl,
                    "getTransportInfo",
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val cfg = XposedConfigReader.forPackage(pkg) ?: return
                            if (!cfg.wifiActive) return
                            // WifiInfo getters are hooked above; this keeps transport lookups aligned.
                            val info = param.getResult() ?: return
                            if (info.javaClass.name == wifiCls) {
                                param.setResult(info)
                            }
                        }
                    }
                )
            }
        }
    }
}

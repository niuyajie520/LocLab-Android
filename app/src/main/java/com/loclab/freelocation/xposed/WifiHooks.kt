package com.loclab.freelocation.xposed

import android.net.wifi.ScanResult
import android.os.Build
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers

/** Wi‑Fi：当前连接的 WifiInfo、附近扫描结果 ScanResults、NetworkCapabilities 的 TransportInfo。 */
internal object WifiHooks {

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
                if (cfg.wifiActive && cfg.wifiBssid.isNotBlank()) {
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
                        if (!cfg.wifiActive || cfg.wifiSsid.isBlank()) {
                            // Prevent AMap / DingTalk / Baidu from geolocating via real nearby Wi-Fi APs.
                            param.setResult(emptyList<ScanResult>())
                            return
                        }
                        @Suppress("UNCHECKED_CAST")
                        val results = (param.getResult() as? List<ScanResult>)?.toMutableList() ?: return
                        if (results.isNotEmpty()) {
                            val sr = results[0]
                            runCatching {
                                @Suppress("DEPRECATION")
                                sr.SSID = cfg.wifiSsid
                                sr.BSSID = cfg.wifiBssid.ifBlank { sr.BSSID }
                                sr.frequency = cfg.wifiFreq
                                sr.level = cfg.wifiLevel
                            }
                            param.setResult(listOf(sr))
                        }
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

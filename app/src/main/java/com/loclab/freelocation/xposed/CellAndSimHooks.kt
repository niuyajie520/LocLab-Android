package com.loclab.freelocation.xposed

import android.os.Build
import android.os.SystemClock
import android.telephony.CellIdentityLte
import android.telephony.CellInfoLte
import android.telephony.CellSignalStrengthLte
import android.telephony.TelephonyManager
import com.loclab.freelocation.util.CellTowerSynthesizer
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** 基站与 SIM：LTE/GSM 小区构建、运营商与国家码、CellInfo 回调监听（PhoneStateListener / TelephonyCallback）。 */
internal object CellAndSimHooks {

    private val hookedPhoneListenerClasses = ConcurrentHashMap.newKeySet<String>()
    private val hookedTelephonyCallbackClasses = ConcurrentHashMap.newKeySet<String>()

    private fun setFieldIfExists(target: Any, name: String, value: Any?) {
        runCatching { XposedHelpers.findFieldIfExists(target.javaClass, name) }.getOrNull() ?: return
        runCatching {
            when (value) {
                is Int -> XposedHelpers.setIntField(target, name, value)
                is Long -> XposedHelpers.setLongField(target, name, value)
                is Boolean -> XposedHelpers.setBooleanField(target, name, value)
                else -> XposedHelpers.setObjectField(target, name, value)
            }
        }
    }

    private fun buildSingleCellInfoLte(
        cfg: BridgeConfig,
        tac: Int,
        ci: Int,
        pci: Int,
        rsrp: Int,
        rsrq: Int,
        ta: Int,
        registered: Boolean
    ): Any? = runCatching {
        val mccStr = cfg.cellMcc.toString()
        val mncStr = cfg.cellMncStr.ifBlank { cfg.cellMnc.toString().padStart(2, '0') }
        val identity = XposedHelpers.newInstance(CellIdentityLte::class.java)
        setFieldIfExists(identity, "mMccStr", mccStr)
        setFieldIfExists(identity, "mMncStr", mncStr)
        setFieldIfExists(identity, "mMcc", cfg.cellMcc)
        setFieldIfExists(identity, "mMnc", cfg.cellMnc)
        setFieldIfExists(identity, "mCi", ci)
        setFieldIfExists(identity, "mPci", pci)
        setFieldIfExists(identity, "mTac", tac)
        setFieldIfExists(identity, "mEarfcn", cfg.cellEarfcn)
        setFieldIfExists(identity, "mBands", if (cfg.cellBand > 0) intArrayOf(cfg.cellBand) else intArrayOf(3))
        setFieldIfExists(identity, "mBandwidth", 20000)
        setFieldIfExists(identity, "mAlphaLong", cfg.cellOp)
        setFieldIfExists(identity, "mAlphaShort", cfg.cellOp)

        val level = when {
            rsrp >= -85 -> 4
            rsrp >= -95 -> 3
            rsrp >= -105 -> 2
            rsrp >= -115 -> 1
            else -> 0
        }
        val signal = XposedHelpers.newInstance(CellSignalStrengthLte::class.java)
        setFieldIfExists(signal, "mRssi", (rsrp + 22).coerceIn(-113, -51))
        setFieldIfExists(signal, "mRsrp", rsrp)
        setFieldIfExists(signal, "mRsrq", rsrq)
        setFieldIfExists(signal, "mRssnr", if (registered) 12 else 4)
        setFieldIfExists(signal, "mCqi", if (registered) 12 else 8)
        setFieldIfExists(signal, "mTimingAdvance", ta)
        setFieldIfExists(signal, "mLevel", level)

        val info = XposedHelpers.newInstance(CellInfoLte::class.java)
        setFieldIfExists(info, "mRegistered", registered)
        setFieldIfExists(info, "mTimeStamp", SystemClock.elapsedRealtimeNanos())
        setFieldIfExists(info, "mTimeStampType", 0)
        setFieldIfExists(info, "mCellConnectionStatus", if (registered) 1 else 2)
        setFieldIfExists(info, "mCellIdentityLte", identity)
        setFieldIfExists(info, "mCellSignalStrengthLte", signal)
        info
    }.getOrNull()

    private fun buildCellInfoLteList(cfg: BridgeConfig): List<Any> {
        if (!cfg.hasMockCell) return emptyList()
        val out = ArrayList<Any>(3)
        buildSingleCellInfoLte(
            cfg = cfg,
            tac = cfg.cellTac,
            ci = cfg.cellCi,
            pci = cfg.cellPci,
            rsrp = cfg.cellRsrp,
            rsrq = cfg.cellRsrq,
            ta = cfg.cellTa,
            registered = true
        )?.let { out.add(it) }
        CellTowerSynthesizer.decodeNeighbors(cfg.cellNeighbors).forEachIndexed { idx, n ->
            buildSingleCellInfoLte(
                cfg = cfg,
                tac = n.tac,
                ci = n.ci,
                pci = n.pci,
                rsrp = n.rsrpDbm,
                rsrq = n.rsrqDb,
                ta = cfg.cellTa + idx + 1,
                registered = false
            )?.let { out.add(it) }
        }
        return out
    }

    @Suppress("DEPRECATION")
    private fun buildGsmCellLocation(cfg: BridgeConfig): android.telephony.gsm.GsmCellLocation =
        android.telephony.gsm.GsmCellLocation().apply { setLacAndCid(cfg.cellTac, cfg.cellCi) }

    private fun hookPhoneStateListenerClass(pkg: String, listener: Any) {
        val cls = listener.javaClass
        val name = cls.name ?: return
        if (!hookedPhoneListenerClasses.add(name)) return
        runCatching {
            XposedBridge.hookAllMethods(cls, "onCellInfoChanged", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (!cfg.hasMockCell) return
                    if (param.args.isNotEmpty()) {
                        param.args[0] = buildCellInfoLteList(cfg)
                    }
                }
            })
        }
        runCatching {
            XposedBridge.hookAllMethods(cls, "onCellLocationChanged", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (!cfg.hasMockCell) return
                    if (param.args.isNotEmpty()) {
                        param.args[0] = buildGsmCellLocation(cfg)
                    }
                }
            })
        }
    }

    private fun hookTelephonyCallbackClass(pkg: String, callback: Any) {
        val cls = callback.javaClass
        val name = cls.name ?: return
        if (!hookedTelephonyCallbackClasses.add(name)) return
        runCatching {
            XposedBridge.hookAllMethods(cls, "onCellInfoChanged", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (!cfg.hasMockCell) return
                    if (param.args.isNotEmpty()) {
                        param.args[0] = buildCellInfoLteList(cfg)
                    }
                }
            })
        }
    }

    fun install(pkg: String, cl: ClassLoader) {
        val tmCls = "android.telephony.TelephonyManager"
        XposedHelpers.findAndHookMethod(tmCls, cl, "getSimState", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                if (cfg.mockSim) param.setResult(TelephonyManager.SIM_STATE_READY)
            }
        })
        runCatching {
            XposedHelpers.findAndHookMethod(tmCls, cl, "getAllCellInfo", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (cfg.hasMockCell) {
                        val cells = buildCellInfoLteList(cfg)
                        if (cells.isNotEmpty()) param.setResult(cells)
                    }
                }
            })
        }
        runCatching {
            XposedHelpers.findAndHookMethod(tmCls, cl, "getCellLocation", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val cfg = XposedConfigReader.forPackage(pkg) ?: return
                    if (cfg.hasMockCell) {
                        param.setResult(buildGsmCellLocation(cfg))
                    }
                }
            })
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                val cbCls = XposedHelpers.findClassIfExists("android.telephony.TelephonyManager\$CellInfoCallback", cl)
                if (cbCls != null) {
                    XposedHelpers.findAndHookMethod(
                        tmCls,
                        cl,
                        "requestCellInfoUpdate",
                        Executor::class.java,
                        cbCls,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                val cfg = XposedConfigReader.forPackage(pkg) ?: return
                                if (!cfg.hasMockCell) return
                                val executor = param.args.getOrNull(0) as? Executor ?: return
                                val callback = param.args.getOrNull(1) ?: return
                                val cells = buildCellInfoLteList(cfg)
                                executor.execute {
                                    runCatching {
                                        XposedHelpers.callMethod(callback, "onCellInfo", cells)
                                    }
                                }
                                param.setResult(null)
                            }
                        }
                    )
                }
            }
        }

        val tmClass = XposedHelpers.findClassIfExists(tmCls, cl)
        if (tmClass != null) {
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getNetworkOperator", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (cfg.hasMockCell && cfg.plmnNumeric.isNotBlank()) param.setResult(cfg.plmnNumeric)
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getNetworkOperatorName", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (cfg.hasMockCell && cfg.cellOp.isNotBlank()) param.setResult(cfg.cellOp)
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getNetworkCountryIso", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (cfg.hasMockCell && cfg.cellIso.isNotBlank()) param.setResult(cfg.cellIso)
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getSimOperator", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if ((cfg.cellsEnabled || cfg.mockSim) && cfg.locActive && cfg.cellMcc > 0 && cfg.plmnNumeric.isNotBlank()) {
                            param.setResult(cfg.plmnNumeric)
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getSimOperatorName", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if ((cfg.cellsEnabled || cfg.mockSim) && cfg.locActive && cfg.cellMcc > 0 && cfg.cellOp.isNotBlank()) {
                            param.setResult(cfg.cellOp)
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getSimCountryIso", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if ((cfg.cellsEnabled || cfg.mockSim) && cfg.locActive && cfg.cellMcc > 0 && cfg.cellIso.isNotBlank()) {
                            param.setResult(cfg.cellIso)
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "listen", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val listener = param.args.getOrNull(0) ?: return
                        hookPhoneStateListenerClass(pkg, listener)
                    }
                })
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    XposedBridge.hookAllMethods(tmClass, "registerTelephonyCallback", object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val args = param.args ?: return
                            val cb = args.lastOrNull() ?: return
                            hookTelephonyCallbackClass(pkg, cb)
                        }
                    })
                }
            }
        }
    }
}

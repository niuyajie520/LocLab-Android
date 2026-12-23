package com.loclab.freelocation.xposed

import android.os.Build
import android.os.SystemClock
import android.telephony.CellIdentityLte
import android.telephony.CellInfoLte
import android.telephony.CellSignalStrengthLte
import android.telephony.TelephonyManager
import com.loclab.freelocation.util.CellTowerSynthesizer
import com.loclab.freelocation.xposed.HookObjects.setFieldIfExists
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor

/** 基站与 SIM：LTE/GSM 小区构建、运营商与国家码、CellInfo 回调监听（PhoneStateListener / TelephonyCallback）。 */
internal object CellAndSimHooks {

    private val hookedPhoneListenerClasses = ConcurrentHashMap.newKeySet<String>()
    private val hookedTelephonyCallbackClasses = ConcurrentHashMap.newKeySet<String>()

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

    /** 套用了环境快照就回放快照里的真实小区（各制式），否则按坐标合成 LTE 小区簇。 */
    internal fun buildCellInfoList(cfg: BridgeConfig, cl: ClassLoader?): List<Any> {
        if (cfg.useEnvCells) {
            val env = cfg.envCells.mapNotNull { HookObjects.cellInfo(it, cl) }
            HookObjects.logOnce(
                "cell:${cfg.envCells.size}",
                "cell replay ${env.size}/${cfg.envCells.size} " + env.joinToString(",") { it.javaClass.simpleName }
            )
            if (env.isNotEmpty()) return env
        }
        return buildCellInfoLteList(cfg)
    }

    private fun buildCellInfoLteList(cfg: BridgeConfig): List<Any> {
        if (!cfg.locActive || !cfg.cellsEnabled || cfg.cellMcc <= 0) return emptyList()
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
    internal fun buildGsmCellLocation(cfg: BridgeConfig): android.telephony.gsm.GsmCellLocation {
        val serving = cfg.envServingCell?.takeIf { cfg.useEnvCells }
        val lac = serving?.area ?: cfg.cellTac
        val cid = serving?.cid?.and(0xFFFFFFFL)?.toInt() ?: cfg.cellCi
        return android.telephony.gsm.GsmCellLocation().apply { setLacAndCid(lac, cid) }
    }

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
                        param.args[0] = buildCellInfoList(cfg, cls.classLoader)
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
                        param.args[0] = buildCellInfoList(cfg, cls.classLoader)
                    }
                }
            })
        }
    }

    /** SIM 运营商信息跟着网络侧一起改：快照基站，或者开了基站/SIM 模拟且有合成基站。 */
    private fun simSpoofed(cfg: BridgeConfig): Boolean =
        cfg.locActive && (cfg.useEnvCells || ((cfg.cellsEnabled || cfg.mockSim) && cfg.cellMcc > 0))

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
                        val cells = buildCellInfoList(cfg, cl)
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
                                val cells = buildCellInfoList(cfg, cl)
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
                        if (cfg.hasMockCell && cfg.operatorName.isNotBlank()) param.setResult(cfg.operatorName)
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getNetworkCountryIso", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (cfg.hasMockCell && cfg.countryIso.isNotBlank()) param.setResult(cfg.countryIso)
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getSimOperator", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (simSpoofed(cfg) && cfg.plmnNumeric.isNotBlank()) {
                            param.setResult(cfg.plmnNumeric)
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getSimOperatorName", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (simSpoofed(cfg) && cfg.operatorName.isNotBlank()) {
                            param.setResult(cfg.operatorName)
                        }
                    }
                })
            }
            runCatching {
                XposedBridge.hookAllMethods(tmClass, "getSimCountryIso", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val cfg = XposedConfigReader.forPackage(pkg) ?: return
                        if (simSpoofed(cfg) && cfg.countryIso.isNotBlank()) {
                            param.setResult(cfg.countryIso)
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

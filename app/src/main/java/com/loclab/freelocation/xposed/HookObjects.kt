package com.loclab.freelocation.xposed

import android.net.wifi.ScanResult
import android.os.Build
import android.os.SystemClock
import com.loclab.freelocation.data.model.CellSample
import com.loclab.freelocation.data.model.CellType
import com.loclab.freelocation.data.model.WifiSample
import de.robv.android.xposed.XposedHelpers

/**
 * 在被 Hook 的进程里按快照数据造出系统对象（ScanResult、各制式 CellInfo）。
 * 这些类的无参构造多是隐藏 API，不同系统版本字段也不同，所以统一「能设的字段才设」，
 * 没有无参构造时退回 Unsafe.allocateInstance 再补齐关键字段；任何一步失败返回 null，由调用方回退。
 */
internal object HookObjects {

    fun setFieldIfExists(target: Any, name: String, value: Any?) {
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

    private val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** 同一件事每个进程只往 LSPosed 日志写一次，便于确认快照回放在真机上造对象成功。 */
    fun logOnce(key: String, msg: String) {
        if (logged.add(key)) runCatching { de.robv.android.xposed.XposedBridge.log("LocLab env: $msg") }
    }

    private val unsafe: Any? by lazy {
        runCatching {
            val cls = Class.forName("sun.misc.Unsafe")
            val f = listOf("theUnsafe", "THE_ONE").firstNotNullOf { n -> runCatching { cls.getDeclaredField(n) }.getOrNull() }
            f.isAccessible = true
            f.get(null)
        }.getOrNull()
    }

    /** 先试无参构造，失败再不经构造直接分配。 */
    fun newInstance(cls: Class<*>): Any? =
        runCatching { XposedHelpers.newInstance(cls) }.getOrNull()
            ?: runCatching {
                val u = unsafe ?: return null
                u.javaClass.getMethod("allocateInstance", Class::class.java).invoke(u, cls)
            }.getOrNull()

    // ---------------- Wi‑Fi ----------------

    fun scanResult(w: WifiSample): ScanResult? = runCatching {
        val sr = newInstance(ScanResult::class.java) as? ScanResult ?: return null
        @Suppress("DEPRECATION")
        sr.SSID = w.ssid
        sr.BSSID = w.bssid
        sr.level = w.rssi
        sr.frequency = w.frequency
        sr.capabilities = w.capabilities.ifBlank { "[ESS]" }
        sr.timestamp = SystemClock.elapsedRealtime() * 1000L
        setFieldIfExists(sr, "channelWidth", 0)
        setFieldIfExists(sr, "centerFreq0", w.frequency)
        // Android 11+ 的 getWifiSsid() 读 wifiSsid 字段（WifiSsid 隐藏类），只设 SSID 不够
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                val ssidCls = Class.forName("android.net.wifi.WifiSsid")
                val obj = runCatching {
                    XposedHelpers.callStaticMethod(ssidCls, "fromBytes", w.ssid.toByteArray(Charsets.UTF_8))
                }.getOrNull() ?: XposedHelpers.callStaticMethod(ssidCls, "createFromAsciiEncoded", w.ssid)
                setFieldIfExists(sr, "wifiSsid", obj)
            }
        }
        sr
    }.getOrNull()

    // ---------------- 基站 ----------------

    private fun level(type: CellType, dbm: Int): Int = when (type) {
        CellType.LTE, CellType.NR -> when {
            dbm >= -85 -> 4
            dbm >= -95 -> 3
            dbm >= -105 -> 2
            dbm >= -115 -> 1
            else -> 0
        }
        CellType.GSM, CellType.WCDMA -> when {
            dbm >= -77 -> 4
            dbm >= -87 -> 3
            dbm >= -97 -> 2
            dbm >= -107 -> 1
            else -> 0
        }
    }

    private fun fillIdentityBase(id: Any, c: CellSample, typeCode: Int) {
        setFieldIfExists(id, "mType", typeCode)
        setFieldIfExists(id, "mMccStr", c.mcc)
        setFieldIfExists(id, "mMncStr", c.mnc)
        setFieldIfExists(id, "mMcc", c.mcc.toIntOrNull() ?: 0)
        setFieldIfExists(id, "mMnc", c.mnc.toIntOrNull() ?: 0)
        setFieldIfExists(id, "mAlphaLong", c.operator)
        setFieldIfExists(id, "mAlphaShort", c.operator)
        runCatching { XposedHelpers.findFieldIfExists(id.javaClass, "mAdditionalPlmns") }.getOrNull()?.let {
            if (runCatching { XposedHelpers.getObjectField(id, "mAdditionalPlmns") }.getOrNull() == null) {
                setFieldIfExists(id, "mAdditionalPlmns", android.util.ArraySet<String>())
            }
        }
    }

    private fun fillInfoBase(info: Any, registered: Boolean) {
        setFieldIfExists(info, "mRegistered", registered)
        setFieldIfExists(info, "mTimeStamp", SystemClock.elapsedRealtimeNanos())
        setFieldIfExists(info, "mTimeStampType", 0)
        setFieldIfExists(info, "mCellConnectionStatus", if (registered) 1 else 2)
    }

    /** 按快照的一条小区记录造出对应制式的 CellInfo。 */
    fun cellInfo(c: CellSample, cl: ClassLoader?): Any? = runCatching {
        when (c.type) {
            CellType.LTE -> lte(c, cl)
            CellType.GSM -> gsm(c, cl)
            CellType.WCDMA -> wcdma(c, cl)
            CellType.NR -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) nr(c, cl) else null
        }
    }.getOrNull()

    private fun cls(name: String, cl: ClassLoader?): Class<*> = XposedHelpers.findClass(name, cl)

    private fun lte(c: CellSample, cl: ClassLoader?): Any? {
        val id = newInstance(cls("android.telephony.CellIdentityLte", cl)) ?: return null
        fillIdentityBase(id, c, 3)
        setFieldIfExists(id, "mCi", c.cid.toInt())
        setFieldIfExists(id, "mPci", c.code)
        setFieldIfExists(id, "mTac", c.area)
        setFieldIfExists(id, "mEarfcn", c.channel)
        setFieldIfExists(id, "mBands", intArrayOf(lteBand(c.channel)))
        setFieldIfExists(id, "mBandwidth", 20000)
        val ss = newInstance(cls("android.telephony.CellSignalStrengthLte", cl)) ?: return null
        setFieldIfExists(ss, "mRssi", (c.dbm + 22).coerceIn(-113, -51))
        setFieldIfExists(ss, "mSignalStrength", ((c.dbm + 22 + 113) / 2).coerceIn(0, 31))
        setFieldIfExists(ss, "mRsrp", c.dbm)
        setFieldIfExists(ss, "mRsrq", c.quality.takeIf { it != 0 } ?: -10)
        setFieldIfExists(ss, "mRssnr", if (c.registered) 12 else 4)
        setFieldIfExists(ss, "mCqi", if (c.registered) 12 else 8)
        setFieldIfExists(ss, "mTimingAdvance", if (c.registered) 2 else Int.MAX_VALUE)
        setFieldIfExists(ss, "mLevel", level(c.type, c.dbm))
        val info = newInstance(cls("android.telephony.CellInfoLte", cl)) ?: return null
        fillInfoBase(info, c.registered)
        setFieldIfExists(info, "mCellIdentityLte", id)
        setFieldIfExists(info, "mCellSignalStrengthLte", ss)
        return info
    }

    private fun gsm(c: CellSample, cl: ClassLoader?): Any? {
        val id = newInstance(cls("android.telephony.CellIdentityGsm", cl)) ?: return null
        fillIdentityBase(id, c, 1)
        setFieldIfExists(id, "mLac", c.area)
        setFieldIfExists(id, "mCid", c.cid.toInt())
        setFieldIfExists(id, "mArfcn", c.channel)
        setFieldIfExists(id, "mBsic", c.code)
        val ss = newInstance(cls("android.telephony.CellSignalStrengthGsm", cl)) ?: return null
        setFieldIfExists(ss, "mRssi", c.dbm)
        setFieldIfExists(ss, "mSignalStrength", ((c.dbm + 113) / 2).coerceIn(0, 31))
        setFieldIfExists(ss, "mBitErrorRate", 0)
        setFieldIfExists(ss, "mTimingAdvance", if (c.registered) 1 else Int.MAX_VALUE)
        setFieldIfExists(ss, "mLevel", level(c.type, c.dbm))
        val info = newInstance(cls("android.telephony.CellInfoGsm", cl)) ?: return null
        fillInfoBase(info, c.registered)
        setFieldIfExists(info, "mCellIdentityGsm", id)
        setFieldIfExists(info, "mCellSignalStrengthGsm", ss)
        return info
    }

    private fun wcdma(c: CellSample, cl: ClassLoader?): Any? {
        val id = newInstance(cls("android.telephony.CellIdentityWcdma", cl)) ?: return null
        fillIdentityBase(id, c, 4)
        setFieldIfExists(id, "mLac", c.area)
        setFieldIfExists(id, "mCid", c.cid.toInt())
        setFieldIfExists(id, "mPsc", c.code)
        setFieldIfExists(id, "mUarfcn", c.channel)
        val ss = newInstance(cls("android.telephony.CellSignalStrengthWcdma", cl)) ?: return null
        setFieldIfExists(ss, "mRssi", (c.dbm + 10).coerceIn(-113, -51))
        setFieldIfExists(ss, "mSignalStrength", ((c.dbm + 10 + 113) / 2).coerceIn(0, 31))
        setFieldIfExists(ss, "mRscp", c.dbm)
        setFieldIfExists(ss, "mEcNo", c.quality.takeIf { it != 0 } ?: -8)
        setFieldIfExists(ss, "mBitErrorRate", 0)
        setFieldIfExists(ss, "mLevel", level(c.type, c.dbm))
        val info = newInstance(cls("android.telephony.CellInfoWcdma", cl)) ?: return null
        fillInfoBase(info, c.registered)
        setFieldIfExists(info, "mCellIdentityWcdma", id)
        setFieldIfExists(info, "mCellSignalStrengthWcdma", ss)
        return info
    }

    private fun nr(c: CellSample, cl: ClassLoader?): Any? {
        val id = newInstance(cls("android.telephony.CellIdentityNr", cl)) ?: return null
        fillIdentityBase(id, c, 6)
        setFieldIfExists(id, "mNrArfcn", c.channel)
        setFieldIfExists(id, "mPci", c.code)
        setFieldIfExists(id, "mTac", c.area)
        setFieldIfExists(id, "mNci", c.cid)
        setFieldIfExists(id, "mBands", IntArray(0))
        val ss = newInstance(cls("android.telephony.CellSignalStrengthNr", cl)) ?: return null
        setFieldIfExists(ss, "mSsRsrp", c.dbm)
        setFieldIfExists(ss, "mSsRsrq", c.quality.takeIf { it != 0 } ?: -11)
        setFieldIfExists(ss, "mSsSinr", if (c.registered) 18 else 6)
        setFieldIfExists(ss, "mLevel", level(c.type, c.dbm))
        val info = newInstance(cls("android.telephony.CellInfoNr", cl)) ?: return null
        fillInfoBase(info, c.registered)
        setFieldIfExists(info, "mCellIdentity", id)
        setFieldIfExists(info, "mCellSignalStrength", ss)
        return info
    }

    /** 由 EARFCN 推 LTE 频段（3GPP 36.101 下行表里国内常见的几段），推不出给 3。 */
    fun lteBand(earfcn: Int): Int = when (earfcn) {
        in 0..599 -> 1
        in 1200..1949 -> 3
        in 2400..2649 -> 5
        in 3450..3799 -> 8
        in 37750..38249 -> 38
        in 38250..38649 -> 39
        in 38650..39649 -> 40
        in 39650..41589 -> 41
        else -> 3
    }
}

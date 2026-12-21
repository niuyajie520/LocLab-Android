package com.loclab.freelocation.data.store

import android.content.Context
import android.telephony.TelephonyManager
import java.util.Locale
import java.util.TimeZone

/** 判断用户是否在中国大陆，用来决定默认图层。不需要任何权限，结果在进程内缓存。 */
object MapRegion {
    @Volatile private var cached: Boolean? = null

    fun isMainlandChina(context: Context): Boolean = cached ?: detect(context).also { cached = it }

    private fun detect(context: Context): Boolean {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
        // 先看接入的网络，其次 SIM 卡，再看时区，最后看系统语言区域
        val network = runCatching { tm?.networkCountryIso }.getOrNull().orEmpty().lowercase(Locale.US)
        if (network.isNotEmpty()) return network == "cn"
        val sim = runCatching { tm?.simCountryIso }.getOrNull().orEmpty().lowercase(Locale.US)
        if (sim.isNotEmpty()) return sim == "cn"
        val tz = TimeZone.getDefault().id
        if (tz in setOf("Asia/Shanghai", "Asia/Chongqing", "Asia/Harbin", "Asia/Urumqi", "Asia/Kashgar", "PRC")) return true
        return Locale.getDefault().country.equals("CN", ignoreCase = true)
    }
}

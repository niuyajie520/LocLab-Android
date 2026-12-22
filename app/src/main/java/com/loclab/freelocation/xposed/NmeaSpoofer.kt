package com.loclab.freelocation.xposed

import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.Proxy
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.WeakHashMap
import kotlin.math.abs

/**
 * Pure JVM NMEA-0183 formatter & sentence rewriter (`$GPGGA`, `$GPRMC`, `$GPGLL`, `$GPGSA`, `$GPGSV`)
 * plus Xposed listener proxy hooks for `LocationManager` (`addNmeaListener` / `removeNmeaListener`).
 */
object NmeaSpoofer {

    data class NmeaState(
        val active: Boolean,
        val lat: Double,
        val lng: Double,
        val altitudeM: Double = 15.0,
        val speedMps: Double = 0.0,
        val bearingDeg: Float = 0f,
        val satellites: Int = 12
    )

    private val proxyMap: MutableMap<Any, Any> = Collections.synchronizedMap(WeakHashMap())

    fun checksum(body: String): String {
        var sum = 0
        for (ch in body) sum = sum xor ch.code
        return String.format(Locale.US, "%02X", sum and 0xFF)
    }

    fun wrap(body: String): String = "\$$body*${checksum(body)}"

    fun verifyChecksum(sentence: String): Boolean {
        if (!sentence.startsWith("$") || !sentence.contains("*")) return false
        val body = sentence.substring(1, sentence.indexOf('*'))
        val given = sentence.substringAfter('*').trim().uppercase(Locale.US)
        return given.length >= 2 && given.take(2) == checksum(body)
    }

    fun buildGga(
        lat: Double,
        lng: Double,
        altitudeM: Double,
        utcMillis: Long,
        satellites: Int = 12,
        hdop: Float = 0.8f
    ): String {
        val time = formatUtcTime(utcMillis)
        val latStr = formatLat(lat)
        val ns = if (lat >= 0.0) "N" else "S"
        val lngStr = formatLng(lng)
        val ew = if (lng >= 0.0) "E" else "W"
        val body = String.format(
            Locale.US,
            "GPGGA,%s,%s,%s,%s,%s,1,%02d,%.1f,%.1f,M,0.0,M,,",
            time, latStr, ns, lngStr, ew, satellites.coerceIn(4, 24), hdop, altitudeM
        )
        return wrap(body)
    }

    fun buildRmc(
        lat: Double,
        lng: Double,
        speedMps: Double,
        bearingDeg: Float,
        utcMillis: Long
    ): String {
        val time = formatUtcTime(utcMillis)
        val date = formatUtcDate(utcMillis)
        val latStr = formatLat(lat)
        val ns = if (lat >= 0.0) "N" else "S"
        val lngStr = formatLng(lng)
        val ew = if (lng >= 0.0) "E" else "W"
        val knots = speedMps.coerceAtLeast(0.0) * 1.943844
        val track = ((bearingDeg % 360f) + 360f) % 360f
        val body = String.format(
            Locale.US,
            "GPRMC,%s,A,%s,%s,%s,%s,%.2f,%.1f,%s,,,A",
            time, latStr, ns, lngStr, ew, knots, track, date
        )
        return wrap(body)
    }

    fun buildGll(
        lat: Double,
        lng: Double,
        utcMillis: Long
    ): String {
        val time = formatUtcTime(utcMillis)
        val latStr = formatLat(lat)
        val ns = if (lat >= 0.0) "N" else "S"
        val lngStr = formatLng(lng)
        val ew = if (lng >= 0.0) "E" else "W"
        val body = String.format(
            Locale.US,
            "GPGLL,%s,%s,%s,%s,%s,A,A",
            latStr, ns, lngStr, ew, time
        )
        return wrap(body)
    }

    fun buildGsa(
        satellites: Int = 12,
        pdop: Float = 1.1f,
        hdop: Float = 0.8f,
        vdop: Float = 0.9f
    ): String {
        val used = satellites.coerceIn(4, 12)
        val prns = (1..12).joinToString(",") { idx ->
            if (idx <= used) String.format(Locale.US, "%02d", idx) else ""
        }
        val body = String.format(Locale.US, "GPGSA,A,3,%s,%.1f,%.1f,%.1f", prns, pdop, hdop, vdop)
        return wrap(body)
    }

    fun buildGsvSet(satellites: Int = 12): List<String> {
        val count = satellites.coerceIn(4, 16)
        val totalMsgs = (count + 3) / 4
        val out = ArrayList<String>(totalMsgs)
        for (msgIdx in 1..totalMsgs) {
            val sb = StringBuilder()
            sb.append("GPGSV,").append(totalMsgs).append(',').append(msgIdx).append(',')
                .append(String.format(Locale.US, "%02d", count))
            val start = (msgIdx - 1) * 4
            val end = (start + 4).coerceAtMost(count)
            for (i in start until end) {
                val prn = i + 1
                val elev = 30 + (i * 11) % 55
                val azim = (i * 31) % 360
                val snr = 32 + (i * 3) % 14
                sb.append(',')
                    .append(String.format(Locale.US, "%02d,%02d,%03d,%02d", prn, elev, azim, snr))
            }
            out += wrap(sb.toString())
        }
        return out
    }

    fun rewriteSentence(
        sentence: String,
        lat: Double,
        lng: Double,
        altitudeM: Double,
        speedMps: Double,
        bearingDeg: Float,
        utcMillis: Long,
        satellites: Int = 12
    ): String {
        val prefix = sentence.substringBefore(',')
        return when {
            prefix.endsWith("GGA") -> buildGga(lat, lng, altitudeM, utcMillis, satellites)
            prefix.endsWith("RMC") -> buildRmc(lat, lng, speedMps, bearingDeg, utcMillis)
            prefix.endsWith("GLL") -> buildGll(lat, lng, utcMillis)
            prefix.endsWith("GSA") -> buildGsa(satellites)
            else -> sentence
        }
    }

    fun installLocationManagerNmeaHooks(
        classLoader: ClassLoader,
        stateProvider: () -> NmeaState?
    ) {
        val lmCls = XposedHelpers.findClassIfExists("android.location.LocationManager", classLoader) ?: return
        val addHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val args = param.args ?: return
                for (i in args.indices) {
                    val arg = args[i] ?: continue
                    val name = arg.javaClass.name
                    val proxy = when {
                        implementsInterface(arg.javaClass, "android.location.OnNmeaMessageListener") ->
                            createProxy(arg, classLoader, "android.location.OnNmeaMessageListener", 0, stateProvider)
                        name.contains("NmeaListener") ||
                            implementsInterface(arg.javaClass, "android.location.GpsStatus\$NmeaListener") ->
                            createProxy(arg, classLoader, "android.location.GpsStatus\$NmeaListener", 1, stateProvider)
                        else -> null
                    }
                    if (proxy != null && proxy !== arg) {
                        proxyMap[arg] = proxy
                        args[i] = proxy
                    }
                }
            }
        }
        val removeHook = object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val args = param.args ?: return
                for (i in args.indices) {
                    val arg = args[i] ?: continue
                    val proxy = proxyMap.remove(arg)
                    if (proxy != null) {
                        args[i] = proxy
                    }
                }
            }
        }
        runCatching { XposedBridge.hookAllMethods(lmCls, "addNmeaListener", addHook) }
        runCatching { XposedBridge.hookAllMethods(lmCls, "removeNmeaListener", removeHook) }
    }

    private fun createProxy(
        original: Any,
        classLoader: ClassLoader,
        interfaceName: String,
        msgArgIndex: Int,
        stateProvider: () -> NmeaState?
    ): Any {
        val iface = XposedHelpers.findClassIfExists(interfaceName, classLoader) ?: return original
        return Proxy.newProxyInstance(classLoader, arrayOf(iface)) { _, method, args ->
            if (args != null && args.size > msgArgIndex &&
                (method.name == "onNmeaMessage" || method.name == "onNmeaReceived")
            ) {
                val raw = args[msgArgIndex] as? String
                val st = stateProvider()
                if (raw != null && st != null && st.active) {
                    val nextArgs = args.copyOf()
                    nextArgs[msgArgIndex] = rewriteSentence(
                        raw, st.lat, st.lng, st.altitudeM, st.speedMps, st.bearingDeg,
                        System.currentTimeMillis(), st.satellites
                    )
                    return@newProxyInstance method.invoke(original, *nextArgs)
                }
            }
            if (args == null) method.invoke(original) else method.invoke(original, *args)
        }
    }

    private fun implementsInterface(cls: Class<*>, targetName: String): Boolean {
        var cur: Class<*>? = cls
        while (cur != null) {
            if (cur.interfaces.any { it.name == targetName }) return true
            cur = cur.superclass
        }
        return false
    }

    private fun formatLat(lat: Double): String {
        val a = abs(lat)
        val deg = a.toInt()
        val mins = (a - deg) * 60.0
        return String.format(Locale.US, "%02d%07.4f", deg, mins)
    }

    private fun formatLng(lng: Double): String {
        val a = abs(lng)
        val deg = a.toInt()
        val mins = (a - deg) * 60.0
        return String.format(Locale.US, "%03d%07.4f", deg, mins)
    }

    private fun formatUtcTime(utcMillis: Long): String {
        val fmt = SimpleDateFormat("HHmmss.SS", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return fmt.format(Date(utcMillis))
    }

    private fun formatUtcDate(utcMillis: Long): String {
        val fmt = SimpleDateFormat("ddMMyy", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return fmt.format(Date(utcMillis))
    }
}

package com.loclab.freelocation.xposed

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.RouteInfo
import android.os.Binder
import android.os.Build
import android.os.Parcel
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import java.util.Locale

/**
 * system_server Binder 层的 VPN 隐藏（零目标进程注入）：
 * 在 `NetworkCapabilities`、`LinkProperties` 与 `NetworkInfo` 序列化发往 App 之前剥离 VPN 特征。
 * 对所有 UID >= 10000 的普通 App 生效（若用户配置了目标 App 列表，则仅匹配列表内的调用方）；
 * 自身及系统进程（UID < 10000）始终放行。
 */
@Suppress("DEPRECATION")
internal object VpnHideHooks {

    private val VPN_IFACE_PREFIXES = arrayOf(
        "tun", "tap", "ppp", "wg", "utun", "tailscale", "nebula", "clash", "sing", "xray", "ipsec"
    )

    @Volatile private var installed = false

    /** 判断接口名是否为常见 VPN / 代理隧道接口（纯函数，便于单测）。 */
    internal fun isVpnInterfaceName(name: String?): Boolean {
        val n = name?.trim()?.lowercase(Locale.US) ?: return false
        if (n.isEmpty()) return false
        return VPN_IFACE_PREFIXES.any { prefix -> n == prefix || n.startsWith(prefix) }
    }

    /** 判断某个调用 UID/包名是否应隐藏 VPN（纯函数，便于单测）。 */
    internal fun shouldHideVpnForUid(uid: Int, cfg: BridgeConfig, callingPkg: String? = null): Boolean {
        if (!cfg.hideVpn || uid < 10000) return false
        val base = callingPkg?.substringBefore(':')?.takeIf { it.isNotBlank() }
        if (base == LocLabXposedModule.SELF_PACKAGE) return false
        if (cfg.targetedPackages.isNotEmpty()) {
            return base != null && base in cfg.targetedPackages
        }
        return true
    }

    fun install() {
        if (installed) return
        installed = true
        var count = 0
        runCatching { hookNetworkCapabilitiesParcel(); count++ }
            .onFailure { runCatching { XposedBridge.log("LocLab sysvpn nc: ${it.message}") } }
        runCatching { hookLinkPropertiesParcel(); count++ }
            .onFailure { runCatching { XposedBridge.log("LocLab sysvpn lp: ${it.message}") } }
        runCatching { hookNetworkInfoParcel(); count++ }
            .onFailure { runCatching { XposedBridge.log("LocLab sysvpn ni: ${it.message}") } }
        if (count > 0) {
            runCatching { XposedBridge.log("LocLab sysvpn: installed ($count/3)") }
        }
    }

    /**
     * 返回剥离 VPN 传输类型与 VpnTransportInfo 后的副本；无 VPN 特征则返回 null。
     * 绝不修改原始对象，避免影响 system_server 内部状态。
     */
    internal fun sanitizeNetworkCapabilities(nc: NetworkCapabilities): NetworkCapabilities? = runCatching {
        val hasVpn = nc.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val hasVpnInfo = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            runCatching { XposedHelpers.callMethod(nc, "getTransportInfo")?.javaClass?.name == "android.net.VpnTransportInfo" }
                .getOrDefault(false)
        if (!hasVpn && !hasVpnInfo) return null
        val copy = NetworkCapabilities::class.java.getConstructor(NetworkCapabilities::class.java).newInstance(nc)
        if (hasVpn) {
            XposedHelpers.callMethod(copy, "removeTransportType", NetworkCapabilities.TRANSPORT_VPN)
        }
        XposedHelpers.callMethod(copy, "addCapability", NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
        if (hasVpnInfo) {
            runCatching {
                val tiCls = Class.forName("android.net.TransportInfo")
                XposedHelpers.callMethod(copy, "setTransportInfo", arrayOf(tiCls), null)
            }
        }
        copy
    }.getOrNull()

    private fun sanitizeLinkProperties(lp: LinkProperties): LinkProperties? = runCatching {
        val origIface = XposedHelpers.getObjectField(lp, "mIfaceName") as? String
        val isVpnLp = isVpnInterfaceName(origIface)
        @Suppress("UNCHECKED_CAST")
        val origRoutes = XposedHelpers.getObjectField(lp, "mRoutes") as? List<RouteInfo>
        val hasVpnRoute = origRoutes?.any { isVpnInterfaceName(it.`interface`) } == true
        if (!isVpnLp && !hasVpnRoute) return null

        val ctor = LinkProperties::class.java.getDeclaredConstructor(LinkProperties::class.java).apply { isAccessible = true }
        val copy = ctor.newInstance(lp) as LinkProperties
        if (isVpnLp) {
            XposedHelpers.setObjectField(copy, "mIfaceName", null)
            clearMutableListField(copy, "mLinkAddresses")
            clearMutableListField(copy, "mDnses")
        }
        if (hasVpnRoute) {
            @Suppress("UNCHECKED_CAST")
            val routes = XposedHelpers.getObjectField(copy, "mRoutes") as? MutableList<RouteInfo>
            if (routes != null) {
                val kept = routes.filterNot { isVpnInterfaceName(it.`interface`) }
                routes.clear()
                routes.addAll(kept)
            }
        }
        copy
    }.getOrNull()

    private fun clearMutableListField(obj: Any, fieldName: String) {
        runCatching {
            val list = XposedHelpers.getObjectField(obj, fieldName) as? MutableList<*>
            list?.clear()
        }
    }

    private fun sanitizeNetworkInfo(ni: NetworkInfo): NetworkInfo? = runCatching {
        val type = runCatching { XposedHelpers.getObjectField(ni, "mNetworkType") as? Int }.getOrNull() ?: return null
        if (type != ConnectivityManager.TYPE_VPN) return null
        val state = runCatching { XposedHelpers.getObjectField(ni, "mState") as? NetworkInfo.State }.getOrNull()
        val detailed = runCatching { XposedHelpers.getObjectField(ni, "mDetailedState") as? NetworkInfo.DetailedState }.getOrNull()
        if (state == NetworkInfo.State.DISCONNECTED && detailed == NetworkInfo.DetailedState.DISCONNECTED) return null

        val ctor = NetworkInfo::class.java.getDeclaredConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            String::class.java,
            String::class.java
        ).apply { isAccessible = true }
        val copy = ctor.newInstance(ConnectivityManager.TYPE_VPN, 0, "VPN", "") as NetworkInfo
        XposedHelpers.setObjectField(copy, "mState", NetworkInfo.State.DISCONNECTED)
        XposedHelpers.setObjectField(copy, "mDetailedState", NetworkInfo.DetailedState.DISCONNECTED)
        val avail = runCatching { XposedHelpers.getObjectField(ni, "mIsAvailable") as? Boolean }.getOrDefault(false) ?: false
        XposedHelpers.setObjectField(copy, "mIsAvailable", avail)
        copy
    }.getOrNull()

    private fun hookNetworkCapabilitiesParcel() {
        val writingCopy = ThreadLocal<Boolean>()
        XposedHelpers.findAndHookMethod(
            NetworkCapabilities::class.java,
            "writeToParcel",
            Parcel::class.java,
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (writingCopy.get() == true) return
                    val cfg = XposedConfigReader.read()
                    if (!shouldHideVpnForUid(Binder.getCallingUid(), cfg)) return
                    val nc = param.thisObject as? NetworkCapabilities ?: return
                    val copy = sanitizeNetworkCapabilities(nc) ?: return
                    val parcel = param.args.getOrNull(0) as? Parcel ?: return
                    val flags = param.args.getOrNull(1) as? Int ?: 0
                    writingCopy.set(true)
                    try {
                        copy.writeToParcel(parcel, flags)
                        param.setResult(null)
                    } finally {
                        writingCopy.remove()
                    }
                }
            }
        )
    }

    private fun hookLinkPropertiesParcel() {
        val writingCopy = ThreadLocal<Boolean>()
        XposedHelpers.findAndHookMethod(
            LinkProperties::class.java,
            "writeToParcel",
            Parcel::class.java,
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (writingCopy.get() == true) return
                    val cfg = XposedConfigReader.read()
                    if (!shouldHideVpnForUid(Binder.getCallingUid(), cfg)) return
                    val lp = param.thisObject as? LinkProperties ?: return
                    val copy = sanitizeLinkProperties(lp) ?: return
                    val parcel = param.args.getOrNull(0) as? Parcel ?: return
                    val flags = param.args.getOrNull(1) as? Int ?: 0
                    writingCopy.set(true)
                    try {
                        copy.writeToParcel(parcel, flags)
                        param.setResult(null)
                    } finally {
                        writingCopy.remove()
                    }
                }
            }
        )
    }

    private fun hookNetworkInfoParcel() {
        val writingCopy = ThreadLocal<Boolean>()
        XposedHelpers.findAndHookMethod(
            NetworkInfo::class.java,
            "writeToParcel",
            Parcel::class.java,
            Int::class.javaPrimitiveType,
            object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (writingCopy.get() == true) return
                    val cfg = XposedConfigReader.read()
                    if (!shouldHideVpnForUid(Binder.getCallingUid(), cfg)) return
                    val ni = param.thisObject as? NetworkInfo ?: return
                    val copy = sanitizeNetworkInfo(ni) ?: return
                    val parcel = param.args.getOrNull(0) as? Parcel ?: return
                    val flags = param.args.getOrNull(1) as? Int ?: 0
                    writingCopy.set(true)
                    try {
                        copy.writeToParcel(parcel, flags)
                        param.setResult(null)
                    } finally {
                        writingCopy.remove()
                    }
                }
            }
        )
    }
}

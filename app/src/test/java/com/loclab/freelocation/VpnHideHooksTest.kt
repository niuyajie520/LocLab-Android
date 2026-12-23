package com.loclab.freelocation

import com.loclab.freelocation.xposed.BridgeConfig
import com.loclab.freelocation.xposed.LocLabXposedModule
import com.loclab.freelocation.xposed.VpnHideHooks
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnHideHooksTest {

    @Test
    fun recognizesCommonVpnInterfacesAndIgnoresNormalOnes() {
        for (iface in listOf("tun0", "tun1", "tap0", "ppp0", "wg0", "utun2", "tailscale0", "clash0", "ipsec0", "TUN0")) {
            assertTrue("expected VPN iface: $iface", VpnHideHooks.isVpnInterfaceName(iface))
        }
        for (iface in listOf("wlan0", "rmnet_data0", "eth0", "lo", "dummy0", "", "   ", null)) {
            assertFalse("expected non-VPN iface: $iface", VpnHideHooks.isVpnInterfaceName(iface))
        }
    }

    @Test
    fun hidesVpnOnlyWhenEnabledAndForQualifyingUids() {
        val off = BridgeConfig(hideVpn = false)
        assertFalse(VpnHideHooks.shouldHideVpnForUid(10198, off, "com.ccb.longjiLife"))

        val onGlobal = BridgeConfig(hideVpn = true)
        assertFalse(VpnHideHooks.shouldHideVpnForUid(0, onGlobal))
        assertFalse(VpnHideHooks.shouldHideVpnForUid(1000, onGlobal))
        assertFalse(VpnHideHooks.shouldHideVpnForUid(9999, onGlobal))
        assertFalse(VpnHideHooks.shouldHideVpnForUid(10199, onGlobal, LocLabXposedModule.SELF_PACKAGE))
        assertTrue(VpnHideHooks.shouldHideVpnForUid(10000, onGlobal))
        assertTrue(VpnHideHooks.shouldHideVpnForUid(10198, onGlobal, "com.ccb.longjiLife"))

        val onTargeted = BridgeConfig(hideVpn = true, targetedPackages = setOf("com.ccb.longjiLife"))
        assertTrue(VpnHideHooks.shouldHideVpnForUid(10198, onTargeted, "com.ccb.longjiLife"))
        assertFalse(VpnHideHooks.shouldHideVpnForUid(10197, onTargeted, "com.icbc"))
        assertFalse(VpnHideHooks.shouldHideVpnForUid(10198, onTargeted, null))
    }
}

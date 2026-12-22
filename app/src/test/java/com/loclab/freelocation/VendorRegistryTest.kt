package com.loclab.freelocation

import com.loclab.freelocation.xposed.vendor.RomFamily
import com.loclab.freelocation.xposed.vendor.SystemComponent
import com.loclab.freelocation.xposed.vendor.VendorProfile
import com.loclab.freelocation.xposed.vendor.VendorRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VendorRegistryTest {

    @Test
    fun detectsMajorRomFamilies() {
        val hyper = VendorProfile("Xiaomi", "Redmi", sdkInt = 35, miOsVersion = "OS2.0")
        assertEquals(RomFamily.HYPEROS_MIUI, hyper.family)
        assertEquals("hyperos", VendorRegistry.select(hyper).id)

        val color15 = VendorProfile("OPPO", "OnePlus", sdkInt = 35, colorOsVersion = "15.0")
        assertEquals(RomFamily.COLOROS, color15.family)
        assertEquals("coloros", VendorRegistry.select(color15).id)

        val color16 = VendorProfile("OPPO", "OPPO", sdkInt = 36, colorOsVersion = "16.0")
        assertEquals(RomFamily.COLOROS, color16.family)
        assertEquals("coloros16", VendorRegistry.select(color16).id)

        val oneUi = VendorProfile("samsung", "samsung", sdkInt = 34, oneUiVersion = "60100")
        assertEquals(RomFamily.ONEUI, oneUi.family)
        assertEquals("oneui", VendorRegistry.select(oneUi).id)

        val aosp = VendorProfile("Google", "google", sdkInt = 35)
        assertEquals(RomFamily.AOSP, aosp.family)
        assertEquals("aosp", VendorRegistry.select(aosp).id)
    }

    @Test
    fun colorOs16PrioritizesOplusClassWithAospFallback() {
        val color16 = VendorProfile("OPPO", "OPPO", sdkInt = 36, colorOsVersion = "16.0")
        val vendor = VendorRegistry.select(color16)
        val candidates = VendorRegistry.classCandidates(SystemComponent.LOCATION_PROVIDER_MANAGER, vendor)
        assertEquals("com.android.server.location.provider.OplusLocationProviderManager", candidates.first())
        assertTrue(candidates.contains("com.android.server.location.provider.LocationProviderManager"))
    }

    @Test
    fun manualOverridePromotesHigherPriorityWithinFamily() {
        val color16 = VendorProfile("OPPO", "OPPO", sdkInt = 36, colorOsVersion = "16.0")
        assertEquals("coloros16", VendorRegistry.select(color16, manualId = "coloros").id)

        val aosp = VendorProfile("Google", "google", sdkInt = 35)
        assertEquals("hyperos", VendorRegistry.select(aosp, manualId = "hyperos").id)
    }

    @Test
    fun exemptPackagesIncludeCommonAndOemServices() {
        val hyperExempt = VendorRegistry.exemptPackages(VendorRegistry.select(VendorProfile("Xiaomi", "Xiaomi", 35)))
        assertTrue("android" in hyperExempt)
        assertTrue("com.xiaomi.metoknlp" in hyperExempt)
        assertTrue("com.miui.powerkeeper" in hyperExempt)

        val colorExempt = VendorRegistry.exemptPackages(VendorRegistry.select(VendorProfile("OPPO", "OPPO", 35)))
        assertTrue("com.oplus.location" in colorExempt)

        val oneUiExempt = VendorRegistry.exemptPackages(VendorRegistry.select(VendorProfile("samsung", "samsung", 34)))
        assertTrue("com.samsung.android.location" in oneUiExempt)
    }
}

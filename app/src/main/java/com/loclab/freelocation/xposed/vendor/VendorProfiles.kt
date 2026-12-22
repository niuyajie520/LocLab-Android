package com.loclab.freelocation.xposed.vendor

import java.util.Locale

enum class RomFamily {
    HYPEROS_MIUI,
    COLOROS,
    ONEUI,
    AOSP
}

enum class SystemComponent {
    LOCATION_MANAGER_SERVICE,
    LOCATION_PROVIDER_MANAGER,
    WIFI_SERVICE,
    WIFI_SCANNER_SERVICE,
    CONNECTIVITY_SERVICE,
    TELEPHONY_PHONE_MANAGER,
    TELEPHONY_REGISTRY,
    APPOPS_SERVICE,
    BLUETOOTH_SCAN_SERVICE
}

data class VendorProfile(
    val manufacturer: String,
    val brand: String,
    val sdkInt: Int,
    val miOsVersion: String = "",
    val miuiVersion: String = "",
    val colorOsVersion: String = "",
    val oneUiVersion: String = ""
) {
    val family: RomFamily = detectFamily()

    private fun detectFamily(): RomFamily {
        val b = brand.lowercase(Locale.US)
        val m = manufacturer.lowercase(Locale.US)
        return when {
            miOsVersion.isNotBlank() || miuiVersion.isNotBlank() ||
                b in setOf("xiaomi", "redmi", "poco") || m == "xiaomi" -> RomFamily.HYPEROS_MIUI

            colorOsVersion.isNotBlank() ||
                b in setOf("oppo", "oneplus", "realme") || m in setOf("oppo", "oneplus", "realme") -> RomFamily.COLOROS

            oneUiVersion.isNotBlank() || b == "samsung" || m == "samsung" -> RomFamily.ONEUI

            else -> RomFamily.AOSP
        }
    }

    companion object {
        fun fromSystemProps(
            manufacturer: String,
            brand: String,
            sdkInt: Int,
            propReader: (String) -> String
        ): VendorProfile = VendorProfile(
            manufacturer = manufacturer,
            brand = brand,
            sdkInt = sdkInt,
            miOsVersion = propReader("ro.mi.os.version.name"),
            miuiVersion = propReader("ro.miui.ui.version.name"),
            colorOsVersion = propReader("ro.build.version.oplusrom").ifBlank { propReader("ro.build.version.opporom") },
            oneUiVersion = propReader("ro.build.version.oneui")
        )
    }
}

interface SystemHookVendor {
    val id: String
    val family: RomFamily
    val priority: Int
    fun matches(profile: VendorProfile): Boolean
    fun classCandidates(component: SystemComponent): List<String> = emptyList()
    fun additionalExemptPackages(): Set<String> = emptySet()
}

object AospVendor : SystemHookVendor {
    override val id = "aosp"
    override val family = RomFamily.AOSP
    override val priority = Int.MIN_VALUE
    override fun matches(profile: VendorProfile) = true

    override fun classCandidates(component: SystemComponent): List<String> = when (component) {
        SystemComponent.LOCATION_MANAGER_SERVICE -> listOf(
            "com.android.server.location.LocationManagerService",
            "com.android.server.LocationManagerService"
        )

        SystemComponent.LOCATION_PROVIDER_MANAGER -> listOf(
            "com.android.server.location.provider.LocationProviderManager"
        )

        SystemComponent.WIFI_SERVICE -> listOf(
            "com.android.server.wifi.WifiServiceImpl",
            "com.android.server.WifiService"
        )

        SystemComponent.WIFI_SCANNER_SERVICE -> listOf(
            "com.android.server.wifi.scanner.WifiScanningServiceImpl"
        )

        SystemComponent.CONNECTIVITY_SERVICE -> listOf(
            "com.android.server.ConnectivityService",
            "com.android.server.connectivity.ConnectivityService"
        )

        SystemComponent.TELEPHONY_PHONE_MANAGER -> listOf(
            "com.android.internal.telephony.PhoneInterfaceManager",
            "com.android.server.telephony.PhoneInterfaceManager",
            "com.android.phone.PhoneInterfaceManager"
        )

        SystemComponent.TELEPHONY_REGISTRY -> listOf(
            "com.android.server.TelephonyRegistry"
        )

        SystemComponent.APPOPS_SERVICE -> listOf(
            "com.android.server.appop.AppOpsService",
            "com.android.server.AppOpsService"
        )

        SystemComponent.BLUETOOTH_SCAN_SERVICE -> listOf(
            "com.android.bluetooth.le_scan.ScanBinder",
            "com.android.bluetooth.gatt.GattService",
            "com.android.bluetooth.btservice.AdapterService"
        )
    }
}

object HyperOsVendor : SystemHookVendor {
    override val id = "hyperos"
    override val family = RomFamily.HYPEROS_MIUI
    override val priority = 100
    override fun matches(profile: VendorProfile) = profile.family == family

    override fun additionalExemptPackages(): Set<String> = setOf(
        "com.xiaomi.metoknlp",
        "com.xiaomi.location.fused",
        "com.xiaomi.aicr",
        "com.xiaomi.hypercomm",
        "com.miui.powerinsight",
        "com.miui.powerkeeper"
    )
}

object ColorOsVendor : SystemHookVendor {
    override val id = "coloros"
    override val family = RomFamily.COLOROS
    override val priority = 90
    override fun matches(profile: VendorProfile) = profile.family == family

    override fun additionalExemptPackages(): Set<String> = setOf(
        "com.oplus.location",
        "com.oplus.locationgeofence",
        "com.oplus.deepthinker"
    )
}

object ColorOs16Vendor : SystemHookVendor {
    override val id = "coloros16"
    override val family = RomFamily.COLOROS
    override val priority = 110
    override fun matches(profile: VendorProfile) = profile.family == family && profile.sdkInt >= 36

    override fun classCandidates(component: SystemComponent): List<String> = when (component) {
        SystemComponent.LOCATION_PROVIDER_MANAGER -> listOf(
            "com.android.server.location.provider.OplusLocationProviderManager",
            "com.android.server.location.provider.LocationProviderManager"
        )

        SystemComponent.BLUETOOTH_SCAN_SERVICE -> listOf(
            "com.android.bluetooth.le_scan.ScanManager",
            "com.android.bluetooth.le_scan.ScanBinder"
        )

        else -> emptyList()
    }

    override fun additionalExemptPackages(): Set<String> = ColorOsVendor.additionalExemptPackages()
}

object OneUiVendor : SystemHookVendor {
    override val id = "oneui"
    override val family = RomFamily.ONEUI
    override val priority = 90
    override fun matches(profile: VendorProfile) = profile.family == family

    override fun additionalExemptPackages(): Set<String> = setOf(
        "com.samsung.android.location",
        "com.sec.location.nsflp2",
        "com.samsung.android.rubin.app"
    )
}

object VendorRegistry {

    val COMMON_EXEMPT_PACKAGES: Set<String> = setOf(
        "android",
        "com.android.systemui",
        "com.android.location.fused",
        "com.android.phone",
        "com.android.bluetooth",
        "com.android.nfc"
    )

    val ALL: List<SystemHookVendor> = listOf(
        ColorOs16Vendor,
        HyperOsVendor,
        ColorOsVendor,
        OneUiVendor,
        AospVendor
    )

    @Volatile
    private var overrideProfile: VendorProfile? = null

    @Volatile
    private var manualOverrideId: String? = null

    fun configure(profile: VendorProfile, manualVendorId: String? = null) {
        overrideProfile = profile
        manualOverrideId = manualVendorId
    }

    val active: SystemHookVendor
        get() = select(overrideProfile ?: VendorProfile("unknown", "unknown", 33), manualOverrideId)

    fun select(profile: VendorProfile, manualId: String? = null): SystemHookVendor {
        if (!manualId.isNullOrBlank() && manualId != "auto") {
            val manual = ALL.firstOrNull { it.id == manualId }
            if (manual != null) {
                return ALL.filter { it.family == manual.family && it.priority > manual.priority && it.matches(profile) }
                    .maxByOrNull { it.priority } ?: manual
            }
        }
        return ALL.filter { it.matches(profile) }.maxByOrNull { it.priority } ?: AospVendor
    }

    fun classCandidates(
        component: SystemComponent,
        vendor: SystemHookVendor = active
    ): List<String> = (vendor.classCandidates(component) + AospVendor.classCandidates(component)).distinct()

    fun exemptPackages(vendor: SystemHookVendor = active): Set<String> =
        COMMON_EXEMPT_PACKAGES + vendor.additionalExemptPackages()
}

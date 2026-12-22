package com.loclab.freelocation.xposed.vendor

import android.os.Build
import de.robv.android.xposed.XposedHelpers

/**
 * Clean Xposed API 82 system service locator backed by [VendorRegistry].
 * Lets `SystemServerHooks` look up OEM-customized service classes without hardcoding vendor branches.
 */
object SystemServiceHooks {

    fun initializeFromBuild(): SystemHookVendor {
        val profile = VendorProfile.fromSystemProps(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT
        ) { key -> readSystemProperty(key) }
        VendorRegistry.configure(profile)
        return VendorRegistry.active
    }

    fun findClass(
        component: SystemComponent,
        classLoader: ClassLoader,
        vendor: SystemHookVendor = VendorRegistry.active
    ): Class<*>? {
        for (name in VendorRegistry.classCandidates(component, vendor)) {
            val found = runCatching { XposedHelpers.findClassIfExists(name, classLoader) }.getOrNull()
            if (found != null) return found
        }
        return null
    }

    fun shouldExempt(packageName: String, vendor: SystemHookVendor = VendorRegistry.active): Boolean {
        val base = packageName.substringBefore(':')
        return base in VendorRegistry.exemptPackages(vendor)
    }

    private fun readSystemProperty(key: String): String = runCatching {
        val sp = Class.forName("android.os.SystemProperties")
        sp.getMethod("get", String::class.java, String::class.java).invoke(null, key, "") as? String ?: ""
    }.getOrDefault("")
}

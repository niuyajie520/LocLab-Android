package com.loclab.freelocation

import com.loclab.freelocation.device.DeviceModelLookup
import com.loclab.freelocation.device.DevicePolicy
import com.loclab.freelocation.device.DevicePresets
import com.loclab.freelocation.device.DeviceProfile
import com.loclab.freelocation.device.DeviceProfileStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceProfileTest {

    @Test
    fun findsPresetsTheWayPeopleSayThem() {
        for (q in listOf("小米17", "小米 17", "mi17", "Xiaomi 17", "25113PN0EC")) {
            assertEquals(q, "Xiaomi 17", DevicePresets.find(q)?.name)
        }
        assertEquals("Xiaomi 17 Pro Max", DevicePresets.find("小米17 Pro Max")?.name)
        assertEquals("REDMI K90 Pro Max", DevicePresets.find("红米K90 Pro Max")?.name)
        assertEquals("HUAWEI Mate 80 Pro Max", DevicePresets.find("Mate80 Pro Max")?.name)
        assertEquals("Samsung Galaxy S26 Ultra", DevicePresets.find("三星 Galaxy S26 Ultra")?.name)
        assertEquals("Pixel 10 Pro", DevicePresets.find("谷歌 Pixel 10 Pro")?.name)
    }

    @Test
    fun neverGuessesWhenTheNameIsNotAnExactMatch() {
        for (q in listOf("", "17", "小米", "小米99", "Pro Max")) assertNull(q, DevicePresets.find(q))
    }

    @Test
    fun presetsAreUniqueAndFindable() {
        val all = DevicePresets.all
        assertEquals(all.size, all.map { it.model }.toSet().size)
        for (p in all) assertEquals(p, DevicePresets.find(p.name))
    }

    @Test
    fun systemPropertiesMatchTheProfile() {
        val mi = DevicePresets.find("小米17")!!.systemProperties()
        assertEquals("25113PN0EC", mi["ro.product.model"])
        assertEquals("25113PN0EC", mi["ro.product.vendor.model"])
        assertEquals("Xiaomi 17", mi["ro.product.marketname"])
        val vivo = DevicePresets.find("vivo X300 Pro")!!.systemProperties()
        assertEquals("vivo X300 Pro", vivo["ro.vivo.market.name"])
        assertEquals("", vivo["ro.product.marketname"])
        assertTrue(mi.keys.none { "fingerprint" in it || "security" in it })
    }

    @Test
    fun customProfileIsValidatedAndFilledIn() {
        val p = DeviceProfile.custom(" 我的手机 ", "Apple", "iPhone18,2")
        assertEquals(DeviceProfile("我的手机", "Apple", "Apple", "iPhone18,2", "iPhone18,2"), p)
        assertThrows(IllegalArgumentException::class.java) { DeviceProfile.custom("x", "Apple", " ") }
        assertThrows(IllegalArgumentException::class.java) { DeviceProfile.custom("x", "", "m") }
        assertThrows(IllegalArgumentException::class.java) { DeviceProfile.custom("x", "b", "a\nb") }
        assertThrows(IllegalArgumentException::class.java) { DeviceProfile.custom("x", "b", "a".repeat(65)) }
    }

    @Test
    fun storedProfileRoundTrips() {
        val p = DevicePresets.all.first()
        val saved = mapOf("name" to p.name, "brand" to p.brand, "manufacturer" to p.manufacturer, "model" to p.model, "device" to p.device)
        assertEquals(p, DeviceProfileStore.read(saved::get))
        assertNull(DeviceProfileStore.read { null })
    }

    @Test
    fun bankingPaymentAndCoreAppsKeepTheRealModel() {
        for (pkg in listOf(
            "com.icbc", "com.ccb.longjiLife", "com.spdbccc.app", "com.eg.android.AlipayGphone", "com.unionpay", "cmb.pb",
            "com.example.mobilebank", "com.android.phone", "com.google.android.gms", "android",
        )) assertFalse(pkg, DevicePolicy.canSpoof(pkg))
        for (pkg in listOf("com.android.settings", "com.tencent.mobileqq", "com.sina.weibo", "com.android.chrome")) {
            assertTrue(pkg, DevicePolicy.canSpoof(pkg))
        }
    }

    private val sample = """
        ## 小米数字系列

        **[`P3`] Xiaomi 17 (`pudding`):**

        `25113PN0EC`: Xiaomi 17

        **[`P12A`] Xiaomi 17T (`chagall`):**

        `M531DA`: Xiaomi 17T

        **[`P1`] Xiaomi 17 Ultra / Xiaomi 17 Ultra by Leica (`nezha`):**

        `2512BPNDAC`: Xiaomi 17 Ultra / Xiaomi 17 Ultra by Leica (非卫星)

        **[`Q11A`] REDMI K100 (`warsaw`) (`warsaw_y`):**

        `M786BC` `M786BD`: REDMI K100
    """.trimIndent()

    private fun lookup(q: String, md: String = sample) = DeviceModelLookup.match(q, DeviceModelLookup.parse(md, DeviceModelLookup.brandOf(q)!!))

    @Test
    fun onlineListGivesTheRealModelCode() {
        assertEquals(DeviceProfile("Xiaomi 17T", "Xiaomi", "Xiaomi", "M531DA", "chagall"), lookup("小米17T").exact)
        assertEquals("2512BPNDAC", lookup("小米 17 Ultra by Leica").exact?.model)
        assertEquals(DeviceProfile("REDMI K100", "Redmi", "Xiaomi", "M786BC", "warsaw"), lookup("红米K100").exact)
        assertEquals("Pixel 9 Pro", lookup("Pixel 9 Pro", "**Pixel 9 Pro (`caiman`):**\n\n`GR83Y`: Pixel 9 Pro (US, mmWave)").exact?.model)
        assertEquals("iPhone18,2", lookup("苹果 iPhone 17 Pro Max", "**[`V54AP`] iPhone 17 Pro Max (`iPhone18,2`):**\n\n`A3527`: iPhone 17 Pro Max").exact?.model)
        assertEquals("CLS-AL00", lookup("Mate 70", "**HUAWEI Mate 70 (`Celestial`):**\n\n`CLS-AL00` `CLS-AL30`: HUAWEI Mate 70").exact?.model)
    }

    @Test
    fun onlineListOffersSimilarNamesInsteadOfGuessing() {
        val r = lookup("小米17 Ult")
        assertNull(r.exact)
        assertEquals(listOf("Xiaomi 17 Ultra", "Xiaomi 17 Ultra by Leica"), r.similar)
        assertNull(DeviceModelLookup.brandOf("随便什么手机"))
    }

    @Test
    fun learnedModelsRoundTripAndSurviveGarbage() {
        val list = DevicePresets.all.take(3)
        assertEquals(list, DeviceProfileStore.decode(DeviceProfileStore.encode(list)))
        assertTrue(DeviceProfileStore.decode("not json").isEmpty())
        assertTrue(DeviceProfileStore.decode(null).isEmpty())
    }
}

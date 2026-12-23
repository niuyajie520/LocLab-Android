package com.loclab.freelocation.device

import java.util.Locale

/**
 * 一台要伪装成的手机。只改「看得见」的机型信息（型号、品牌、市场名），不碰系统指纹（FINGERPRINT）、
 * 安全补丁和硬件信息：那些是系统完整性校验用的，改了只会让 App 和系统更新出问题。
 */
data class DeviceProfile(
    /** 市场名，比如 Xiaomi 17。 */
    val name: String,
    val brand: String,
    val manufacturer: String,
    /** Build.MODEL，比如 25113PN0EC。 */
    val model: String,
    /** Build.DEVICE / Build.PRODUCT；不知道就和 [model] 一样。 */
    val device: String = model,
) {
    /** 这台手机上 SystemProperties 应该读到的值。各分区前缀都要给，不同 App 读的不一样。 */
    fun systemProperties(): Map<String, String> = buildMap {
        for (p in PARTITIONS) {
            put("ro.product.${p}brand", brand)
            put("ro.product.${p}manufacturer", manufacturer)
            put("ro.product.${p}model", model)
            put("ro.product.${p}device", device)
            put("ro.product.${p}name", device)
            put("ro.product.${p}marketname", if (isXiaomi) name else "")
        }
        MARKET_NAME_KEYS[brand.lowercase(Locale.ROOT)]?.let { put(it, name) }
    }

    private val isXiaomi: Boolean get() = manufacturer.equals("Xiaomi", ignoreCase = true)

    companion object {
        private val PARTITIONS = listOf("", "product.", "system.", "system_ext.", "vendor.", "odm.")

        private val MARKET_NAME_KEYS = mapOf(
            "huawei" to "ro.config.marketing_name",
            "honor" to "ro.config.marketing_name",
            "oppo" to "ro.vendor.oplus.market.name",
            "oneplus" to "ro.vendor.oplus.market.name",
            "vivo" to "ro.vivo.market.name",
        )

        const val MAX_LENGTH = 64

        /** 自定义机型。字段不合法抛 IllegalArgumentException。 */
        fun custom(name: String, brand: String, model: String, manufacturer: String = "", device: String = ""): DeviceProfile {
            fun clean(label: String, v: String): String {
                val t = v.trim()
                require(t.length <= MAX_LENGTH) { "$label 太长，最多 $MAX_LENGTH 个字" }
                require(t.none { it.isISOControl() }) { "$label 里有不能用的字符" }
                return t
            }
            val m = clean("model", model)
            val b = clean("brand", brand)
            require(m.isNotEmpty()) { "需要 model" }
            require(b.isNotEmpty()) { "需要 brand" }
            return DeviceProfile(
                name = clean("name", name).ifEmpty { m },
                brand = b,
                manufacturer = clean("manufacturer", manufacturer).ifEmpty { b },
                model = m,
                device = clean("device", device).ifEmpty { m },
            )
        }
    }
}

/** 内置机型。型号代码是公开的入网型号，核对自 github.com/KHwang9883/MobileModels。 */
object DevicePresets {

    private fun xiaomi(name: String, model: String, device: String, brand: String = "Xiaomi") =
        DeviceProfile(name, brand, "Xiaomi", model, device)

    val all: List<DeviceProfile> = listOf(
        xiaomi("Xiaomi 17", "25113PN0EC", "pudding"),
        xiaomi("Xiaomi 17 Pro", "25098PN5AC", "pandora"),
        xiaomi("Xiaomi 17 Pro Max", "2509FPN0BC", "popsicle"),
        xiaomi("Xiaomi 17 Ultra", "2512BPNDAC", "nezha"),
        xiaomi("Xiaomi 18", "M261DB", "venice"),
        xiaomi("Xiaomi 18 Pro", "M610BB", "hongkong"),
        xiaomi("Xiaomi 18 Pro Max", "M154FF", "madrid"),
        xiaomi("Xiaomi 18 Fold", "2608BPX34C", "lhasa"),
        xiaomi("Xiaomi MIX Flip 2", "2505APX7BC", "bixi"),
        xiaomi("REDMI K90 Pro Max", "25102RKBEC", "myron", brand = "Redmi"),
        DeviceProfile("HUAWEI Mate 80 Pro Max", "HUAWEI", "HUAWEI", "SGT-AL10"),
        DeviceProfile("HUAWEI Mate XTs", "HUAWEI", "HUAWEI", "GRL-AL20"),
        DeviceProfile("HUAWEI Pura 80 Ultra", "HUAWEI", "HUAWEI", "LMR-AL10"),
        DeviceProfile("HONOR Magic8 Pro", "HONOR", "HONOR", "BKQ-AN10"),
        DeviceProfile("OPPO Find X9 Pro", "OPPO", "OPPO", "PLG110"),
        DeviceProfile("vivo X300 Pro", "vivo", "vivo", "V2502A", "PD2502"),
        DeviceProfile("OnePlus 15", "OnePlus", "OnePlus", "PLK110"),
        DeviceProfile("Samsung Galaxy S26 Ultra", "samsung", "samsung", "SM-S9480", "m3q"),
        DeviceProfile("Pixel 10 Pro", "google", "Google", "Pixel 10 Pro", "blazer"),
        DeviceProfile("Pixel 10 Pro XL", "google", "Google", "Pixel 10 Pro XL", "mustang"),
    )

    /** 按名字或型号找，「小米17」「Mate80 Pro Max」都能对上。必须整个对上，「小米17」不会变成 17 Pro。 */
    fun find(query: String, list: List<DeviceProfile> = all): DeviceProfile? {
        val q = DeviceNames.norm(query)
        if (q.isEmpty()) return null
        return list.firstOrNull { DeviceNames.norm(it.model) == q } ?: list.firstOrNull { DeviceNames.same(it.name, query) }
    }
}

/** 机型名的比较：忽略大小写、空格和品牌的中英文写法。 */
internal object DeviceNames {
    private val ALIASES = listOf(
        "小米" to "xiaomi", "红米" to "redmi", "华为" to "huawei", "荣耀" to "honor", "一加" to "oneplus",
        "三星" to "samsung", "盖乐世" to "galaxy", "真我" to "realme", "苹果" to "", "谷歌" to "", "google" to "",
    )
    private val BRAND_WORDS = listOf("xiaomi", "redmi", "huawei", "honor", "oppo", "vivo", "samsung", "realme")

    fun norm(s: String): String {
        val t = s.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() || it == '+' }
        return ALIASES.fold(t) { acc, (from, to) -> acc.replace(from, to) }.replace(Regex("^mi(?=\\d)"), "xiaomi")
    }

    fun withoutBrand(normalized: String): String = BRAND_WORDS.fold(normalized) { acc, w -> acc.removePrefix(w) }

    /** 是不是同一款。省略了品牌也算（「Mate 60 Pro」），但只剩数字时不算，「17」说不清是哪家。 */
    fun same(a: String, b: String): Boolean {
        val x = norm(a)
        val y = norm(b)
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        val (short, long) = if (x.length < y.length) x to y else y to x
        return short.any(Char::isLetter) && BRAND_WORDS.any { long == it + short }
    }
}

/** 哪些 App 不改机型。 */
object DevicePolicy {

    /** 按真实机型做功能适配的系统组件，改了会影响打电话、推送和应用下载。 */
    private val SYSTEM = setOf(
        "android", "system", "com.android.phone", "com.android.systemui", "com.android.vending",
        "com.google.android.gms", "com.google.android.gsf", "com.loclab.freelocation",
    )

    /**
     * 银行和支付。它们用机型做设备绑定和风控，换了机型会触发重新验证甚至冻结账户，
     * 所以这里一律保持真实机型，也不提供开关。
     */
    private val FINANCE_PREFIXES = listOf(
        "com.icbc", "com.ccb", "com.chinamworld", "com.android.bankabc", "com.bankcomm", "cmb.pb", "com.cmbchina",
        "com.cmbc", "com.spdb", "cn.com.spdb", "com.cib.", "com.ecitic", "com.citic", "com.cebbank", "com.pingan", "com.hxb",
        "com.cgbchina", "com.psbc", "com.yitong.mbank", "com.unionpay", "com.eg.android.AlipayGphone",
        "com.google.android.apps.walletnfcrel", "com.paypal",
    )

    private val FINANCE_WORDS = Regex("(^|[._])[a-z]*(bank|wallet)[a-z]*", RegexOption.IGNORE_CASE)

    fun isFinance(pkg: String): Boolean =
        FINANCE_PREFIXES.any { pkg.startsWith(it, ignoreCase = true) } || FINANCE_WORDS.containsMatchIn(pkg)

    fun canSpoof(pkg: String): Boolean = pkg !in SYSTEM && !isFinance(pkg)
}

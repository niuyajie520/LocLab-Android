package com.loclab.freelocation.device

import com.loclab.freelocation.util.TileHttp
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 内置里没有的机型，联网到公开机型库 github.com/KHwang9883/MobileModels 查真实型号代码。
 * 只会请求某个品牌的整份列表，不会把用户说的话或手机信息发出去。
 */
object DeviceModelLookup {

    class Result(
        /** 名字整个对上的机型。 */
        val exact: DeviceProfile?,
        /** 没对上时，名字相近的机型名，给用户挑。 */
        val similar: List<String>,
    )

    internal class Brand(val file: String, val brand: String, val manufacturer: String, vararg val words: String)

    /** 按顺序匹配，子品牌写在前面。关键词用 [DeviceNames.norm] 处理过的写法。 */
    private val BRANDS = listOf(
        Brand("xiaomi_cn", "Redmi", "Xiaomi", "redmi"),
        Brand("xiaomi_cn", "Xiaomi", "Xiaomi", "xiaomi"),
        Brand("vivo_cn", "iQOO", "vivo", "iqoo"),
        Brand("vivo_cn", "vivo", "vivo", "vivo"),
        Brand("oneplus", "OnePlus", "OnePlus", "oneplus"),
        Brand("realme_cn", "realme", "realme", "realme"),
        Brand("oppo_cn", "OPPO", "OPPO", "oppo", "findx", "findn", "reno"),
        Brand("honor_cn", "HONOR", "HONOR", "honor", "magic"),
        Brand("huawei_cn", "HUAWEI", "HUAWEI", "huawei", "mate", "pura", "nova"),
        Brand("samsung_cn", "samsung", "samsung", "samsung", "galaxy"),
        Brand("google", "google", "Google", "pixel"),
        Brand("apple_cn", "Apple", "Apple", "iphone", "ipad"),
        Brand("nubia_cn", "nubia", "nubia", "nubia", "红魔", "努比亚"),
        Brand("motorola_cn", "motorola", "motorola", "moto"),
        Brand("nothing", "Nothing", "Nothing", "nothing"),
        Brand("meizu", "meizu", "Meizu", "meizu", "魅族"),
        Brand("sony_cn", "Sony", "Sony", "xperia", "sony", "索尼"),
        Brand("asus_cn", "asus", "asus", "asus", "rog", "华硕"),
        Brand("zte_cn", "ZTE", "ZTE", "zte", "中兴"),
        Brand("lenovo_cn", "Lenovo", "LENOVO", "lenovo", "联想", "拯救者"),
    )

    private val MIRRORS = listOf(
        "https://cdn.jsdelivr.net/gh/KHwang9883/MobileModels@master/brands/",
        "https://raw.githubusercontent.com/KHwang9883/MobileModels/master/brands/",
    )

    private const val MAX_BYTES = 1_000_000L
    private const val MAX_SIMILAR = 8

    internal fun brandOf(query: String): Brand? {
        val q = DeviceNames.norm(query)
        return BRANDS.firstOrNull { b -> b.words.any { it in q } }
    }

    /** 在 IO 线程调用。看不出品牌返回 null，网络不通抛 IOException。 */
    fun search(query: String): Result? {
        val brand = brandOf(query) ?: return null
        return match(query, parse(download(brand.file), brand))
    }

    private fun download(file: String): String {
        val client = TileHttp.client.newBuilder().callTimeout(12, TimeUnit.SECONDS).build()
        var last: IOException? = null
        for (base in MIRRORS) {
            try {
                client.newCall(Request.Builder().url("$base$file.md").build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}")
                    val source = resp.body?.source() ?: throw IOException("空响应")
                    source.request(MAX_BYTES)
                    return source.buffer.readUtf8()
                }
            } catch (e: IOException) {
                last = e
            }
        }
        throw last ?: IOException("没有可用的镜像")
    }

    // **[`P3`] Xiaomi 17 (`pudding`):**
    private val HEADER = Regex("""^\*\*(?:\[[^]]*]\s*)*(.+?)\s*((?:\(`[^`]+`\)\s*)*):\*\*$""")
    // `CLS-AL00` `CLS-AL30`: HUAWEI Mate 70
    private val MODEL = Regex("""^~?`([^`]+)`[^:]*:\s*.+$""")
    private val CODE = Regex("`([^`]+)`")

    /** 每个机型取第一个型号代码（基本款）。 */
    internal fun parse(markdown: String, brand: Brand): List<DeviceProfile> {
        val out = ArrayList<DeviceProfile>()
        var names = emptyList<String>()
        var device = ""
        for (raw in markdown.lineSequence()) {
            val line = raw.trim()
            val h = HEADER.matchEntire(line)
            if (h != null) {
                names = h.groupValues[1].split(" / ").map { it.trim() }.filter { it.isNotEmpty() }
                device = CODE.find(h.groupValues[2])?.groupValues?.get(1).orEmpty()
                continue
            }
            val code = MODEL.matchEntire(line)?.groupValues?.get(1) ?: continue
            for (name in names) {
                val model = when (brand.file) {
                    "google" -> name                      // Pixel 的 Build.MODEL 就是市场名
                    "apple_cn" -> device.ifEmpty { code } // iPhone 用 iPhone18,2 这种标识
                    else -> code
                }
                runCatching { DeviceProfile.custom(name, brand.brand, model, brand.manufacturer, device) }.getOrNull()?.let(out::add)
            }
            names = emptyList()
        }
        return out
    }

    internal fun match(query: String, list: List<DeviceProfile>): Result {
        val q = DeviceNames.norm(query)
        val exact = list.firstOrNull { DeviceNames.same(it.name, query) || DeviceNames.norm(it.model) == q }
        if (exact != null) return Result(exact, emptyList())
        val core = DeviceNames.withoutBrand(q)
        val similar = if (core.isEmpty()) emptyList() else
            list.filter { core in DeviceNames.norm(it.name) }.map { it.name }.distinct().take(MAX_SIMILAR)
        return Result(null, similar)
    }
}

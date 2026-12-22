package com.loclab.freelocation.ai

import com.loclab.freelocation.util.GeoMath
import com.loclab.freelocation.util.GeocoderService

/**
 * 门牌号地址的坐标多是地图服务沿道路「插值」估出来的：同一条路的 16 号可能被放到几公里外。
 * 典型例子：杭州「示例花园小区」在示范西路，地址写作「示范路16号」，单查门牌会落到小区东边约 1.4 km。
 *
 * 这里放判断用的纯函数：是不是纯门牌地址、门牌是从哪个地名搜出来的、候选是不是那个地名本身，
 * 以及什么时候用地名（锚点）的坐标代替门牌插值坐标。
 */
object GeocodeAnchor {

    /** 门牌插值和小区本体相距不到这个距离就算一致，不换。 */
    const val AGREE_METERS = 150.0

    /** 超过这个距离多半不是同一个地方（同名小区在别处），不自动换，只提醒。 */
    const val MAX_ANCHOR_METERS = 5000.0

    private val HOUSE_NUMBER_TAIL = Regex("""(?:大道|大街|路|街|巷|道|弄)\s*[0-9]+(?:\s*[-－—]\s*[0-9]+)?\s*号$""")
    private val STREET_NUMBER = Regex("""[\u4e00-\u9fff]{1,8}(?:大道|大街|路|街|巷|道|弄)\s*[0-9]+(?:\s*[-－—]\s*[0-9]+)?\s*号""")
    private val ROAD = Regex("""([\u4e00-\u9fff]+?)([东西南北中]?)(?:大道|大街|路|街|巷|道|弄)\s*[0-9]""")
    private val POI_SUFFIX = Regex("""(小区|花园|广场|大厦|中心|公寓|家园|新村|社区|府|苑|城|园|庭|居|湾|郡|里|阁|轩)$""")
    private val POI_WORD = Regex("""(小区|花园|广场|大厦|中心|公寓|家园|新村|社区|府|苑|城|园|庭|居|湾|郡|阁|轩|酒店|宾馆|医院|学校|中学|小学|大学|学院|公园|景区|景点|游客中心|入口|南门|北门|东门|西门|站|店|村|馆|寺|厂|市场|商场|超市)""")
    private val FILLER = Regex("""(具体地址|详细地址|门牌号|门牌|地址|位置|在哪里|在哪儿|在哪|怎么走|坐标|经纬度|定位)""")
    private val ADMIN_TOKEN = Regex("""^[\u4e00-\u9fff]{1,8}(省|市|自治州|州|区|县|镇|乡|街道)$""")

    /** "杭州市西湖区示范路16号" → true；"示范路16号示例花园小区"、"示例花园小区" → false。 */
    fun isHouseNumberAddress(q: String): Boolean = HOUSE_NUMBER_TAIL.containsMatchIn(q.trim())

    /** 抽出「路名+门牌号」并去掉空格，用来比较两个地址是不是同一个门牌。 */
    fun streetNumberKey(s: String): String? {
        val stripped = GeocoderService.extractChineseRegionPrefix(s)?.let { s.trim().removePrefix(it) } ?: s
        return STREET_NUMBER.find(stripped)?.value?.replace(Regex("""\s+"""), "")?.replace(Regex("""[－—]"""), "-")
    }

    /** 门牌所在道路的核心两个字："示范路16号"、"示范西路16号" → "示范"。 */
    fun roadCore(q: String): String? {
        val stripped = GeocoderService.extractChineseRegionPrefix(q)?.let { q.trim().removePrefix(it) } ?: q.trim()
        val m = ROAD.find(stripped) ?: return null
        val name = m.groupValues[1]
        val core = if (name.length >= 2) name else name + m.groupValues[2]
        return core.takeLast(2).takeIf { it.length == 2 }
    }

    /**
     * 从 web_search 的搜索词里取出要找的地名："杭州市西湖区 示例花园小区 地址" → "示例花园小区"。
     * 搜索词本身就是门牌地址时返回 null。
     */
    fun subjectOf(searchQuery: String): String? {
        val tokens = searchQuery.trim().split(Regex("""\s+"""))
            .map { it.replace(FILLER, "").trim() }
            .filter { it.isNotEmpty() && !isAdminToken(it) }
        if (tokens.isEmpty()) return null
        val picked = tokens.firstOrNull { POI_WORD.containsMatchIn(it) } ?: tokens.maxByOrNull { it.length }!!
        val stripped = GeocoderService.extractChineseRegionPrefix(picked)?.let { picked.removePrefix(it) } ?: picked
        val subject = stripped.trim()
        if (subject.length < 2 || isHouseNumberAddress(subject)) return null
        return subject
    }

    /** "西湖区"、"杭州市西湖区" 是行政区；"示例花园小区"、"工业园区" 不是。 */
    private fun isAdminToken(t: String): Boolean =
        ADMIN_TOKEN.matches(t) && !POI_WORD.containsMatchIn(t) && !t.endsWith("园区") && !t.endsWith("景区")

    /** "示例花园小区" → "示例花园"：比较候选名称时只看主体字样。 */
    fun subjectCore(subject: String): String {
        val noRegion = GeocoderService.extractChineseRegionPrefix(subject)?.let { subject.removePrefix(it) } ?: subject
        val core = noRegion.replace(POI_SUFFIX, "").trim()
        return if (core.length >= 2) core else noRegion.trim()
    }

    /** 候选的名称/地址里带着目标地名的主体字样，并且不是又一个纯门牌结果。 */
    fun matchesSubject(name: String, address: String, subject: String): Boolean {
        val core = subjectCore(subject)
        if (core.length < 2) return false
        if (isHouseNumberAddress(name) && !name.contains(core)) return false
        return name.contains(core) || address.contains(core)
    }

    enum class Decision { KEEP_ADDRESS, USE_ANCHOR, TOO_FAR }

    /** 门牌插值坐标 vs 地名本体坐标：该不该换成地名的坐标。 */
    fun decide(addrLat: Double, addrLng: Double, anchorLat: Double, anchorLng: Double): Pair<Decision, Double> {
        val d = GeoMath.distanceMeters(addrLat, addrLng, anchorLat, anchorLng)
        val decision = when {
            d < AGREE_METERS -> Decision.KEEP_ADDRESS
            d <= MAX_ANCHOR_METERS -> Decision.USE_ANCHOR
            else -> Decision.TOO_FAR
        }
        return decision to d
    }

    // ---------------- 记住门牌是从哪个地名搜出来的 ----------------

    private const val SUBJECT_CAP = 32
    private val addressSubjects = LinkedHashMap<String, String>(16, 0.75f, true)

    @Volatile
    var lastSearchSubject: String? = null
        private set

    @Synchronized
    fun rememberSearch(searchQuery: String, addresses: Collection<String>) {
        val subject = subjectOf(searchQuery) ?: return
        lastSearchSubject = subject
        rememberAddresses(subject, addresses)
    }

    @Synchronized
    fun rememberAddresses(subject: String, addresses: Collection<String>) {
        for (a in addresses) {
            val key = streetNumberKey(a) ?: continue
            addressSubjects[key] = subject
        }
        while (addressSubjects.size > SUBJECT_CAP) addressSubjects.remove(addressSubjects.keys.first())
    }

    /** geocode 的门牌地址是不是刚才搜索某个地名时抽出来的；是就返回那个地名。 */
    @Synchronized
    fun subjectForAddress(q: String): String? {
        val key = streetNumberKey(q) ?: return null
        return addressSubjects[key]
    }

    @Synchronized
    internal fun resetForTest() {
        addressSubjects.clear()
        lastSearchSubject = null
    }
}

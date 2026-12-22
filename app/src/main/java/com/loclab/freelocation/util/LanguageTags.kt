package com.loclab.freelocation.util

import androidx.core.os.LocaleListCompat

/** 设置页语言选项（auto / en / zh / ar）与 AppCompat 应用语言之间的换算。 */
object LanguageTags {
    const val AUTO = "auto"

    /** 选项值 → BCP-47 语言标签；跟随系统时为 null。 */
    fun toTag(option: String): String? = when (option) {
        "en" -> "en"
        "zh" -> "zh-CN"
        "ar" -> "ar"
        else -> null
    }

    /** BCP-47 语言标签 → 选项值，认不出的归为跟随系统。 */
    fun fromTag(tag: String?): String {
        val lang = tag?.substringBefore('-')?.substringBefore('_')?.lowercase().orEmpty()
        return when (lang) {
            "en" -> "en"
            "zh" -> "zh"
            "ar" -> "ar"
            else -> AUTO
        }
    }

    fun toLocales(option: String): LocaleListCompat =
        toTag(option)?.let { LocaleListCompat.forLanguageTags(it) } ?: LocaleListCompat.getEmptyLocaleList()

    fun fromLocales(locales: LocaleListCompat): String =
        if (locales.isEmpty) AUTO else fromTag(locales[0]?.toLanguageTag())
}

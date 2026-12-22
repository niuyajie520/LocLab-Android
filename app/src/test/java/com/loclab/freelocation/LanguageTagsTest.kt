package com.loclab.freelocation

import com.loclab.freelocation.util.LanguageTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LanguageTagsTest {

    @Test
    fun optionsMapToTags() {
        assertEquals("en", LanguageTags.toTag("en"))
        assertEquals("zh-CN", LanguageTags.toTag("zh"))
        assertEquals("ar", LanguageTags.toTag("ar"))
        assertNull(LanguageTags.toTag(LanguageTags.AUTO))
        assertNull(LanguageTags.toTag("unknown"))
    }

    @Test
    fun tagsMapBackToOptions() {
        assertEquals("zh", LanguageTags.fromTag("zh-CN"))
        assertEquals("zh", LanguageTags.fromTag("zh-Hans-CN"))
        assertEquals("zh", LanguageTags.fromTag("zh_TW"))
        assertEquals("en", LanguageTags.fromTag("en-US"))
        assertEquals("ar", LanguageTags.fromTag("ar-EG"))
        assertEquals(LanguageTags.AUTO, LanguageTags.fromTag("fr-FR"))
        assertEquals(LanguageTags.AUTO, LanguageTags.fromTag(null))
    }
}

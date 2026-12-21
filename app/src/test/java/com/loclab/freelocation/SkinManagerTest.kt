package com.loclab.freelocation

import com.loclab.freelocation.data.store.LocLabPrefs
import com.loclab.freelocation.ui.SkinManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkinManagerTest {

    @Test
    fun pixelSkinFlagsAndThemeResources() {
        assertFalse(SkinManager.isPixelSkin(LocLabPrefs.SKIN_CLASSIC))
        assertFalse(SkinManager.isPixelSkin("unknown"))
        assertTrue(SkinManager.isPixelSkin(LocLabPrefs.SKIN_PIXEL))
        assertTrue(SkinManager.isPixelSkin(LocLabPrefs.SKIN_PIXEL_DYNAMIC))

        assertEquals(R.style.Theme_LocLab, SkinManager.themeResId(LocLabPrefs.SKIN_CLASSIC))
        assertEquals(R.style.Theme_LocLab, SkinManager.themeResId("unknown"))
        assertEquals(R.style.Theme_LocLab_Pixel, SkinManager.themeResId(LocLabPrefs.SKIN_PIXEL))
        assertEquals(R.style.Theme_LocLab_Pixel, SkinManager.themeResId(LocLabPrefs.SKIN_PIXEL_DYNAMIC))
    }
}

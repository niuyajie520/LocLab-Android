package com.loclab.freelocation

import com.loclab.freelocation.engine.SuStyle
import org.junit.Assert.assertArrayEquals
import org.junit.Test

class SuStyleTest {

    @Test
    fun magiskStylePassesCommandAfterDashC() {
        assertArrayEquals(arrayOf("/system/bin/su", "-c", "id"), SuStyle.DASH_C.argv("/system/bin/su", "id"))
    }

    @Test
    fun toyboxStyleRunsShellAsUidZero() {
        assertArrayEquals(
            arrayOf("/system/xbin/su", "0", "sh", "-c", "getenforce && id"),
            SuStyle.UID_SHELL.argv("/system/xbin/su", "getenforce && id")
        )
    }

    @Test
    fun magiskIsTriedFirst() {
        assertArrayEquals(arrayOf(SuStyle.DASH_C, SuStyle.UID_SHELL), SuStyle.entries.toTypedArray())
    }
}

package com.loclab.freelocation

import com.loclab.freelocation.util.BugReport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class BugReportTest {

    @Test
    fun removesPrivateThings() {
        val secret = listOf("31.230416", "-121.473701", "aa:bb:cc:dd:ee:ff", "HomeWifi", "sk-abcdef123456", "hunter2secret", "me@example.com", "ghp_abcdefgh1234")
        val out = BugReport.scrub(
            "start 31.230416,-121.473701 bssid=aa:bb:cc:dd:ee:ff ssid=\"HomeWifi\"\nAuthorization: Bearer sk-abcdef123456\n" +
                "password=hunter2secret user me@example.com ghp_abcdefgh1234"
        )
        for (s in secret) assertFalse("$s 还在：$out", s in out)
    }

    @Test
    fun keepsWhatIsNeededToDebug() {
        val s = "12-22 15:47:01.123 E/LocLab/MockService( 1234): Route rejected: pts=1 total=0.5m\n\tat com.loclab.freelocation.engine.MockLocationService.start(MockLocationService.kt:481)"
        assertEquals(s, BugReport.scrub(s))
    }
}

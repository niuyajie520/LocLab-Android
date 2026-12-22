package com.loclab.freelocation

import com.loclab.freelocation.util.Base64Url
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Base64
import kotlin.random.Random

class Base64UrlTest {

    @Test
    fun matchesJdkUrlEncoderWithoutPadding() {
        val rnd = Random(7)
        for (len in 0..64) {
            val data = rnd.nextBytes(len)
            val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(data)
            assertEquals(expected, Base64Url.encode(data))
            assertArrayEquals(data, Base64Url.decode(expected))
        }
    }

    @Test
    fun decodeAcceptsPaddingAndStandardAlphabet() {
        val data = byteArrayOf(-5, -17, -1, 0, 62, 63)
        assertArrayEquals(data, Base64Url.decode(Base64.getEncoder().encodeToString(data)))
        assertArrayEquals(data, Base64Url.decode(Base64.getUrlEncoder().encodeToString(data)))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsGarbage() {
        Base64Url.decode("ab*d")
    }
}

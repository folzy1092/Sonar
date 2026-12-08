package com.folzy.sonar.core.account

import java.util.Locale
import java.util.TimeZone
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

class BanInfoTest {
    @Test
    fun reasonIsTrimmedClippedAndBlankMeansNone() {
        assertNull(BanInfo.of(null, "  \n ").reason)
        assertEquals("спам", BanInfo.of(null, "  спам ").reason)
        assertEquals(BanInfo.REASON_MAX, BanInfo.of(null, "я".repeat(500)).reason!!.length)
    }

    @Test
    fun onlyBanErrorsMakeBanInfo() {
        val ban = ApiError(403, ApiError.BANNED_CODE, "x", until = 5L, reason = "мат")
        assertEquals(BanInfo(5L, "мат"), BanInfo.from(ban))
        assertNull(BanInfo.from(ApiError(403, "forbidden", "x")))
        assertNull(BanInfo.from(ApiError(401, ApiError.BANNED_CODE, "x")))
    }

    @Test
    fun foreverAndExpiry() {
        assertTrue(BanInfo.of(null, null).isForever)
        assertFalse(BanInfo.of(null, null).isOver(Long.MAX_VALUE))
        assertFalse(BanInfo.of(1000, null).isOver(999))
        assertTrue(BanInfo.of(1000, null).isOver(1000))
    }

    @Test
    fun untilTextIsNullForeverAndFormattedOtherwise() {
        assertNull(BanInfo.of(null, null).untilText(Locale.US))
        val text = BanInfo.of(0L, null).untilText(Locale.US, TimeZone.getTimeZone("UTC"))!!
        assertTrue(text.contains("1/1/70"), text)
    }
}

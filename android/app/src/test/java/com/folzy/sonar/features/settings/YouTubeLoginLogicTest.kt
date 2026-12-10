package com.folzy.sonar.features.settings

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YouTubeLoginLogicTest {
    @Test
    fun `window finishes only on music youtube host`() {
        assertTrue(YouTubeLoginLogic.isMusicPage("music.youtube.com"))
        assertTrue(YouTubeLoginLogic.isMusicPage("MUSIC.YouTube.com"))
        assertFalse(YouTubeLoginLogic.isMusicPage("accounts.google.com"))
        assertFalse(YouTubeLoginLogic.isMusicPage("www.youtube.com"))
        assertFalse(YouTubeLoginLogic.isMusicPage(null))
    }

    @Test
    fun `cookie manager line is split into pairs`() {
        assertEquals(
            listOf("a" to "1", "SAPISID" to "x=y"),
            YouTubeLoginLogic.pairs("a=1;  SAPISID=x=y; broken; =novalue"),
        )
        assertEquals(emptyList(), YouTubeLoginLogic.pairs(null))
        assertEquals(emptyList(), YouTubeLoginLogic.pairs("   "))
    }

    @Test
    fun `header is built once the sign in set SAPISID`() {
        val header = YouTubeLoginLogic.cookieHeader(listOf("VISITOR=v; SAPISID=abc", null, "YSC=y"))
        assertEquals("VISITOR=v; SAPISID=abc; YSC=y", header)
    }

    @Test
    fun `no SAPISID means the sign in is not finished`() {
        assertNull(YouTubeLoginLogic.cookieHeader(listOf("VISITOR=v; YSC=y")))
        assertNull(YouTubeLoginLogic.cookieHeader(listOf(null, "")))
        assertNull(YouTubeLoginLogic.cookieHeader(emptyList()))
    }

    @Test
    fun `same cookie from several addresses keeps the first value`() {
        val header = YouTubeLoginLogic.cookieHeader(listOf("SAPISID=host; a=1", "SAPISID=root; b=2"))
        assertEquals("SAPISID=host; a=1; b=2", header)
    }

    @Test
    fun `only youtube urls are asked for the sign in cookie`() {
        assertTrue(YouTubeLoginLogic.COOKIE_URLS.all { it.contains("youtube.com") })
        assertTrue(YouTubeLoginLogic.FORGET_URLS.none { it.contains("soundcloud") })
        assertTrue(YouTubeLoginLogic.FORGET_URLS.containsAll(YouTubeLoginLogic.COOKIE_URLS))
    }

    @Test
    fun `names are collected from all lines`() {
        assertEquals(setOf("a", "b", "c"), YouTubeLoginLogic.names(listOf("a=1; b=2", null, "c=3; a=4")))
    }

    @Test
    fun `expiry lines cover host, subdomains and the root`() {
        val lines = YouTubeLoginLogic.expiries("__Secure-3PSID", "music.youtube.com")
        assertEquals(4, lines.size)
        assertTrue(lines.all { it.startsWith("__Secure-3PSID=; Max-Age=0;") && it.contains("; Path=/") && it.contains("Secure") })
        assertTrue(lines.any { !it.contains("Domain=") })
        assertTrue(lines.any { it.endsWith("Domain=music.youtube.com") })
        assertTrue(lines.any { it.endsWith("Domain=.music.youtube.com") })
        assertTrue(lines.any { it.endsWith("Domain=.youtube.com") })
    }

    @Test
    fun `expiry lines for a bare root do not repeat`() {
        val lines = YouTubeLoginLogic.expiries("SID", "google.com")
        assertEquals(lines.distinct(), lines)
    }
}

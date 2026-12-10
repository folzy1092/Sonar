package com.folzy.sonar.features.settings

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpotifyLoginLogicTest {
    private val key = "AQD1x_yZ-0123456789abcdefGHIJ"

    @Test
    fun `window finishes only on the open spotify host`() {
        assertTrue(SpotifyLoginLogic.isWebPage("open.spotify.com"))
        assertTrue(SpotifyLoginLogic.isWebPage("OPEN.Spotify.com"))
        assertFalse(SpotifyLoginLogic.isWebPage("accounts.spotify.com"))
        assertFalse(SpotifyLoginLogic.isWebPage("www.spotify.com"))
        assertFalse(SpotifyLoginLogic.isWebPage(null))
    }

    @Test
    fun `sp_dc is read from a cookie manager line`() {
        assertEquals(key, SpotifyLoginLogic.spDc(listOf("sp_t=abc; sp_dc=$key; sp_key=k")))
    }

    @Test
    fun `sp_dc comes from the first address that has it`() {
        assertEquals(key, SpotifyLoginLogic.spDc(listOf(null, "a=1", "sp_dc=$key")))
        assertEquals(key, SpotifyLoginLogic.spDc(listOf("sp_dc=$key", "sp_dc=OTHER-0123456789abcdefghij")))
    }

    @Test
    fun `no sp_dc means the sign in is not finished`() {
        assertNull(SpotifyLoginLogic.spDc(emptyList()))
        assertNull(SpotifyLoginLogic.spDc(listOf(null, "", "   ")))
        assertNull(SpotifyLoginLogic.spDc(listOf("sp_t=abc; sp_key=k")))
        assertNull(SpotifyLoginLogic.spDc(listOf("sp_dc=; other=1")))
    }

    @Test
    fun `a value that does not look like a key does not finish the sign in`() {
        assertNull(SpotifyLoginLogic.spDc(listOf("sp_dc=short")))
        assertNull(SpotifyLoginLogic.spDc(listOf("sp_dc=has space and more than twenty chars")))
        // следующий адрес с настоящим ключом всё же подходит
        assertEquals(key, SpotifyLoginLogic.spDc(listOf("sp_dc=short", "sp_dc=$key")))
    }

    @Test
    fun `a similarly named cookie is not taken for sp_dc`() {
        assertNull(SpotifyLoginLogic.spDc(listOf("not_sp_dc=$key; sp_dc_x=$key")))
    }

    @Test
    fun `only spotify dot com is forgotten`() {
        val hosts = SpotifyLoginLogic.FORGET_URLS.map { LoginCookies.hostOf(it) }
        assertTrue(hosts.isNotEmpty())
        assertTrue(hosts.all { it == "spotify.com" || it.endsWith(".spotify.com") }, "чужие сайты (SoundCloud, YouTube) не трогаем: $hosts")
        assertTrue(SpotifyLoginLogic.COOKIE_URLS.all { it in SpotifyLoginLogic.FORGET_URLS })
        assertTrue("https://open.spotify.com/" in SpotifyLoginLogic.COOKIE_URLS)
    }

    @Test
    fun `expiry lines for spotify cover host, subdomains and the root`() {
        val lines = LoginCookies.expiries("sp_dc", "open.spotify.com")
        assertEquals(4, lines.size)
        assertTrue(lines.all { it.startsWith("sp_dc=; Max-Age=0") && it.endsWith("") && "Secure" in it })
        assertTrue(lines.any { it.endsWith("Domain=.spotify.com") }, "общий корень `.spotify.com`, где живёт sp_dc")
        assertTrue(lines.any { it.endsWith("Domain=open.spotify.com") })
        assertEquals("accounts.spotify.com", LoginCookies.hostOf("https://accounts.spotify.com/"))
    }
}

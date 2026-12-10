package com.folzy.sonar.core.providers

import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.SonarJson
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

/**
 * Spotify без сети — токен, TOTP и ключ. Те же случаи, что `SpotifyTests.swift` (разбор ответов — `SpotifyGQLTest`;
 * вход и плейлисты через ядро — `MusicCoreSpotifyTest`).
 */
class SpotifyTest {
    @Test
    fun totpMatchesRfc6238Vectors() {
        val key = "12345678901234567890".encodeToByteArray()
        assertEquals("287082", SpotifyTotp.totp(key, 59))
        assertEquals("081804", SpotifyTotp.totp(key, 1_111_111_109))
    }

    @Test
    fun totpKeyComesFromCipher() {
        val key = SpotifyTotp.key(SpotifyTotpSecret.DEFAULT.cipher)
        assertEquals("376136387538459893883312310911992847112448894410210511297108", key.decodeToString())
        assertEquals("371599", SpotifyTotp.totp(key, 1_700_000_000))
    }

    @Test
    fun remoteTotpIsTakenOnlyWhenNewerAndSane() {
        fun parse(text: String) = SpotifyTotp.parseRemote(text, current = 61)
        assertEquals(SpotifyTotpSecret(62, listOf(1, 2, 3)), parse("""{"version":62,"cipher":[1,2,3]}"""))
        assertNull(parse("""{"version":61,"cipher":[1]}"""), "та же версия — мимо")
        assertNull(parse("""{"version":5,"cipher":[1]}"""), "старая — мимо")
        assertNull(parse("""{"version":70,"cipher":[]}"""), "пустой шифр")
        assertNull(parse("""{"version":70,"cipher":[300]}"""), "не байт")
        assertNull(parse("""{"version":70,"cipher":[-1]}"""), "отрицательный не байт")
        assertNull(parse("<html>404</html>"))
        assertNull(parse("""{"version":70,"cipher":[${List(200) { "1" }.joinToString(",")}]}"""), "слишком длинный")
    }

    @Test
    fun totpStoreAdoptsNewerFile() {
        val store = SpotifyTotp()
        assertEquals(SpotifyTotpSecret.DEFAULT, store.current)
        assertFalse(store.adopt("""{"version":61,"cipher":[9]}"""))
        assertTrue(store.adopt("""{"version":64,"cipher":[9,8]}"""))
        assertEquals(64, store.current.version)
        assertFalse(store.adopt("""{"version":63,"cipher":[7]}"""), "назад не откатываемся")
    }

    @Test
    fun tokenQueryShape() {
        val query = Spotify.tokenQuery(SpotifyTotpSecret.DEFAULT, 1_700_000_000).toMap()
        assertEquals("371599", query["totp"])
        assertEquals("371599", query["totpServer"])
        assertEquals("61", query["totpVer"])
        assertEquals("web-player", query["productType"])
        assertEquals("init", query["reason"])
    }

    @Test
    fun normalizeAcceptsPrefixAndCookieHeader() {
        val value = "AQBxyz-_0123456789abcdefABCDEF"
        assertEquals(value, Spotify.normalizeSpDc(value))
        assertEquals(value, Spotify.normalizeSpDc("  sp_dc=$value;  "))
        assertEquals(value, Spotify.normalizeSpDc("sp_t=1; sp_dc=$value; sp_key=2"))
        assertEquals(value, Spotify.normalizeSpDc("\"$value\""))
        assertNull(Spotify.normalizeSpDc(""))
        assertNull(Spotify.normalizeSpDc("short"))
        assertNull(Spotify.normalizeSpDc("has space inside the cookie value ok"))
    }

    private fun message(status: Int, body: String): String? = try {
        Spotify.parseToken(status, body, 0)
        null
    } catch (error: ServiceError) {
        error.message
    }

    @Test
    fun parseTokenOk() {
        val ok = Spotify.parseToken(
            200, """{"clientId":"c","accessToken":"BQ1","accessTokenExpirationTimestampMs":1700000000000,"isAnonymous":false}""", 0,
        )
        assertEquals(SpotifyWebToken("BQ1", 1_700_000_000_000), ok)
        assertTrue(ok.isFresh(1_700_000_000_000 - 61_000))
        assertFalse(ok.isFresh(1_700_000_000_000 - 59_000))
    }

    @Test
    fun parseTokenErrorsAreClear() {
        assertEquals(Spotify.SP_DC_BAD, message(200, """{"accessToken":"BQ2","isAnonymous":true}"""))
        assertEquals(Spotify.SP_DC_BAD, message(200, """{"isAnonymous":false}"""))
        assertEquals(Spotify.TOTP_STALE, message(400, "{}"))
        assertEquals(Spotify.TOTP_STALE, message(403, """{"error":"Invalid TOTP"}"""))
        assertEquals("Spotify: слишком много запросов, подожди минуту (HTTP 429)", message(429, ""))
        assertEquals(Spotify.BAD_REPLY, message(200, "not json"))
    }

    @Test
    fun parseTokenDoesNotMistakeTotpInsideAToken() {
        // удачный ответ, где в случайном токене попалось «TOTP», — не «ключ устарел»
        assertEquals("BQxTOTPy", Spotify.parseToken(200, """{"accessToken":"BQxTOTPy","isAnonymous":false}""", 0).accessToken)
    }

    @Test
    fun parseTokenWithoutExpiryLivesHalfAnHour() {
        assertEquals(Spotify.DEFAULT_TOKEN_LIFE_MS, Spotify.parseToken(200, """{"accessToken":"BQ3"}""", 0).expiresAtMs)
    }

    @Test
    fun credsKeepFieldNameAndHideSecret() {
        assertEquals("""{"sp_dc":"x"}""", SonarJson.encodeToString(SpotifyCreds.serializer(), SpotifyCreds("x")))
        assertEquals(SpotifyCreds("abc"), SonarJson.decodeFromString(SpotifyCreds.serializer(), """{"sp_dc":"abc"}"""))
        assertFalse(SpotifyCreds("секретное-значение").toString().contains("секретное"))
        assertFalse(SpotifyWebToken("секретный-токен", 1).toString().contains("секретный"))
    }

    @Test
    fun requireIdAcceptsOnlyBase62Of22() {
        assertEquals("4cOdK2wGLETKBW3PvgPWqT", Spotify.requireId("4cOdK2wGLETKBW3PvgPWqT"))
        for (bad in listOf("", "x", "4cOdK2wGLETKBW3PvgPWq", "4cOdK2wGLETKBW3PvgPWqTT", "4cOdK2wGLETKBW3PvgPW/T", "4cOdK2wGLETKBW3PvgPW?T", "../../etc/passwd/xxxx")) {
            assertEquals(Spotify.BAD_ID, assertFailsWith<ServiceError> { Spotify.requireId(bad) }.message, bad)
        }
    }

    /** Токен кэшируется до конца срока; renew — всегда заново; после clear запоздавший ответ в кэш не попадает. */
    @Test
    fun tokenCache() = runBlocking {
        val now = 1_000L
        val tokens = SpotifyTokens { now }
        val calls = AtomicInteger()
        val fetch: suspend () -> SpotifyWebToken = { SpotifyWebToken("T${calls.incrementAndGet()}", now + 3_600_000) }
        val first = tokens.token(false, fetch)
        val cached = tokens.token(false, fetch)
        val renewed = tokens.token(true, fetch)
        assertEquals(listOf("T1", "T1", "T2"), listOf(first, cached, renewed))

        tokens.clear()
        assertEquals("T3", tokens.token(false, fetch))

        tokens.clear()
        tokens.token(false) {
            tokens.clear() // выход, пока токен ещё в пути
            SpotifyWebToken("LATE", now + 3_600_000)
        }
        assertEquals("T4", tokens.token(false, fetch), "запоздавший токен не закэширован")
    }
}

package com.folzy.sonar.core.share

import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test

/**
 * Ссылка «Поделиться» — те же строки, что у ПК (`windows/src/lib/share.test.ts`, `share-link.ts`) и iPhone. Ожидаемые
 * значения взяты из общего примера `site/src/lib/share-link.fixture.json` и посчитаны кодом ПК (`share-link.ts`) для того же
 * трека; формат менять только вместе с ПК, iPhone и сайтом.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShareLinkTest {
    private val cover = "https://i1.sndcdn.com/artworks-000-t500x500.jpg"
    private val track = Track(
        ref = "sc:247755542",
        title = "Star Shopping",
        artist = "Lil Peep",
        durationMs = 142_300,
        coverUrl = cover,
        url = "https://soundcloud.com/lil_peep/star-shopping?si=tracker",
    )

    // общий пример: ожидаемые строки читаем из файла сайта, а не вписываем (Gradle гоняет тесты из `android/app`)
    private val fixture: JsonObject =
        Json.parseToJsonElement(File("../../site/src/lib/share-link.fixture.json").readText()).jsonObject
    private val fixtureCases: JsonArray = fixture.getValue("cases").jsonArray

    private fun dataOf(o: JsonObject): ShareData {
        fun text(key: String) = o[key]?.jsonPrimitive?.content
        return ShareData(
            t = text("t")!!,
            a = text("a")!!,
            src = text("src")!!,
            ids = o.getValue("ids").jsonObject.mapValues { it.value.jsonPrimitive.content },
            d = o["d"]?.jsonPrimitive?.int,
            c = text("c"),
            sl = text("sl"),
            play = text("play"),
            by = text("by"),
        )
    }

    // cases[0]: трек с двойниками на YouTube и Яндексе
    private val fixtureData = dataOf(fixtureCases[0].jsonObject.getValue("data").jsonObject)

    // тот же трек без двойников — то, что собирает `quickShareLink` (посчитано `shareUrl` ПК)
    private val trackHash = "eyJ2IjoxLCJ0IjoiU3RhciBTaG9wcGluZyIsImEiOiJMaWwgUGVlcCIsImQiOjE0MiwiYyI6Imh0dHBzOi8vaTEuc25kY2RuLmNvbS9hcnR3" +
        "b3Jrcy0wMDAtdDUwMHg1MDAuanBnIiwic3JjIjoic2MiLCJpZHMiOnsic2MiOiIyNDc3NTU1NDIifSwic2wiOiJsaWxfcGVlcC9zdGFyLXNob3BwaW5nIn0"

    private val short = "aB3dE9z"

    @Test
    fun fixtureCasesMatchDesktopLinksByteForByte() {
        assertTrue(fixtureCases.size >= 2)
        for (case in fixtureCases.map { it.jsonObject }) {
            val lang = case.getValue("lang").jsonPrimitive.content
            val url = case.getValue("url").jsonPrimitive.content
            val name = case.getValue("name").jsonPrimitive.content
            assertEquals(url, ShareLinkCodec.url(dataOf(case.getValue("data").jsonObject), lang), name)
            assertEquals(case.getValue("encoded").jsonPrimitive.content, url.substringAfter("/t/#"), name)
        }
    }

    @Test
    fun fixtureShortCasesMatch() {
        val cases = fixture.getValue("short").jsonArray.map { it.jsonObject }
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            val code = case.getValue("code").jsonPrimitive.content
            val lang = case.getValue("lang").jsonPrimitive.content
            assertEquals(case.getValue("url").jsonPrimitive.content, ShareLinkCodec.shortUrl(code, lang))
        }
    }

    @Test
    fun trackWithoutTwinsGivesDesktopLongLink() {
        assertEquals("https://try-sonar.ru/t/#$trackHash", ShareLinkCodec.longLink(track, "ru"))
        assertEquals("https://try-sonar.ru/en/t/#$trackHash", ShareLinkCodec.longLink(track, "en"))
    }

    @Test
    fun trackDataHasNoTrackersAndNoTwins() {
        val data = assertNotNull(ShareLinkCodec.data(track))
        assertEquals(mapOf("sc" to "247755542"), data.ids)
        assertEquals("lil_peep/star-shopping", data.sl)
        assertEquals(142, data.d)
        assertNull(data.play)
        assertFalse(ShareLinkCodec.longLink(track, "ru")!!.contains("si="))
    }

    @Test
    fun foreignCoverIsDropped() {
        assertNull(ShareLinkCodec.data(track.copy(coverUrl = "https://evil.example/a.jpg"))?.c)
        assertNull(ShareLinkCodec.data(track.copy(coverUrl = "http://i1.sndcdn.com/a.jpg"))?.c)
        assertNull(ShareLinkCodec.data(track.copy(coverUrl = "https://user@i1.sndcdn.com/a.jpg"))?.c)
        assertNull(ShareLinkCodec.data(track.copy(coverUrl = "https://i1.sndcdn.com:8080/a.jpg"))?.c)
    }

    @Test
    fun youtubeTrackPlaysOnYoutube() {
        assertEquals("yt", ShareLinkCodec.data(track.copy(ref = "yt:m8QQR-wQA0I", url = null))?.play)
    }

    @Test
    fun yandexTrackHasNoSoundCloudPath() {
        assertNull(ShareLinkCodec.data(track.copy(ref = "ym:1695", url = "https://soundcloud.com/a/b"))?.sl)
    }

    @Test
    fun noDataForLocalVkAndBrokenRefs() {
        for (ref in listOf("local:abc", "vk:1", "sc:abc", "sc:", "nocolon", "yt:short")) {
            assertNull(ShareLinkCodec.data(track.copy(ref = ref)), ref)
        }
    }

    @Test
    fun requestBodyHasNoNickAndMatchesDesktop() {
        val body = ShareLinkCodec.body(ShareData("Star Shopping", "Lil Peep", "sc", mapOf("sc" to "247755542"), 142, cover, "lil_peep/star-shopping", by = "folzy"))
        assertEquals(
            """{"v":1,"t":"Star Shopping","a":"Lil Peep","d":142,"c":"$cover","src":"sc","ids":{"sc":"247755542"},"sl":"lil_peep/star-shopping"}""",
            body,
        )
        val json: JsonElement = ShareLinkCodec.bodyJson(fixtureData)!!
        assertEquals(setOf("v", "t", "a", "d", "c", "src", "ids", "sl", "play"), json.jsonObject.keys)
        assertEquals(listOf("ym", "sc", "yt"), json.jsonObject.getValue("ids").jsonObject.keys.toList())
    }

    @Test
    fun jsonEscapingAndClippingFollowJsStringify() {
        val data = ShareData(
            t = "A \"q\" \\ \n\t\u0001   😀\uD800 ",
            a = "  много   пробелов тут ",
            src = "ym",
            ids = mapOf("ym" to "1695", "sc" to "bad"),
            d = 0,
        )
        assertEquals("""{"v":1,"t":"A \"q\" \\ \u0001 😀\ud800","a":"много пробелов тут","src":"ym","ids":{"ym":"1695"}}""", ShareLinkCodec.body(data))
    }

    @Test
    fun linkTooLongLosesCoverExactlyLikeDesktop() {
        // 160 знаков названия и 100 кириллических в артисте: с обложкой больше 600 — обложка выкидывается (посчитано `shareUrl` ПК)
        val data = ShareData("x".repeat(160), "я".repeat(100), "sc", mapOf("sc" to "247755542"), 142, cover, "lil_peep/star-shopping")
        val expected = "eyJ2IjoxLCJ0IjoieHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eH" +
            "h4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4eHh4" +
            "eHh4eHh4eCIsImEiOiLRj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9" +
            "GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_R" +
            "j9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_Rj9GP0Y_RjyIsImQiOjE0Miwic3JjIjoic2MiLCJpZHMiOnsic2MiOi" +
            "IyNDc3NTU1NDIifSwic2wiOiJsaWxfcGVlcC9zdGFyLXNob3BwaW5nIn0"
        assertEquals(expected, ShareLinkCodec.encode(data))
        val decoded = String(java.util.Base64.getUrlDecoder().decode(expected), Charsets.UTF_8)
        assertFalse(decoded.contains("\"c\":"))
    }

    @Test
    fun clipCutsAtOneHundredSixtyUnitsWithEllipsis() {
        val clipped = ShareLinkCodec.clip("x".repeat(200))
        assertEquals(160, clipped.length)
        assertTrue(clipped.endsWith("…"))
        assertEquals("a b", ShareLinkCodec.clip("  a \n\t b "))
    }

    @Test
    fun badServiceOrEmptyTitleIsNothingToShare() {
        assertNull(ShareLinkCodec.url(ShareData("", "a", "sc", mapOf("sc" to "1")), "ru"))
        assertNull(ShareLinkCodec.url(ShareData("t", "a", "vk", mapOf("vk" to "1")), "ru"))
        assertNull(ShareLinkCodec.body(ShareData("  ", "a", "sc", mapOf("sc" to "1"))))
    }

    @Test
    fun validCodeIsSevenAsciiLettersOrDigits() {
        assertTrue(ShareLinkCodec.validCode("aB3dE9z"))
        assertTrue(ShareLinkCodec.validCode("0000000"))
        for (bad in listOf("", "bad", "aB3dE9", "aB3dE9zz", "aB3dE9z\n", "ab-defg", "аВ3dE9z", "aB3 E9z")) {
            assertFalse(ShareLinkCodec.validCode(bad), "«$bad»")
        }
    }

    @Test
    fun shortUrlHasLanguagePrefixExceptRussian() {
        assertEquals("https://try-sonar.ru/t/aB3dE9z", ShareLinkCodec.shortUrl("aB3dE9z", "ru"))
        assertEquals("https://try-sonar.ru/en/t/0Zz9Kq1", ShareLinkCodec.shortUrl("0Zz9Kq1", "en"))
        assertNull(ShareLinkCodec.shortUrl("bad", "ru"))
    }

    // ——— кэш и быстрая ссылка ———

    private val alice = ShareWho("A")
    private val bob = ShareWho("B")

    @Test
    fun cacheKeepsOnlyValidCodesAndOnlyForSignedIn() {
        val cache = ShareCodeCache()
        assertFalse(cache.put("A", "sc:1", "bad"))
        assertNull(cache.get("A", "sc:1"))
        assertFalse(cache.put(null, "sc:1", short))
        assertTrue(cache.put("A", "sc:1", short))
        assertEquals(short, cache.get("A", "sc:1"))
        assertNull(cache.get("B", "sc:1"))
        assertNull(cache.get(null, "sc:1"))
        cache.clear()
        assertNull(cache.get("A", "sc:1"))
    }

    @Test
    fun serverCodeGivesShortLinkAndSecondCallComesFromCache() = runTest {
        val links = ShareLinks(backgroundScope)
        var calls = 0
        val getCode: ShareCodeGetter = { calls++; short }
        val first = links.quick(track, "ru", getCode, alice)!!
        val second = links.quick(track, "en", getCode, alice)!!
        assertEquals("https://try-sonar.ru/t/$short", first.url)
        assertEquals(ShareLinkKind.Short, first.kind)
        assertEquals("https://try-sonar.ru/en/t/$short", second.url)
        assertEquals(ShareLinkKind.Short, second.kind)
        assertEquals(1, calls)
    }

    @Test
    fun accountsDoNotShareCache() = runTest {
        val links = ShareLinks(backgroundScope)
        var calls = 0
        links.quick(track, "ru", { calls++; short }, alice)
        val other = links.quick(track, "ru", { calls++; "Zz9Kq1b" }, bob)!!
        assertEquals(2, calls)
        assertEquals("https://try-sonar.ru/t/Zz9Kq1b", other.url)
        // у каждого — свой код из своего кэша
        assertEquals("https://try-sonar.ru/t/$short", links.quick(track, "ru", { error("не должен спрашивать") }, alice)!!.url)
        assertEquals("https://try-sonar.ru/t/Zz9Kq1b", links.quick(track, "ru", { error("не должен спрашивать") }, bob)!!.url)
    }

    @Test
    fun signedOutNeitherReadsNorWritesCache() = runTest {
        val links = ShareLinks(backgroundScope)
        var calls = 0
        val noOne = ShareWho(null)
        val first = links.quick(track, "ru", { calls++; short }, noOne)!!
        assertEquals(ShareLinkKind.Short, first.kind)
        // код ответа в кэш не лёг: ни без входа, ни для вошедшего позже
        links.quick(track, "ru", { calls++; short }, noOne)
        links.quick(track, "ru", { calls++; short }, alice)
        assertEquals(3, calls)
    }

    @Test
    fun clearCodesForgetsEverything() = runTest {
        val links = ShareLinks(backgroundScope)
        var calls = 0
        links.quick(track, "ru", { calls++; short }, alice)
        links.clearCodes()
        links.quick(track, "ru", { calls++; short }, alice)
        assertEquals(2, calls)
    }

    @Test
    fun lateCodeAfterAccountChangeIsNotCached() = runTest {
        val links = ShareLinks(backgroundScope)
        var current: String? = "A"
        val who = ShareWho("A") { current }
        val answer = CompletableDeferred<String>()
        val late = async { links.quick(track, "ru", { answer.await() }, who) }
        advanceTimeBy(ShareLinks.QUICK_WAIT_MS + 1)
        runCurrent()
        assertEquals(ShareLinkKind.LongAfterFailure, late.await()!!.kind)
        current = "B"
        answer.complete(short)
        runCurrent()
        var calls = 0
        links.quick(track, "ru", { calls++; short }, alice)
        links.quick(track, "ru", { calls++; short }, bob)
        assertEquals(2, calls)
    }

    @Test
    fun requestBodyIsTheOneWithoutTwins() = runTest {
        var sent: JsonElement? = null
        ShareLinks(backgroundScope).quick(track, "ru", { body -> sent = body; short }, alice)
        assertEquals(ShareLinkCodec.bodyJson(ShareLinkCodec.data(track)!!), sent)
    }

    @Test
    fun serverErrorOrBadCodeGivesLongLinkAfterFailure() = runTest {
        val links = ShareLinks(backgroundScope)
        val failed = links.quick(track, "ru", { error("500") }, alice)!!
        assertEquals("https://try-sonar.ru/t/#$trackHash", failed.url)
        assertEquals(ShareLinkKind.LongAfterFailure, failed.kind)
        val bad = links.quick(track, "ru", { "bad" }, alice)!!
        assertEquals(ShareLinkKind.LongAfterFailure, bad.kind)
        // битый код в кэш не попал: следующий запрос идёт на сервер
        var calls = 0
        val again = links.quick(track, "ru", { calls++; short }, alice)!!
        assertEquals(ShareLinkKind.Short, again.kind)
        assertEquals(1, calls)
    }

    @Test
    fun noServerMeansLongLinkRightAwayAndNoFailure() = runTest {
        val messages = mutableListOf<String>()
        val links = ShareLinks(backgroundScope, note = { messages.add(it) })
        val link = links.quick(track, "ru", getCode = null, who = ShareWho(null))!!
        links.quick(track, "ru", getCode = null, who = alice)
        assertEquals(listOf("signed-out", "offline-or-unavailable"), messages)
        assertEquals("https://try-sonar.ru/t/#$trackHash", link.url)
        assertEquals(ShareLinkKind.Long, link.kind)
    }

    @Test
    fun silentServerGivesLongLinkNotLaterThanQuickWait() = runTest {
        val links = ShareLinks(backgroundScope)
        val link = async { links.quick(track, "ru", { CompletableDeferred<String>().await() }, alice) }
        advanceTimeBy(ShareLinks.QUICK_WAIT_MS - 1)
        assertFalse(link.isCompleted)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(ShareLinkKind.LongAfterFailure, link.await()!!.kind)
        assertEquals(1500L, ShareLinks.QUICK_WAIT_MS)
    }

    @Test
    fun codeArrivingAfterTimeoutStillGoesToCache() = runTest {
        val links = ShareLinks(backgroundScope)
        val answer = CompletableDeferred<String>()
        var calls = 0
        val getCode: ShareCodeGetter = { calls++; answer.await() }
        val late = async { links.quick(track, "ru", getCode, alice) }
        advanceTimeBy(ShareLinks.QUICK_WAIT_MS + 1)
        runCurrent()
        assertEquals(ShareLinkKind.LongAfterFailure, late.await()!!.kind)
        answer.complete(short)
        runCurrent()
        val repeat = links.quick(track, "ru", getCode, alice)!!
        assertEquals(ShareLinkKind.Short, repeat.kind)
        assertEquals("https://try-sonar.ru/t/$short", repeat.url)
        assertEquals(1, calls)
    }

    @Test
    fun invalidLateCodeDoesNotGoToCache() = runTest {
        val links = ShareLinks(backgroundScope)
        val answer = CompletableDeferred<String>()
        val late = async { links.quick(track, "ru", { answer.await() }, alice) }
        advanceTimeBy(ShareLinks.QUICK_WAIT_MS + 1)
        runCurrent()
        late.await()
        answer.complete("nope")
        runCurrent()
        var calls = 0
        links.quick(track, "ru", { calls++; short }, alice)
        assertEquals(1, calls)
    }

    @Test
    fun localTrackHasNothingToShare() = runTest {
        var calls = 0
        assertNull(ShareLinks(backgroundScope).quick(track.copy(ref = "local:abc"), "ru", { calls++; short }, alice))
        assertEquals(0, calls)
    }
}

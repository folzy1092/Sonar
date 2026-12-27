package com.folzy.sonar.core.share

import com.folzy.sonar.core.account.ApiError
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Test

/**
 * «Плейлист по ссылке»: те же правила, что у ПК (`list-share.ts`) и iPhone (`ListShare.swift`). Ссылки и снимки — из общего
 * примера `site/src/lib/list-share.fixture.json` (`links`, `snapshots`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedListTest {
    private val fixture: JsonObject =
        Json.parseToJsonElement(File("../../site/src/lib/list-share.fixture.json").readText()).jsonObject

    private val goodTrack = """{"ref":"ym:1","title":"Раз","artist":"А","duration_ms":1000}"""

    private fun json(text: String): JsonElement = Json.parseToJsonElement(text)

    private fun snapshotJson(snapshot: SharedSnapshot): JsonObject = buildJsonObject {
        put("kind", snapshot.kind)
        put("name", snapshot.name)
        snapshot.artist?.let { put("artist", it) }
        snapshot.cover?.let { put("cover", it) }
        snapshot.total?.let { put("total", it) }
        snapshot.by?.let { put("by", it) }
        put(
            "tracks",
            JsonArray(
                snapshot.tracks.map { item ->
                    buildJsonObject {
                        put("ref", item.ref)
                        put("title", item.title)
                        put("artist", item.artist)
                        item.durationMs?.let { put("duration_ms", it) }
                        item.coverUrl?.let { put("cover_url", it) }
                    }
                },
            ),
        )
    }

    // region ссылка

    @Test
    fun `links match the shared fixture`() {
        val cases = fixture.getValue("links").jsonArray
        assertTrue(cases.isNotEmpty())
        for (element in cases) {
            val case = element.jsonObject
            val input = case.getValue("input").jsonPrimitive.content
            val expected = case.getValue("code").takeUnless { it is JsonNull }?.jsonPrimitive?.content
            assertEquals(expected, SharedList.codeFromLink(input), "ссылка «$input»")
        }
    }

    @Test
    fun `valid site and app links give the code`() {
        assertEquals("Ab3xY9z", SharedList.codeFromLink("sonar://playlist/Ab3xY9z"))
        assertEquals("Ab3xY9z", SharedList.codeFromLink("https://try-sonar.ru/p/Ab3xY9z"))
        assertEquals("Ab3xY9z", SharedList.codeFromLink("https://try-sonar.ru/uk/p/Ab3xY9z/"))
        assertEquals("Ab3xY9z", SharedList.codeFromLink("https://www.try-sonar.ru/de/p/Ab3xY9z#top"))
        assertEquals("Ab3xY9z", SharedList.codeFromLink("http://try-sonar.ru/p/Ab3xY9z?x=1"))
    }

    @Test
    fun `broken and foreign links give nothing`() {
        val bad = listOf(
            "",
            "sonar://playlist/",
            "sonar://playlist/short",
            "sonar://playlist/Ab3xY9zz",
            "sonar://playlist/Ab3xY9/z",
            "sonar://track/Ab3xY9z",
            "https://evil.example/p/Ab3xY9z",
            "https://try-sonar.ru.evil.example/p/Ab3xY9z",
            "https://evil.example/try-sonar.ru/p/Ab3xY9z",
            "https://try-sonar.ru/t/Ab3xY9z",
            "https://try-sonar.ru/p/Ab3xY9z/../../x",
            "https://try-sonar.ru/p/Ab3xY9ж",
            "https://try-sonar.ru/p/Ab3xY9z\n/x",
        )
        for (input in bad) assertNull(SharedList.codeFromLink(input), "ссылка «$input»")
    }

    @Test
    fun `site url is built only from a valid code`() {
        assertEquals("https://try-sonar.ru/p/Ab3xY9z", SharedList.url("Ab3xY9z"))
        assertEquals("https://try-sonar.ru/en/p/Ab3xY9z", SharedList.url("Ab3xY9z", "en"))
        assertNull(SharedList.url("../etc"))
    }

    @Test
    fun `copy source is tied to the code`() {
        assertEquals("sonar:p/Ab3xY9z", SharedList.source("Ab3xY9z"))
    }

    // endregion

    // region снимок

    @Test
    fun `snapshots match the shared fixture`() {
        val cases = fixture.getValue("snapshots").jsonArray
        assertTrue(cases.isNotEmpty())
        for (element in cases) {
            val case = element.jsonObject
            val expect = case.getValue("expect")
            val actual = SharedList.snapshot(case.getValue("raw"))?.let(::snapshotJson)
            if (expect is JsonNull) {
                assertNull(actual, case.getValue("name").jsonPrimitive.content)
            } else {
                assertEquals<JsonElement?>(expect, actual, case.getValue("name").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `snapshot cuts to 200 tracks and keeps total when the original was longer`() {
        val tracks = (1..450).joinToString(",") { """{"ref":"sc:$it","title":"T$it","artist":"A"}""" }
        val snap = SharedList.snapshot(json("""{"kind":"playlist","name":"Большой","total":450,"tracks":[$tracks]}"""))!!
        assertEquals(200, snap.tracks.size)
        assertEquals(450, snap.cutTotal)
    }

    @Test
    fun `total is dropped when it is not above the shown tracks or not whole`() {
        val fractional = SharedList.snapshot(json("""{"kind":"playlist","name":"П","total":5.5,"tracks":[$goodTrack]}"""))!!
        assertNull(fractional.total)
        val same = SharedList.snapshot(json("""{"kind":"playlist","name":"П","total":1,"tracks":[$goodTrack]}"""))!!
        assertNull(same.cutTotal)
    }

    @Test
    fun `foreign cover and bad author are dropped`() {
        val snap = SharedList.snapshot(
            json("""{"kind":"album","name":"А","artist":"  Группа  ","cover":"https://evil.example/c.jpg","by":"a b","tracks":[$goodTrack]}"""),
        )!!
        assertEquals("Группа", snap.artist)
        assertNull(snap.cover)
        assertNull(snap.by)
    }

    @Test
    fun `answer without name or tracks or with an unknown kind is not a snapshot`() {
        assertNull(SharedList.snapshot(json("""{"kind":"playlist","name":"  ","tracks":[$goodTrack]}""")))
        assertNull(SharedList.snapshot(json("""{"kind":"playlist","name":"П","tracks":[{"ref":"local:1","title":"Файл"}]}""")))
        assertNull(SharedList.snapshot(json("""{"kind":"mix","name":"П","tracks":[$goodTrack]}""")))
        assertNull(SharedList.snapshot(json("""[1,2,3]""")))
        assertNull(SharedList.snapshot(JsonNull))
    }

    @Test
    fun `snapshot tracks become player tracks with zero duration when unknown`() {
        val snap = SharedList.snapshot(
            json("""{"kind":"playlist","name":"П","tracks":[$goodTrack,{"ref":"yt:dQw4w9WgXcQ","title":"Видео","artist":"К"}]}"""),
        )!!
        val tracks = SharedList.tracks(snap)
        assertEquals(listOf("ym:1", "yt:dQw4w9WgXcQ"), tracks.map { it.ref })
        assertEquals(listOf(1000, 0), tracks.map { it.durationMs })
        assertTrue(tracks.all { it.available && it.url == null })
    }

    // endregion

    // region открыть

    private val answer: JsonElement = json("""{"v":1,"kind":"playlist","name":"Микс","by":"folzy","tracks":[$goodTrack]}""")

    @Test
    fun `open returns the snapshot of a good answer`() = runTest {
        val opened = SharedList.open("Ab3xY9z", offline = false) { code ->
            assertEquals("Ab3xY9z", code)
            answer
        }
        val ready = opened as SharedOpened.Ready
        assertEquals("Микс", ready.snapshot.name)
        assertEquals("folzy", ready.snapshot.by)
    }

    @Test
    fun `offline mode does not ask the server`() = runTest {
        var asked = false
        val opened = SharedList.open("Ab3xY9z", offline = true) { asked = true; answer }
        assertEquals(SharedOpened.Offline, opened)
        assertEquals(false, asked)
    }

    @Test
    fun `bad code is missing and never reaches the server`() = runTest {
        var asked = false
        val opened = SharedList.open("../me", offline = false) { asked = true; answer }
        assertEquals(SharedOpened.Missing, opened)
        assertEquals(false, asked)
    }

    @Test
    fun `404 is missing but other errors and odd answers are failures`() = runTest {
        val notFound = SharedList.open("Ab3xY9z", false) { throw ApiError(404, "not_found", "Не найдено") }
        assertEquals(SharedOpened.Missing, notFound)
        val server = SharedList.open("Ab3xY9z", false) { throw ApiError(502, "http_502", "Сервер Sonar сейчас недоступен") }
        assertEquals(SharedOpened.Failed, server)
        val network = SharedList.open("Ab3xY9z", false) { throw ApiError.network("таймаут") }
        assertEquals(SharedOpened.Failed, network)
        val odd = SharedList.open("Ab3xY9z", false) { JsonPrimitive("html") }
        assertEquals(SharedOpened.Failed, odd)
    }

    // endregion

    // region очередь ссылки

    @Test
    fun `inbox keeps the code until the root takes it and ignores broken codes`() {
        SharedListInbox.offer("zzzzzzz")
        SharedListInbox.take("zzzzzzz")
        SharedListInbox.offer("bad")
        assertNull(SharedListInbox.pending.value)
        SharedListInbox.offer("Ab3xY9z")
        assertEquals("Ab3xY9z", SharedListInbox.pending.value)
        SharedListInbox.offer("Cd4zW8y")
        SharedListInbox.take("Ab3xY9z") // забрали старый — новый остаётся
        assertEquals("Cd4zW8y", SharedListInbox.pending.value)
        SharedListInbox.take("Cd4zW8y")
        assertNull(SharedListInbox.pending.value)
    }

    // endregion

    @Test
    fun revokedLinksDropTheSnapshotAfterOneMinuteOrBeforeTheFirstFrameOnResume() = runTest {
        for (status in listOf(403, 404, 410)) {
            val code = "aBc1234"
            fun gone(): Nothing = throw ApiError(status, "gone", "")
            assertEquals(SharedOpened.Missing, SharedList.open(code, false) { gone() })
            var shown = 0
            val start = currentTime
            assertEquals(SharedOpened.Missing, SharedList.watch(code, false, { shown++ }) { gone() })
            assertEquals(60_000L, currentTime - start)
            assertEquals(1, shown)
            assertEquals(SharedOpened.Missing, SharedList.watch(code, true, { shown++ }) { gone() })
            assertEquals(60_000L, currentTime - start)
            assertEquals(1, shown)
        }
    }

    @Test
    fun oldServersStopPollingAndNetworkFailureHidesUnverifiedContent() = runTest {
        var shown = 0
        var calls = 0
        assertNull(SharedList.watch("aBc1234", false, { shown++ }) {
            if (++calls == 2) throw ApiError(405, "method", "")
        })
        assertEquals(2, calls)
        assertEquals(120_000L, currentTime)
        assertEquals(1, shown)
        assertEquals(SharedOpened.Failed, SharedList.watch("aBc1234", true, { shown++ }) {
            throw ApiError.network("offline")
        })
        assertEquals(1, shown)
        assertEquals(SharedOpened.Missing, SharedList.watch("/bad", true, { shown++ }) { error("bad code") })
    }
}

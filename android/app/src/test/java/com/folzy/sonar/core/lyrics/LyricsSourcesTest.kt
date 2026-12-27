package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.items
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.text.TrackText
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/** lrclib и Genius: разбор, подбор и настоящие запросы на MockWebServer (общий `Http.client`). */
class LyricsSourcesTest {
    @Test fun versionDurationAndOffset() {
        fun row(title: String, time: Double, text: String) = Lrclib.Record(title, time, synced = text, plain = null)
        val records = listOf(
            row("North (Live)", 120.0, "[00:01.00]A"),
            row("North - Remix", 120.0, "[00:02.00]B"),
            row("North (Sped Up)", 120.0, "[00:03.00]C"),
            row("North", 120.0, "[offset:-2000]\n[01:59.00]D"),
            row("North", 123.0, "[00:04.00]E"),
            row("North", 120.2, "[00:05.00]F"),
        )
        for ((name, mark) in listOf("North" to 'F', "North - Live" to 'A', "North (remix)" to 'B', "North sped-up" to 'C')) {
            assertEquals(mark, Lrclib.pick(records, 120.0, name).synced?.last())
        }
        assertNull(Lrclib.pick(records.take(3), 120.0, "North").synced)
        val delayed = row("North", 15.0, "[00:10]<00:14>A <00:18>B")
        assertNull(Lrclib.pick(listOf(delayed), 15.0, "North").synced)
    }

    private lateinit var server: MockWebServer

    @Before
    fun start() {
        OfflineFlag.set(false)
        server = MockWebServer().apply { start() }
    }

    @After
    fun stop() {
        server.close()
    }

    private fun answer(handler: (RecordedRequest) -> MockResponse) {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = handler(request)
        }
    }

    private fun body(text: String, code: Int = 200, vararg headers: Pair<String, String>) =
        MockResponse.Builder().code(code).body(text).apply { headers.forEach { (k, v) -> addHeader(k, v) } }.build()

    private fun lrclib() = Lrclib(HttpLyricsTransport(), server.url("/api").toString().removeSuffix("/"))

    private fun genius() = Genius(HttpLyricsTransport(), server.url("/").toString().removeSuffix("/"))

    // lrclib

    @Test
    fun `lrclib pick prefers same title and fitting duration`() {
        val records = listOf(
            Lrclib.Record("gates (altered)", 120.0, synced = "[00:01.00]alt", plain = null),
            Lrclib.Record("gates", 121.0, synced = "[00:01.00]orig", plain = null),
            Lrclib.Record("gates", 200.0, synced = "[00:01.00]long", plain = null),
        )
        assertEquals("[00:01.00]orig", Lrclib.pick(records, 120.0, "gates (prod. x)").synced)
        val plain = Lrclib.pick(listOf(Lrclib.Record("a", 100.0, synced = null, plain = "слова")), 100.0, "a")
        assertNull(plain.synced)
        assertEquals("слова", plain.plain)
        assertNull(Lrclib.pick(listOf(Lrclib.Record("a", 100.0, instrumental = true, synced = "x", plain = null)), 100.0, "a").synced)
    }

    @Test
    fun `lrclib get returns synced text with duration`() = runBlocking {
        answer { request ->
            when (request.url.encodedPath) {
                "/api/get" -> body("""{"trackName":"Song","duration":200,"syncedLyrics":"[00:01.00]Раз\n[00:02.00]Два"}""")
                else -> body("[]")
            }
        }
        val found = lrclib().fetch("A", "Song", 200.0)
        assertEquals("[00:01.00]Раз\n[00:02.00]Два", found.synced)
        val request = server.takeRequest()
        assertEquals("200", request.url.queryParameter("duration"))
        assertEquals("A", request.url.queryParameter("artist_name"))
        assertTrue(request.headers["User-Agent"]!!.startsWith("Sonar"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `lrclib falls back to search when get is 404 and keeps plain when no synced`() = runBlocking {
        answer { request ->
            if (request.url.encodedPath == "/api/get") {
                body("", 404)
            } else {
                body("""[{"trackName":"Song","duration":200,"plainLyrics":"Раз\nДва"}]""")
            }
        }
        val found = lrclib().fetch("A", "Song", 200.0)
        assertNull(found.synced)
        assertEquals("Раз\nДва", found.plain)
    }

    @Test
    fun `lrclib server error on get still searches but error on search throws`() = runBlocking {
        answer { request ->
            if (request.url.encodedPath == "/api/get") {
                body("", 503)
            } else {
                body("""[{"trackName":"Song","duration":200,"syncedLyrics":"[00:01.00]x"}]""")
            }
        }
        assertEquals("[00:01.00]x", lrclib().fetch("A", "Song", 200.0).synced)

        answer { body("", 503) }
        val error = assertFailsWith<LyricsSourceError> { lrclib().fetch("A", "Song", 200.0) }
        assertEquals(503, error.status)
    }

    @Test
    fun `lrclib not found yields empty result`() = runBlocking {
        answer { body("", 404) }
        val found = lrclib().fetch("A", "Song", 200.0)
        assertNull(found.synced)
        assertNull(found.plain)
    }

    @Test
    fun `lrclib offline mode fails without touching the socket`() {
        OfflineFlag.set(true)
        try {
            assertFailsWith<IOException> { runBlocking { lrclib().fetch("A", "Song", 200.0) } }
            assertEquals(0, server.requestCount)
        } finally {
            OfflineFlag.set(false)
        }
    }

    // Genius

    @Test
    fun `genius html skips excluded blocks and unescapes`() {
        val html = """<html><div data-lyrics-container="true"><div data-exclude-from-selection="true">12 Contributors<div>x</div></div>[Припев]<br/>Раз &amp; два<br><a href="#">Три</a></div><script>a<b</script></html>"""
        val text = Genius.lyricsFromHtml(html)
        assertEquals("\n[Припев]\nРаз & два\nТри", text)
        assertEquals("\n\nРаз & два\nТри", Genius.stripSections(text))
    }

    @Test
    fun `genius unescape handles named and numeric entities`() {
        assertEquals("a'b ' \"q\" & x", Genius.unescape("a&#x27;b &#39; &quot;q&quot; & x"))
    }

    @Test
    fun `genius pick requires the artist`() {
        val hits = SonarJson.parseToJsonElement(
            """[{"type":"song","result":{"url":"u1","title":"Дежавю","artist_names":"Другой","primary_artist":{"name":"Другой"}}},
               {"type":"song","result":{"url":"u2","id":7,"title":"Дежавю (Remix)","artist_names":"Кизару & X","primary_artist":{"name":"Кизару"}}}]""",
        ).items
        val allowed = setOf(TrackText.norm("Кизару"))
        val found = Genius.pick(hits, listOf("Дежавю"), allowed)
        assertEquals("u2", found?.url)
        assertEquals(7, found?.id)
        assertNull(Genius.pick(hits, listOf("Совсем другое"), allowed))
    }

    @Test
    fun `genius queries are unique`() {
        assertEquals(listOf("A Song", "Song", "A"), Genius.queries("A", "Song", "Song", "Song"))
    }

    @Test
    fun `genius cloudflare error is explained`() {
        val error = assertFailsWith<LyricsSourceError> { Genius.check(reply("<html>challenge-platform</html>", 403)) }
        assertTrue(error.message.contains("Cloudflare"))
        assertEquals("ok", Genius.check(reply("ok")))
        val byHeader = assertFailsWith<LyricsSourceError> { Genius.check(reply("", 403, mapOf("cf-mitigated" to "challenge"))) }
        assertTrue(byHeader.message.contains("Cloudflare"))
    }

    @Test
    fun `genius finds song and returns lyrics text`() = runBlocking {
        val page = """<div data-lyrics-container="true">[Куплет]<br/>Слово<br/>Другое</div>"""
        answer { request ->
            when (request.url.encodedPath) {
                "/api/search/multi" -> body(
                    """{"response":{"sections":[{"hits":[{"type":"song","result":{"url":"${server.url("/a-song-lyrics")}","id":1,"title":"Song","artist_names":"A","primary_artist":{"name":"A"}}}]}]}}""",
                )
                "/a-song-lyrics" -> body(page)
                else -> body("", 404)
            }
        }
        val text = genius().text("A", "Song")
        assertNotNull(text)
        assertEquals("\n[Куплет]\nСлово\nДругое", text)
        assertEquals("A Song", server.takeRequest().url.queryParameter("q"))
    }

    @Test
    fun `genius no match is null and http errors throw`() = runBlocking {
        answer { body("""{"response":{"sections":[]}}""") }
        assertNull(genius().text("A", "Song"))
        answer { body("", 500) }
        assertEquals(500, assertFailsWith<LyricsSourceError> { genius().text("A", "Song") }.status)
        // 422 на запросе — следующий запрос, не ошибка
        answer { body("", 422) }
        assertNull(genius().text("A", "Song"))
        assertFalse(server.requestCount == 0)
    }
}

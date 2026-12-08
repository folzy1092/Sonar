package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.account.ApiClient
import com.folzy.sonar.core.account.SessionVault
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.storage.InMemorySecretStore
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Свой текст Sonar с сервера, промахи и правила (как `LyricsServerTests.swift`). */
class LyricsServerTest {
    private val query = LyricsQuery("Artist", "Song", 100.0, "sc:1")
    private val synced = """{"text":"[00:01.00]Раз\n[00:02.00]Два","synced":true}"""

    /** inner: что находит обычный поиск; null — ничего. */
    private class Inner(var result: Lyrics? = null, var error: Exception? = null) : LyricsProviding {
        var finds = 0

        override suspend fun find(query: LyricsQuery): Lyrics? {
            finds += 1
            error?.let { throw it }
            return result
        }
    }

    private fun lrclibLyrics() = Lyrics.build(listOf(LyricLine(0, 1.0, 2.0, "lrclib", emptyList())), synced = true, source = Lyrics.LRCLIB)

    private fun wrap(inner: LyricsProviding, link: LyricsServerLink, clock: () -> Long = System::currentTimeMillis): Pair<ServerFirstLyrics, Job> {
        val job = Job()
        val first = ServerFirstLyrics(inner, link, LyricsRules(remote = null), CoroutineScope(job + Dispatchers.Unconfined), LyricsServerHealth(clock))
        return first to job
    }

    @Test
    fun `own text beats lrclib and skips the search`() = runBlocking {
        val link = FakeServerLink { _, path -> if (path == "lyrics/sc:1") ok(synced) else null }
        val inner = Inner(lrclibLyrics())
        val (server, _) = wrap(inner, link)
        val found = server.find(query)
        assertEquals("Sonar", found?.source)
        assertEquals(listOf("Раз", "Два"), found?.lines?.map { it.text })
        assertEquals(true, found?.synced)
        assertEquals(0, inner.finds)
        assertTrue(link.posts().isEmpty())
    }

    @Test
    fun `no own text means normal search without miss report`() = runBlocking {
        val link = FakeServerLink { _, _ -> null }
        val inner = Inner(lrclibLyrics())
        val (server, _) = wrap(inner, link)
        assertEquals("lrclib", server.find(query)?.source)
        assertTrue(link.posts().isEmpty())
    }

    @Test
    fun `nothing found reports a miss with ref artist and title only`() = runBlocking {
        val link = FakeServerLink { _, _ -> null }
        val (server, _) = wrap(Inner(null), link)
        assertNull(server.find(query))
        val post = link.posts().single()
        assertEquals("lyrics/misses", post.second)
        val miss = post.third!!.jsonObject["misses"]!!.jsonArray.single().jsonObject
        assertEquals(setOf("ref", "artist", "title"), miss.keys)
        assertEquals("sc:1", miss["ref"]!!.jsonPrimitive.content)
        assertEquals("Artist", miss["artist"]!!.jsonPrimitive.content)
        assertEquals("Song", miss["title"]!!.jsonPrimitive.content)
    }

    @Test
    fun `ignored track is not reported`() = runBlocking {
        val link = FakeServerLink { _, path -> if (path == "lyrics/rules") ok("""{"ignore":["sc:1"]}""") else null }
        val rules = LyricsRules(remote = "https://example.invalid/rules.json")
        // как настоящий поиск: правила читаются в начале обычного поиска
        val inner = object : LyricsProviding {
            override suspend fun find(query: LyricsQuery): Lyrics? {
                rules.refreshIfDue(FakeLyricsTransport { null })
                return null
            }
        }
        val server = ServerFirstLyrics(inner, link, rules, CoroutineScope(Job() + Dispatchers.Unconfined))
        assertNull(server.find(query))
        assertTrue(link.posts().isEmpty())
    }

    @Test
    fun `signed out offline local and slash refs never ask the server`() = runBlocking {
        val link = FakeServerLink(available = false) { _, _ -> ok(synced) }
        val (server, _) = wrap(Inner(null), link)
        assertNull(server.find(query))
        assertTrue(link.calls.isEmpty())

        link.available = true
        assertNull(server.find(query.copy(key = "local:/music/a.mp3")))
        assertNull(server.find(query.copy(key = "")))
        assertNull(server.find(query.copy(key = "a/b")))
        assertTrue(link.calls.isEmpty())
        assertTrue(LyricsServer.asksServer("sc:1"))
        assertFalse(LyricsServer.asksServer("local:x"))
    }

    @Test
    fun `network failure pauses the server and search still works`() = runBlocking {
        var now = 1_000_000L
        val link = FakeServerLink { _, _ -> ServerReply(0) }
        val inner = Inner(lrclibLyrics())
        val (server, _) = wrap(inner, link) { now }
        assertEquals("lrclib", server.find(query)?.source)
        assertEquals(1, link.calls.size) // один сбой, пауза

        assertEquals("lrclib", server.find(query)?.source)
        assertEquals(1, link.calls.size) // в паузе сервер не спрашиваем

        now += LyricsServer.PAUSE_MS
        server.find(query)
        assertTrue(link.calls.size > 1)
    }

    @Test
    fun `server error status is unknown but not a pause`() = runBlocking {
        val link = FakeServerLink { _, _ -> ServerReply(500) }
        val (server, _) = wrap(Inner(lrclibLyrics()), link)
        assertIs<LyricsServer.Own.Unknown>(server.ask(query))
        assertIs<LyricsServer.Own.Missing>(FakeServerLink { _, _ -> null }.let { wrap(Inner(), it).first.ask(query) })
        server.find(query)
        assertEquals(2, link.calls.count { it.second == "lyrics/sc:1" })
    }

    @Test
    fun `inner failure propagates and is not reported as miss`() {
        val link = FakeServerLink { _, _ -> null }
        val (server, _) = wrap(Inner(error = LyricsSourceError(503, "lrclib")), link)
        val failed = runCatching { runBlocking { server.find(query) } }
        assertTrue(failed.exceptionOrNull() is LyricsSourceError)
        assertTrue(link.posts().isEmpty())
    }

    @Test
    fun `recheckOwn takes a changed own text and ignores the same`() = runBlocking {
        val link = FakeServerLink { _, path -> if (path == "lyrics/sc:1") ok(synced) else null }
        val (server, _) = wrap(Inner(), link)
        val fresh = server.recheckOwn(query, lrclibLyrics())
        assertEquals("Sonar", fresh?.source)
        assertNull(server.recheckOwn(query, fresh!!))
    }

    @Test
    fun `recheckOwn after own text was removed searches again`() = runBlocking {
        val link = FakeServerLink { _, _ -> null }
        val own = Lyrics.build(listOf(LyricLine(0, 1.0, 2.0, "свой", emptyList())), synced = true, source = LyricsServer.SOURCE)

        val (withNew, _) = wrap(Inner(lrclibLyrics()), link)
        assertEquals("lrclib", withNew.recheckOwn(query, own)?.source)

        val (empty, _) = wrap(Inner(null), link)
        assertEquals(emptyList(), empty.recheckOwn(query, own)?.lines)

        val (broken, _) = wrap(Inner(error = java.io.IOException("нет сети")), link)
        assertNull(broken.recheckOwn(query, own))
        // чужой текст при «нет своего» не трогаем
        val (plain, _) = wrap(Inner(lrclibLyrics()), link)
        assertNull(plain.recheckOwn(query, lrclibLyrics()))
    }

    @Test
    fun `recheck interval`() {
        assertTrue(LyricsServer.recheckDue(null, 10))
        assertFalse(LyricsServer.recheckDue(1000, 1000 + LyricsServer.RECHECK_MS - 1))
        assertTrue(LyricsServer.recheckDue(1000, 1000 + LyricsServer.RECHECK_MS))
        assertTrue(LyricsServer.recheckDue(5000, 1000)) // часы назад
    }

    @Test
    fun `reply parsing`() {
        assertEquals("Sonar", LyricsServer.lyrics(synced, 100.0)?.source)
        val plain = LyricsServer.lyrics("""{"text":"Раз\nДва","synced":false}""", 0.0)
        assertEquals(false, plain?.synced)
        assertEquals(2, plain?.lines?.size)
        assertNull(LyricsServer.lyrics("""{"text":"  "}""", 0.0))
        assertNull(LyricsServer.lyrics("не json", 0.0))
        assertNull(LyricsServer.lyrics("{}", 0.0))
    }

    // настоящая ссылка: ApiClient + MockWebServer

    private class Http {
        val server = MockWebServer().apply { start() }
        val vault = SessionVault(InMemorySecretStore()).apply { save("tok-1", """{"login":"ann","number":1}""") }

        fun link(signedIn: () -> Boolean = { true }) =
            ApiLyricsServerLink(ApiClient(vault, baseUrl = { server.url("/api").toString().removeSuffix("/") }), signedIn)
    }

    @Test
    fun `api link maps http codes and sends the session`() = runBlocking {
        val http = Http()
        try {
            http.server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse = when (request.url.encodedPath) {
                    "/api/lyrics/sc:1" -> MockResponse.Builder().code(200).body(synced).build()
                    "/api/lyrics/rules" -> MockResponse.Builder().code(200).body("""{"ignore":[]}""").build()
                    "/api/lyrics/misses" -> MockResponse.Builder().code(200).body("{}").build()
                    else -> MockResponse.Builder().code(404).body("""{"error":{"code":"not_found","message":"нет"}}""").build()
                }
            }
            OfflineFlag.set(false)
            val link = http.link()
            assertTrue(link.isAvailable())
            val got = link.get("lyrics/sc:1", 2000)
            assertEquals(200, got.status)
            assertEquals("Bearer tok-1", http.server.takeRequest().headers["Authorization"])
            assertEquals(404, link.get("lyrics/sc:2", 2000).status)
            assertEquals(200, link.post("lyrics/misses", LyricsServer.missBody(query), 2000).status)
            val post = http.server.takeRequest().let { http.server.takeRequest() }
            assertEquals("POST", post.method)
            assertFalse(http.link { false }.isAvailable())
            assertNotNull(got.text)
            Unit
        } finally {
            http.server.close()
        }
    }

    @Test
    fun `api link reports status 0 when the server is unreachable`() = runBlocking {
        val http = Http()
        val link = http.link()
        http.server.close()
        assertEquals(0, link.get("lyrics/sc:1", 2000).status)
    }

    @Test
    fun `api link in offline mode does not ask`() {
        val http = Http()
        try {
            OfflineFlag.set(true)
            assertFalse(http.link().isAvailable())
        } finally {
            OfflineFlag.set(false)
            http.server.close()
        }
    }
}

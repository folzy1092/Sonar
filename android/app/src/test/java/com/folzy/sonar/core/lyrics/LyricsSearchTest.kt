package com.folzy.sonar.core.lyrics

import com.folzy.sonar.core.text.TitlePair
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Test

/** Порядок поиска текста и правила — те же случаи, что `lyrics/search_tests.rs`, `rules.rs` и `LyricsSearchTests.swift`. */
class LyricsSearchTest {
    private companion object {
        const val UPLOADER = "juchen"
        const val TITLE = "gothviolence – не могу уснуть"
        const val KEY = "sc:1"
        val VARIANT = TitlePair("gothviolence", "не могу уснуть")
    }

    /** Подмена сети: какие пары lrclib знает (синхронный текст), на каких падает; Genius молчит. */
    private class Net(synced: List<TitlePair> = emptyList(), broken: List<TitlePair> = emptyList()) {
        val transport = FakeLyricsTransport { request ->
            val pair = TitlePair(request.param("artist_name").orEmpty(), request.param("track_name").orEmpty())
            when {
                request.url.host == "lrclib.net" && request.path == "/api/get" ->
                    if (pair in synced) {
                        reply("""{"trackName":"${pair.title}","duration":120,"syncedLyrics":"[00:01.00]Строка\n[00:03.00]Ещё строка"}""")
                    } else {
                        null
                    }
                request.url.host == "lrclib.net" && request.path == "/api/search" ->
                    if (pair in broken) reply("", 503) else reply("[]")
                request.url.host == "genius.com" -> reply("""{"response":{"sections":[]}}""")
                else -> null
            }
        }

        /** Пары, о которых спросили lrclib, по порядку первого запроса. */
        val lrclib: List<TitlePair>
            get() = transport.requests.filter { it.url.host == "lrclib.net" }
                .map { TitlePair(it.param("artist_name").orEmpty(), it.param("track_name").orEmpty()) }.distinct()

        val genius: String? get() = transport.requests.firstOrNull { it.path == "/api/search/multi" }?.param("q")
    }

    private fun rules(json: String? = null) = LyricsRules(remote = null, rules = json?.let(LyricsRuleSet::parse) ?: LyricsRuleSet())

    private fun find(net: Net, artist: String = UPLOADER, title: String = TITLE, rules: LyricsRules, now: Long = rules.now()): Lyrics? =
        runBlocking { LyricsFinder(net.transport, rules).find(LyricsQuery(artist, title, 120.0, KEY), now) }

    // порядок поиска

    @Test
    fun `first pair found variants not tried`() {
        val net = Net(synced = listOf(TitlePair(UPLOADER, TITLE)))
        assertEquals(true, find(net, rules = rules())?.synced)
        assertEquals(listOf(TitlePair(UPLOADER, TITLE)), net.lrclib)
    }

    @Test
    fun `not found tries reupload variant`() {
        val net = Net(synced = listOf(VARIANT))
        assertEquals(true, find(net, rules = rules())?.synced)
        assertEquals(TitlePair(UPLOADER, TITLE), net.lrclib.first())
        assertEquals(VARIANT, net.lrclib.last())
        assertNull(net.genius)
    }

    @Test
    fun `no variants means one request then genius`() {
        val net = Net()
        assertNull(find(net, "Bones", "Sodium", rules()))
        assertEquals(listOf(TitlePair("Bones", "Sodium")), net.lrclib)
        assertEquals("Bones Sodium", net.genius)
    }

    @Test
    fun `network failure on variant stops without miss`() {
        val net = Net(broken = listOf(VARIANT))
        val rules = rules()
        val now = rules.now()
        assertFailsWith<LyricsSourceError> { find(net, rules = rules, now = now) }
        assertEquals(VARIANT, net.lrclib.last()) // после сбоя lrclib больше не спрашиваем
        assertFalse(rules.missIsFresh(KEY, now)) // сбой сети — не промах
    }

    @Test
    fun `miss is remembered and expires`() {
        val rules = rules()
        val now = rules.now()
        val first = Net()
        assertNull(find(first, rules = rules, now = now))
        assertTrue(VARIANT in first.lrclib)

        val second = Net()
        find(second, rules = rules, now = now + 60_000)
        assertTrue(second.lrclib.all { it.artist == UPLOADER }) // промах помнится — только обычный поиск

        val later = Net()
        find(later, rules = rules, now = now + LyricsRules.VARIANT_RECHECK_MS)
        assertTrue(VARIANT in later.lrclib) // промах истёк
    }

    @Test
    fun `manual recheck resets miss`() {
        val rules = rules()
        val now = rules.now()
        find(Net(), rules = rules, now = now)
        runBlocking { LyricsFinder(Net().transport, rules).recheck(KEY) }
        val again = Net()
        find(again, rules = rules, now = now)
        assertTrue(VARIANT in again.lrclib)
    }

    @Test
    fun `reuploader variants go first`() {
        val net = Net()
        find(net, rules = rules("""{"reuploaders":["Juchen"]}"""))
        assertEquals(VARIANT, net.lrclib.first())
    }

    @Test
    fun `listed author searches nick and title as is first`() {
        val nick = "vzk1ll"
        val title = "mesto smerti - heavy heart"
        val split = TitlePair("mesto smerti", "heavy heart")
        val both = """{"reuploaders":["vzk1ll"],"authors":["VZK1LL"]}"""
        val net = Net(synced = listOf(split))
        assertNotNull(find(net, nick, title, rules(both)))
        assertEquals(TitlePair(nick, title), net.lrclib.first())
        assertEquals(split, net.lrclib.last())
        val none = Net()
        find(none, nick, title, rules(both))
        assertEquals("$nick $title", none.genius)
        val old = Net()
        find(old, nick, title, rules("""{"reuploaders":["vzk1ll"]}"""))
        assertEquals(split, old.lrclib.first())
        assertEquals("mesto smerti heavy heart", old.genius)
        val plain = Net()
        find(plain, nick, title, rules())
        assertEquals(TitlePair(nick, title), plain.lrclib.first())
    }

    @Test
    fun `manual pair replaces all steps`() {
        val net = Net()
        find(
            net, "Kleyy", "cowboyclicker - doesnt matter (prod. gloro)",
            rules("""{"pairs":{"sc:1":{"artist":"cowboyclicker","title":"doesnt matter"}}}"""),
        )
        assertEquals(listOf(TitlePair("cowboyclicker", "doesnt matter")), net.lrclib)
        assertEquals("cowboyclicker doesnt matter", net.genius)
    }

    @Test
    fun `ignored track is not searched`() {
        val net = Net()
        assertNull(find(net, rules = rules("""{"ignore":["sc:1"]}""")))
        assertTrue(net.transport.requests.isEmpty())
    }

    @Test
    fun `genius uses the search pair`() {
        val net = Net()
        find(net, "Kleyy", "cowboyclicker - doesnt matter (prod. gloro)", rules())
        assertEquals("cowboyclicker doesnt matter", net.genius)
    }

    @Test
    fun `lrclib synced beats everything and asks once`() {
        val transport = FakeLyricsTransport { request ->
            if (request.url.host == "lrclib.net" && request.path == "/api/get") {
                assertEquals("200", request.param("duration"))
                reply("""{"trackName":"Song","duration":200,"syncedLyrics":"[00:01.00]Раз\n[00:02.00]Два"}""")
            } else {
                reply("[]")
            }
        }
        val lyrics = runBlocking { LyricsFinder(transport, rules()).find(LyricsQuery("A", "Song", 200.0)) }
        assertEquals("lrclib", lyrics?.source)
        assertEquals(true, lyrics?.synced)
        assertEquals(listOf("Раз", "Два"), lyrics?.lines?.map { it.text })
        assertEquals(1, transport.requests.size)
    }

    @Test
    fun `genius text when lrclib has only plain, and plain when genius is blocked`() {
        val page = """<div data-lyrics-container="true">[Куплет]<br/>Слово<br/>Другое</div>"""
        val viaGenius = FakeLyricsTransport { request ->
            when {
                request.url.host == "lrclib.net" && request.path == "/api/search" -> reply("""[{"trackName":"Song","duration":200,"plainLyrics":"plain"}]""")
                request.path == "/api/search/multi" ->
                    reply("""{"response":{"sections":[{"hits":[{"type":"song","result":{"url":"https://genius.com/a-song-lyrics","id":1,"title":"Song","artist_names":"A","primary_artist":{"name":"A"}}}]}]}}""")
                request.path == "/a-song-lyrics" -> reply(page)
                else -> null
            }
        }
        val fromGenius = runBlocking { LyricsFinder(viaGenius, rules()).find(LyricsQuery("A", "Song", 200.0)) }
        assertEquals("Genius", fromGenius?.source)
        assertEquals(false, fromGenius?.synced)
        assertEquals(listOf("Слово", "Другое"), fromGenius?.lines?.map { it.text })

        val blocked = FakeLyricsTransport { request ->
            when {
                request.url.host == "lrclib.net" && request.path == "/api/search" -> reply("""[{"trackName":"Song","duration":200,"plainLyrics":"plain"}]""")
                request.url.host == "genius.com" -> reply("", 403, mapOf("cf-mitigated" to "challenge"))
                else -> null
            }
        }
        val plain = runBlocking { LyricsFinder(blocked, rules()).find(LyricsQuery("A", "Song", 200.0)) }
        assertEquals("lrclib", plain?.source)
        assertEquals(listOf("plain"), plain?.lines?.map { it.text })
    }

    @Test
    fun `nothing found is null and lrclib outage is an error`() {
        val nothing = FakeLyricsTransport { request ->
            when {
                request.path == "/api/search" -> reply("[]")
                request.path == "/api/search/multi" -> reply("""{"response":{"sections":[]}}""")
                else -> null
            }
        }
        assertNull(runBlocking { LyricsFinder(nothing, rules()).find(LyricsQuery("A", "Song", 200.0)) })

        val down = FakeLyricsTransport { request ->
            when {
                request.url.host == "lrclib.net" -> reply("", 503)
                request.path == "/api/search/multi" -> reply("""{"response":{"sections":[]}}""")
                else -> null
            }
        }
        val error = assertFailsWith<LyricsSourceError> { runBlocking { LyricsFinder(down, rules()).find(LyricsQuery("A", "Song", 200.0)) } }
        assertEquals(503, error.status)
        assertEquals(1, down.requests.count { it.path == "/api/search" }) // после сбоя lrclib не спрашиваем снова
    }

    @Test
    fun `io failure from transport surfaces as error`() {
        val broken = object : LyricsTransport {
            override suspend fun send(request: okhttp3.Request, timeoutMs: Long): LyricsResponse = throw IOException("нет сети")
        }
        assertFailsWith<IOException> { runBlocking { LyricsFinder(broken, rules()).find(LyricsQuery("A", "Song", 200.0)) } }
    }

    @Test
    fun `plan attempts have no duplicates`() {
        val plan = LyricsFinder.plan(LyricsQuery("Bones", "Sodium", 0.0, ""), LyricsRuleSet(), missFresh = false)
        assertEquals(listOf(TitlePair("Bones", "Sodium")), plan.normal)
        assertTrue(plan.variants.isEmpty())
        assertFalse(plan.variantsFirst)
    }
}

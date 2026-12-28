package com.folzy.sonar.core.home

import com.folzy.sonar.core.history.PlayHistory
import com.folzy.sonar.core.history.Taste
import com.folzy.sonar.core.model.Album
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.ServiceError
import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.Test

/** Главная: «Для вас», «Открытия», «Релизы», подписи рядов, кэш — те же случаи, что в `ios/SonarTests/HomeFeedTests.swift`. */
class HomeFeedTest {
    private lateinit var dir: File
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val inline = Executor { it.run() }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("home-feed").toFile()
    }

    @After
    fun tearDown() {
        scope.cancel()
        dir.deleteRecursively()
    }

    private fun track(
        ref: String,
        artist: String,
        plays: Int? = null,
        title: String = "Track $ref",
        available: Boolean = true,
        artistRef: String? = null,
        durationMs: Int = 0,
    ) = Track(
        ref = ref,
        title = title,
        artist = artist,
        artists = listOf(ArtistRef(artistRef ?: "sca:${artist.lowercase()}", artist)),
        durationMs = durationMs,
        plays = plays,
        available = available,
    )

    private fun album(ref: String, artist: String, released: String? = null, year: Int? = null, title: String = "Album $ref") =
        Album(ref = ref, title = title, artist = artist, year = year, released = released)

    private class FakeSource : HomeSource {
        val similarByRef = HashMap<String, List<Track>>()
        val topByArtist = HashMap<String, List<Track>>()
        val albumsByArtist = HashMap<String, List<Album>>()
        var releases: List<Album> = emptyList()
        var failAll = false
        var failTracks = false
        var similarCalls = 0
        var onSimilar: () -> Unit = {}

        private fun check() {
            if (failAll) throw ServiceError("нет сети")
        }

        override suspend fun similar(ref: String, limit: Int): List<Track> {
            similarCalls++
            onSimilar()
            if (failTracks) throw ServiceError("нет сети")
            check()
            return similarByRef[ref].orEmpty()
        }

        override suspend fun artistTop(ref: String, limit: Int): List<Track> {
            if (failTracks) throw ServiceError("нет сети")
            check()
            return topByArtist[ref].orEmpty()
        }

        override suspend fun artistAlbums(ref: String): List<Album> {
            check()
            return albumsByArtist[ref].orEmpty()
        }

        override suspend fun newReleases(limit: Int): List<Album> {
            check()
            return releases
        }
    }

    private inner class Rig(val source: FakeSource = FakeSource(), startAt: Long = 1_800_000_000_000L) {
        var nowMs = startAt
        val liked = MutableStateFlow<List<Track>>(emptyList())
        val disliked = MutableStateFlow<Set<String>>(emptySet())
        val history = PlayHistory(File(dir, "history.json"), now = { nowMs }, writer = inline)
        val file = File(dir, "home.json")

        fun feed(version: String? = null, valid: () -> Boolean = { true }): HomeFeed = HomeFeed(
            edits = version, current = valid,
            source = source,
            liked = { liked.value },
            recent = { history.recent.value },
            disliked = disliked,
            taste = { history.taste(it) },
            scope = scope,
            file = file,
            now = { nowMs },
            random = { 0.0 },
            writer = inline,
        )
    }

    private suspend fun <T> StateFlow<T>.await(condition: (T) -> Boolean): T = withTimeout(2000) { first(condition) }

    @Test fun invalidationAfterCorrectionOrLogoutHidesRowsAndRejectsLateReplies() = runBlocking {
        val rig = Rig()
        rig.fill()
        var current = true
        val first = rig.feed("v1") { current }
        first.refresh()
        assertTrue(rig.feed("v1").forYou.value.isNotEmpty())
        assertTrue(rig.feed("v2").forYou.value.isEmpty())
        val calls = rig.source.similarCalls
        current = false
        first.invalidate()
        first.refresh(true)
        assertEquals(calls, rig.source.similarCalls)
        assertTrue(first.forYou.value.isEmpty() && first.discoveries.value.isEmpty() && first.releases.value.isEmpty())
        current = true
        val second = rig.feed("v2") { current }
        rig.source.onSimilar = { current = false }
        second.refresh(true)
        assertTrue(second.forYou.value.isEmpty() && second.discoveries.value.isEmpty())
        assertTrue(rig.feed("v2").forYou.value.isEmpty())
    }

    // --- HomeMath

    @Test
    fun `subtitle is first three unique artists`() {
        val tracks = listOf(track("sc:1", "deadwilliam"), track("sc:2", "DeadWilliam"), track("sc:3", "gothviolence"), track("sc:4", "lil peep"), track("sc:5", "bexey"))
        assertEquals("deadwilliam, gothviolence, lil peep…", HomeMath.subtitle(tracks))
        assertEquals("deadwilliam, gothviolence", HomeMath.subtitle(tracks.take(3)))
        assertEquals("", HomeMath.subtitle(emptyList()))
    }

    @Test
    fun `split puts known artists first and fills with unknown`() {
        val taste = Taste(likedArtists = setOf("fav"))
        val similar = listOf(
            listOf(track("sc:1", "Fav"), track("sc:2", "New1", plays = 5000), track("sc:3", "Fav")),
            listOf(
                track("sc:4", "New1", plays = 9000), track("sc:5", "Fav"), track("sc:6", "Tiny", plays = 10),
                track("sc:liked", "Fav"), track("sc:7", "New2", available = false),
            ),
        )
        val tops = listOf(listOf(track("sc:t1", "Fav"), track("sc:t2", "Fav")))
        val split = HomeMath.split(similar, tops, taste, exclude = setOf("sc:liked"))
        assertTrue(taste.isKnown(split.forYou[0]), "сначала знакомые артисты")
        assertEquals(listOf("sc:1", "sc:2"), split.forYou.map { it.ref }, "знакомых не хватило — добор незнакомым, не два артиста подряд")
        assertFalse(split.forYou.any { it.ref == "sc:liked" })
        assertEquals(listOf("sc:4"), split.discoveries.map { it.ref }, "без хвоста, недоступных и одного артиста подряд")
    }

    @Test
    fun `discoveries start with tracks two seeds agree on and carry reasons`() {
        val similar = listOf(
            listOf(track("sc:1", "Once", plays = 5000), track("sc:2", "Shared", plays = 5000)),
            listOf(track("sc:3", "Shared", plays = 7000), track("sc:4", "Twice", plays = 5000)),
        )
        val split = HomeMath.split(similar, emptyList(), Taste(), exclude = emptySet(), seedLabels = listOf("Seed A", "Seed B"))
        assertEquals("Shared", split.discoveries.first().artist, "сначала те, кого советуют обе затравки")
        assertEquals(setOf("Shared", "Once", "Twice"), split.discoveries.map { it.artist }.toSet(), "мало — добор одиночными советами")
        assertEquals(listOf("Seed A", "Seed B"), split.reasons[split.discoveries[0].ref])
        assertEquals(listOf("Seed A"), split.reasons["sc:1"])
    }

    @Test
    fun `rows fill up to the minimum without repeats between them`() {
        val taste = Taste(likedArtists = setOf("fav"))
        val lists = (0 until 2).map { seed -> (0 until 40).map { i -> track("sc:$seed-$i", "Artist$seed-$i", plays = 5000) } }
        val tops = listOf((0 until 20).map { track("sc:t$it", "Fav") })
        val split = HomeMath.split(lists, tops, taste, exclude = emptySet())
        assertTrue(split.discoveries.size >= HomeMath.MIN_FILL)
        assertTrue(split.forYou.size >= HomeMath.MIN_FILL)
        assertTrue(split.forYou.map { it.ref }.toSet().intersect(split.discoveries.map { it.ref }.toSet()).isEmpty())
        for (row in listOf(split.forYou, split.discoveries)) {
            assertFalse(row.zipWithNext().any { (a, b) -> a.artistKey == b.artistKey }, "не два трека артиста подряд")
        }
    }

    @Test
    fun `rows never exceed the limit and the artist cap`() {
        val lists = listOf((0 until 200).map { track("sc:$it", "Fav${it % 3}", plays = 5000) })
        val split = HomeMath.split(lists, emptyList(), Taste(likedArtists = setOf("fav0", "fav1", "fav2")), exclude = emptySet())
        assertTrue(split.forYou.size <= HomeMath.ROW_LIMIT)
        assertTrue(split.forYou.groupBy { it.artistKey }.values.all { it.size <= 4 })
    }

    @Test
    fun `seeds are liked sample plus recent without duplicates`() {
        val liked = (0 until 50).map { track("sc:l$it", "A$it") }
        val recent = listOf(track("sc:l0", "A0")) + (0 until 10).map { track("ym:r$it", "R$it") }
        val seeds = HomeMath.seeds(liked, recent, random = { 0.0 })
        assertEquals(HomeMath.LIKED_SEEDS + HomeMath.RECENT_SEEDS, seeds.size)
        assertEquals(seeds.size, seeds.toSet().size)
        assertEquals((0 until HomeMath.LIKED_SEEDS).map { "sc:l$it" }, seeds.take(HomeMath.LIKED_SEEDS), "random = 0 берёт по порядку")
        assertEquals(listOf("ym:r0", "ym:r1", "ym:r2", "ym:r3"), seeds.drop(HomeMath.LIKED_SEEDS), "из истории — последние, без повторов с Любимыми")
    }

    @Test
    fun `seeds from a small library are all of it`() {
        val seeds = HomeMath.seeds(listOf(track("sc:1", "A")), emptyList(), random = { 0.0 })
        assertEquals(listOf("sc:1"), seeds)
    }

    @Test
    fun `cleanPool drops tail and reuploads`() {
        val pool = listOf(
            track("sc:1", "A", title = "X", plays = 30000, durationMs = 100_000), track("sc:2", "B", title = "x", plays = 20000, durationMs = 101_000),
            track("sc:3", "C", plays = 40000), track("sc:4", "D", plays = 7), track("ym:5", "E"),
        )
        assertEquals(listOf("sc:1", "sc:3", "ym:5"), HomeMath.cleanPool(pool).map { it.ref }, "перезалив и хвост — вон, без счётчика — остаётся")
        val niche = listOf(track("sc:1", "A", plays = 40), track("sc:2", "B", plays = 30), track("sc:3", "C", plays = 50))
        assertEquals(2, HomeMath.cleanPool(niche).size, "порог не выше медианы")
    }

    @Test
    fun `fresh releases keep recent unique ones newest first`() {
        val now = 1_794_916_800_000L // 2026-11-17T12:00:00Z
        assertEquals("2026-11-17", HomeMath.dayString(now))
        val albums = listOf(
            album("ymalb:old", "A", released = "2026-01-01"),
            album("ymalb:new", "A", released = "2026-11-10"),
            album("ymalb:future", "A", released = "2026-12-01"),
            album("scalb:year", "B", year = 2026),
            album("scalb:lastyear", "B", year = 2025),
            album("scalb:dup", "a", released = "2026-11-01", title = "Album ymalb:new"),
            album("ymalb:mid", "C", released = "2026-10-01"),
        )
        assertEquals(listOf("ymalb:new", "ymalb:mid", "scalb:year"), HomeMath.freshReleases(albums, now).map { it.ref })
    }

    // --- HomeFeed

    @Test
    fun `empty library gives empty rows and no network`() = runBlocking {
        val rig = Rig()
        val feed = rig.feed()
        feed.refresh()
        assertTrue(feed.forYou.value.isEmpty())
        assertTrue(feed.discoveries.value.isEmpty())
        assertTrue(feed.releases.value.isEmpty())
        assertEquals(0, rig.source.similarCalls, "без Любимых и истории в сеть не ходим")
        assertEquals(rig.nowMs, feed.updatedAt.value)
    }

    private fun Rig.fill() {
        liked.value = listOf(track("sc:liked", "Fav", artistRef = "sca:fav"))
        history.record(track("ym:recent", "Old", artistRef = "yma:old"))
        val today = HomeMath.dayString(nowMs)
        // в «Открытия» — сначала тех, кого советуют обе затравки
        source.similarByRef["sc:liked"] = listOf(track("sc:k1", "Fav"), track("sc:u1", "Stranger", plays = 5000), track("ym:u2b", "Other"))
        source.similarByRef["ym:recent"] = listOf(track("ym:k2", "Old"), track("ym:u2", "Other"), track("sc:u1b", "Stranger", plays = 6000))
        source.topByArtist["sca:fav"] = listOf(track("sc:t1", "Fav", artistRef = "sca:fav"))
        source.albumsByArtist["sca:fav"] = listOf(album("scalb:1", "Fav", released = today))
        source.releases = listOf(album("ymalb:n1", "X", released = today), album("ymalb:n2", "Y", released = today))
    }

    @Test
    fun `refresh builds rows, honours dislikes and caches for six hours`() = runBlocking {
        val rig = Rig()
        rig.fill()
        val feed = rig.feed()
        feed.refresh()

        assertTrue(feed.forYou.value.isNotEmpty())
        assertTrue(feed.forYou.value.all { it.artistKey in setOf("fav", "old") })
        assertEquals(setOf("sc:u1", "ym:u2"), feed.discoveries.value.take(2).map { it.ref }.toSet(), "сначала советы обеих затравок")
        assertEquals(setOf("sc:u1", "ym:u2", "sc:u1b", "ym:u2b"), feed.discoveries.value.map { it.ref }.toSet(), "мало — добор")
        assertEquals("Похоже на Fav, Old", feed.reason("sc:u1"), "причина — исполнители затравок")
        assertEquals("", feed.reason("sc:nobody"))
        assertEquals("scalb:1", feed.releases.value.first().ref)
        assertEquals(3, feed.releases.value.size, "мало своих релизов — дополнили новинками")
        assertFalse(feed.loading.value)
        assertEquals(rig.nowMs, feed.updatedAt.value)

        // 👎 убирает трек из рядов сразу
        rig.disliked.value = setOf("sc:u1")
        feed.discoveries.await { rows -> rows.none { it.ref == "sc:u1" } }

        // кэш: 6 часов без force в сеть не ходим
        val calls = rig.source.similarCalls
        rig.nowMs += 600_000
        feed.refresh()
        assertEquals(calls, rig.source.similarCalls)
        feed.refresh(force = true)
        assertTrue(rig.source.similarCalls > calls)
        rig.nowMs += 7 * 3_600_000L
        val before = rig.source.similarCalls
        feed.refresh()
        assertTrue(rig.source.similarCalls > before)
    }

    @Test
    fun `cache is exactly six hours`() = runBlocking {
        val rig = Rig()
        rig.fill()
        val feed = rig.feed()
        feed.refresh()
        val calls = rig.source.similarCalls
        rig.nowMs += HomeMath.TTL_MS - 1
        feed.refresh()
        assertEquals(calls, rig.source.similarCalls)
        rig.nowMs += 1
        feed.refresh()
        assertTrue(rig.source.similarCalls > calls)
    }

    @Test
    fun `rows survive a restart from the cache file`() = runBlocking {
        val rig = Rig()
        rig.fill()
        val feed = rig.feed()
        feed.refresh()
        val reloaded = rig.feed()
        assertEquals(feed.releases.value.map { it.ref }, reloaded.releases.value.map { it.ref })
        assertEquals(feed.discoveries.value.map { it.ref }, reloaded.discoveries.value.map { it.ref })
        assertEquals(feed.reason("sc:u1"), reloaded.reason("sc:u1"))
        val calls = rig.source.similarCalls
        reloaded.refresh()
        assertEquals(calls, rig.source.similarCalls, "свежий кэш с диска сеть не трогает")
    }

    @Test
    fun `dislikes hide tracks of a feed loaded from disk`() = runBlocking {
        val rig = Rig()
        rig.fill()
        rig.feed().refresh()
        rig.disliked.value = setOf("sc:u1")
        assertTrue(rig.feed().discoveries.value.none { it.ref == "sc:u1" })
    }

    @Test
    fun `snapshot from old rules is refreshed at once`() = runBlocking {
        val rig = Rig()
        rig.fill()
        rig.file.writeText("""{"forYou":[{"ref":"sc:x","title":"t","artist":"a"}],"at":${rig.nowMs}}""")
        val feed = rig.feed()
        assertEquals(listOf("sc:x"), feed.forYou.value.map { it.ref })
        feed.refresh()
        assertTrue(rig.source.similarCalls > 0, "версия правил не записана — освежаем без ожидания 6 часов")
        assertFalse(feed.forYou.value.any { it.ref == "sc:x" })
    }

    @Test
    fun `cold failure is visible until retry succeeds`() = runBlocking {
        val rig = Rig()
        rig.liked.value = listOf(track("sc:liked", "Fav"))
        rig.source.failAll = true
        val feed = rig.feed()
        feed.refresh()
        assertTrue(feed.sourceFailed.value)
        rig.source.failAll = false
        rig.source.failTracks = true
        feed.refresh()
        assertTrue(feed.sourceFailed.value, "ответ альбомов не заменяет подборки треков")
        rig.source.failTracks = false
        feed.refresh()
        assertFalse(feed.sourceFailed.value)
    }

    @Test
    fun `network failure keeps the old rows`() = runBlocking {
        val rig = Rig()
        rig.liked.value = listOf(track("sc:liked", "Fav"))
        rig.history.record(track("ym:recent", "Old"))
        rig.source.similarByRef["sc:liked"] = listOf(track("sc:u1", "Stranger", plays = 5000))
        rig.source.similarByRef["ym:recent"] = listOf(track("sc:u1b", "Stranger", plays = 4000))
        val feed = rig.feed()
        feed.refresh()
        assertEquals(listOf("sc:u1"), feed.discoveries.value.map { it.ref })
        rig.source.failAll = true
        feed.refresh(force = true)
        assertEquals(listOf("sc:u1"), feed.discoveries.value.map { it.ref }, "сеть не ответила — старое остаётся")
        assertFalse(feed.loading.value)
    }

    @Test
    fun `liked and recent tracks never come back as suggestions`() = runBlocking {
        val rig = Rig()
        rig.liked.value = listOf(track("sc:liked", "Fav"))
        rig.history.record(track("ym:recent", "Old"))
        rig.source.similarByRef["sc:liked"] = listOf(track("sc:liked", "Fav"), track("ym:recent", "Old"), track("sc:new", "Stranger", plays = 5000))
        val feed = rig.feed()
        feed.refresh()
        val all = (feed.forYou.value + feed.discoveries.value).map { it.ref }
        assertFalse("sc:liked" in all)
        assertFalse("ym:recent" in all)
    }

    @Test
    fun catalogKeepsOrderAndDoesNotMutateMixedLibrary() {
        val sources = com.folzy.sonar.playback.wave.WaveSources
        val mixed = listOf(track("sc:1", "A"), track("ym:2", "B"), track("sc:3", "C"))
        assertEquals(listOf(mixed[0], mixed[2]), HomeMath.catalogTracks(mixed, sources.decodePlatform("soundcloud")))
        assertEquals(listOf(mixed[1]), HomeMath.catalogTracks(mixed, sources.decodePlatform("yandex")))
        assertEquals(mixed, HomeMath.catalogTracks(mixed, sources.decodePlatform("any")))
        assertEquals(null, sources.decodePlatform("unknown"))
    }
}

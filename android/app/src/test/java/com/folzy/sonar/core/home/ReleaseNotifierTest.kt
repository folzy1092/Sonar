package com.folzy.sonar.core.home

import com.folzy.sonar.core.library.SavedArtist
import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Уведомления о новинках — правила те же, что у `ios/App/ReleaseNotifier.swift` и ПК `new-releases.svelte.ts` (чистая часть, без Android). */
class ReleaseNotifierTest {
    @Test fun releaseHistoryIsPrivateToServerAndUser() {
        val a = ReleaseNotices.suffix("https://example.org", "a/b")
        assertEquals("", ReleaseNotices.suffix("https://example.org", null))
        assertEquals(a, ReleaseNotices.suffix("https://example.org/", "a/b"))
        assertTrue(a.matches(Regex("[.][0-9a-f]{64}")))
        assertFalse(a == ReleaseNotices.suffix("https://example.org", "b"))
        assertFalse(a == ReleaseNotices.suffix("https://other.example.org", "a/b"))
    }

    private val zone = ZoneId.of("Europe/Riga")

    private fun at(month: Int, day: Int, hour: Int = 12, year: Int = 2026): Instant =
        LocalDateTime.of(year, month, day, hour, 0).atZone(zone).toInstant()

    private val now = at(12, 10)

    private fun album(ref: String, released: String, artist: String = "ШИПЫ") =
        ReleaseItem(ref, ReleaseItem.Kind.Album, "Альбом $ref", artist, null, released)

    private fun single(ref: String, released: String, artist: String) = ReleaseItem(
        ref, ReleaseItem.Kind.Track, "Трек $ref", artist, null, released,
        Track(ref = ref, title = "Трек $ref", artist = artist),
    )

    // --- интервал

    @Test
    fun `check is due only after three hours since the last one`() {
        val hour = 3_600_000L
        val last = now.toEpochMilli()
        assertEquals(3L, ReleaseNotices.INTERVAL.toHours())
        assertFalse(ReleaseNotices.isDue(last, last + 3 * hour - 1))
        assertTrue(ReleaseNotices.isDue(last, last + 3 * hour))
        assertTrue(ReleaseNotices.isDue(last, last + 5 * hour))
        // проверок ещё не было
        assertTrue(ReleaseNotices.isDue(0L, last))
    }

    // --- что уведомлять

    @Test
    fun `only releases of the last week are notified`() {
        val feed = listOf(album("ymalb:1", "2026-12-09"), album("ymalb:2", "2026-12-04"), album("ymalb:3", "2026-12-02"))
        // 10 декабря 12:00: 4-е — ещё в пределах недели (6.5 дней), 2-е — уже старое
        assertEquals(
            listOf("album:ymalb:1", "album:ymalb:2"),
            ReleaseNotices.pending(feed, emptyList(), emptyList(), now, zone).map { it.key },
        )
        // дата в будущем не считается
        assertTrue(ReleaseNotices.pending(listOf(album("ymalb:9", "2026-12-20")), emptyList(), emptyList(), now, zone).isEmpty())
    }

    @Test
    fun `no more than three notices per check`() {
        val feed = (1..5).map { album("ymalb:$it", "2026-12-08", artist = "A$it") }
        val first = ReleaseNotices.pending(feed, emptyList(), emptyList(), now, zone)
        assertEquals(ReleaseNotices.MAX_NOTICES, first.size)
        assertEquals(3, ReleaseNotices.MAX_NOTICES)
        assertEquals(listOf("album:ymalb:1", "album:ymalb:2", "album:ymalb:3"), first.map { it.key })

        // отправленные запомнены — следующая проверка берёт остальные, без повторов
        val toasted = ReleaseMath.toastedAfter(first, emptyList(), ReleaseNotices.MEMORY_LIMIT)
        val next = ReleaseNotices.pending(feed, emptyList(), toasted, now, zone)
        assertEquals(listOf("album:ymalb:4", "album:ymalb:5"), next.map { it.key })
        val after = ReleaseMath.toastedAfter(next, toasted, ReleaseNotices.MEMORY_LIMIT)
        assertTrue(ReleaseNotices.pending(feed, emptyList(), after, now, zone).isEmpty())
    }

    @Test
    fun `already seen or notified releases are not repeated`() {
        val feed = listOf(album("ymalb:1", "2026-12-09"), album("ymalb:2", "2026-12-09"), album("ymalb:3", "2026-12-09"))
        // ПК открыл колокольчик («увидел») по ключу записи, ПК показал тост («уведомили») по ref строки ленты
        val pending = ReleaseNotices.pending(feed, seen = listOf("album:ymalb:1"), toasted = listOf("ymalb:2"), now = now, zone = zone)
        assertEquals(listOf("album:ymalb:3"), pending.map { it.key })
    }

    @Test
    fun `album with its tracks is one notice and later tracks do not remind`() {
        val tracks = (1..8).map {
            ReleaseItem(
                "sc:$it", ReleaseItem.Kind.Track, "Трек $it", "ШИПЫ", null, "2026-12-09",
                Track(ref = "sc:$it", title = "Трек $it", artist = "ШИПЫ", album = AlbumRef("scalb:7", "Ночью")),
            )
        }
        val feed = listOf(ReleaseItem("scalb:7", ReleaseItem.Kind.Album, "Ночью", "ШИПЫ", null, "2026-12-09")) + tracks
        val group = ReleaseNotices.pending(feed, emptyList(), emptyList(), now, zone).single()
        assertEquals("album:scalb:7", group.key)
        assertEquals(ReleaseGroup.Kind.Album, group.kind)
        assertEquals(8, group.count)
        assertEquals("У ШИПЫ вышел альбом «Ночью» · 8 треков", ReleaseNotices.text(group))

        // в альбом дописали девятый трек: запись знакомая по ключу
        val bonus = ReleaseItem(
            "sc:9", ReleaseItem.Kind.Track, "Бонус", "ШИПЫ", null, "2026-12-10",
            Track(ref = "sc:9", title = "Бонус", artist = "ШИПЫ", album = AlbumRef("scalb:7", "Ночью")),
        )
        val toasted = ReleaseMath.toastedAfter(listOf(group), emptyList(), ReleaseNotices.MEMORY_LIMIT)
        assertTrue(ReleaseNotices.pending(feed + bonus, emptyList(), toasted, now, zone).isEmpty())
    }

    // --- текст и ссылка

    @Test
    fun `notice text follows the iPhone wording`() {
        val one = ReleaseMath.group(listOf(single("sc:1", "2026-12-09", "Lil Peep"))).single()
        assertEquals("У Lil Peep вышел «Трек sc:1»", ReleaseNotices.text(one))

        val day = ReleaseMath.group(listOf(single("sc:1", "2026-12-09", "Lil Peep"), single("sc:2", "2026-12-09", "Lil Peep"))).single()
        assertEquals(ReleaseGroup.Kind.Tracks, day.kind)
        assertEquals("Lil Peep выложил 2 трека", ReleaseNotices.text(day))

        val lone = ReleaseMath.group(listOf(album("ymalb:1", "2026-12-09"))).single()
        assertEquals("У ШИПЫ вышел «Альбом ymalb:1»", ReleaseNotices.text(lone))
    }

    @Test
    fun `notice link opens an album and plays a track`() {
        val albumGroup = ReleaseMath.group(listOf(album("ymalb:1", "2026-12-09"))).single()
        val albumLink = ReleaseNotices.link(albumGroup)
        assertTrue(albumLink.startsWith("sonar://album/"))
        assertEquals(ReleaseLink(ReleaseLink.Kind.Album, "ymalb:1"), ReleaseNotices.parseLink(albumLink))

        val trackGroup = ReleaseMath.group(listOf(single("sc:5", "2026-12-09", "Lil Peep"))).single()
        val trackLink = ReleaseNotices.link(trackGroup)
        assertEquals("sonar://track/sc:5", trackLink)
        assertEquals(ReleaseLink(ReleaseLink.Kind.Track, "sc:5"), ReleaseNotices.parseLink(trackLink))

        // Ref трека с лишними разделами не открывается внешней ссылкой
        val odd = "ym:12 34/абв"
        val oddGroup = ReleaseMath.group(listOf(single(odd, "2026-12-09", "X"))).single()
        assertNull(ReleaseNotices.parseLink(ReleaseNotices.link(oddGroup)))
    }

    @Test
    fun `foreign and broken links are ignored`() {
        assertNull(ReleaseNotices.parseLink("sonar://play/liked"))
        assertNull(ReleaseNotices.parseLink("sonar://playlist/Ab3xY9z"))
        assertNull(ReleaseNotices.parseLink("sonar://track/"))
        assertNull(ReleaseNotices.parseLink("sonar://track/%ZZ"))
        assertNull(ReleaseNotices.parseLink("https://try-sonar.ru/track/sc:1"))
        assertNull(ReleaseNotices.parseLink("https://example.com/?next=sonar://track/sc:1"))
        assertNull(ReleaseNotices.parseLink(""))
        // ссылка принимается только целиком: ни приставки, ни хвоста
        assertNull(ReleaseNotices.parseLink("sonar://auth/x/sonar://album/1"))
        assertNull(ReleaseNotices.parseLink("sonar://album/1 sonar://track/2"))
        assertNull(ReleaseNotices.parseLink("sonar://album/1 и ещё текст"))
        assertEquals(ReleaseLink(ReleaseLink.Kind.Album, "1"), ReleaseNotices.parseLink("sonar://album/1"))
    }

    // --- память и файл ленты

    @Test
    fun `memory is a json array shared with the PC format`() {
        assertEquals("""["album:ym:1","sc:7"]""", ReleaseNotices.encodeMemory(listOf("album:ym:1", "sc:7")))
        assertEquals(listOf("a", "b"), ReleaseNotices.decodeMemory("""["a","b","a"]"""))
        assertEquals(emptyList(), ReleaseNotices.decodeMemory(null))
        assertEquals(emptyList(), ReleaseNotices.decodeMemory(""))
        assertEquals(emptyList(), ReleaseNotices.decodeMemory("мусор"))
        assertEquals(emptyList(), ReleaseNotices.decodeMemory("""{"a":1}"""))
        // длинная память обрезается до лимита, старые выпадают
        val many = (1..400).map { "k$it" }
        val kept = ReleaseNotices.decodeMemory(ReleaseNotices.encodeMemory(many))
        assertEquals(ReleaseNotices.MEMORY_LIMIT, kept.size)
        assertEquals("k400", kept.last())
    }

    @Test
    fun `feed file keeps the feed and survives garbage`() {
        val dir = File.createTempFile("releases", "").also { it.delete(); it.mkdirs() }
        try {
            val file = File(dir, "sub/releases.json")
            val store = ReleaseFeedFile(file)
            assertEquals(emptyList(), store.load())

            val feed = listOf(album("ymalb:1", "2026-12-09"), single("sc:5", "2026-12-08", "Lil Peep"))
            assertTrue(store.save(feed))
            assertEquals(feed, store.load())
            assertEquals("sc:5", store.load().last().track?.ref)

            file.writeText("не json", Charsets.UTF_8)
            assertEquals(emptyList(), store.load())
        } finally {
            dir.deleteRecursively()
        }
    }

    // --- чьи новинки

    @Test
    fun `with almost no history releases come from follows and liked artists`() {
        val liked = listOf(
            Track(ref = "sc:1", title = "t", artist = "Lil Peep", artists = listOf(ArtistRef("sca:10", "Lil Peep"))),
            Track(ref = "sc:2", title = "t", artist = "ШИПЫ", artists = listOf(ArtistRef("sca:1", "ШИПЫ"))),
        )
        val refs = ReleaseArtists.refs(
            rows = emptyList(),
            logTracks = emptyMap(),
            liked = liked,
            signals = emptyList(),
            saved = listOf(SavedArtist("sca:1", "ШИПЫ")),
            prefs = emptyMap(),
            nowMs = now.toEpochMilli(),
        )
        // подписка первой, артист Любимых — следом, без повторов
        assertEquals(listOf("sca:1", "sca:10"), refs)
    }
}

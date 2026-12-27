package com.folzy.sonar.core.home

import com.folzy.sonar.core.model.AlbumRef
import com.folzy.sonar.core.model.SonarJson
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import org.junit.Test

/** «Новинки» — те же случаи, что `ios/SonarTests/ReleaseMathTests.swift` и ПК `new-releases.test.ts` / `release-groups.test.ts`. */
class ReleaseMathTest {
    @Test
    fun sharedReleaseRequiresEvidenceAndKeepsTheOtherReference() {
        val a = item("ym:11", "2026-11-21").copy(title = "Север", coverUrl = "cover-a")
        val b = a.copy(ref = "sp:22")
        val merged = ReleaseMath.group(listOf(a, b)).single()
        assertTrue(ReleaseMath.groupKnown(merged, setOf(b.ref)))
        assertTrue(b.ref in ReleaseMath.groupMarks(merged))
        for (other in listOf(b.copy(coverUrl = null), b.copy(ref = "ym:12"),
            b.copy(released = "2026-11-20"), b.copy(title = "Север (Live)"))) {
            assertEquals(2, ReleaseMath.group(listOf(a, other)).size)
        }
    }

    private val zone = ZoneId.of("Europe/Riga")

    private fun at(month: Int, day: Int, hour: Int = 12, year: Int = 2026): Instant =
        LocalDateTime.of(year, month, day, hour, 0).atZone(zone).toInstant()

    private val now = at(11, 22)

    private fun item(ref: String, released: String, kind: ReleaseItem.Kind = ReleaseItem.Kind.Album) =
        ReleaseItem(ref = ref, kind = kind, title = ref, artist = "ШИПЫ", released = released)

    @Test
    fun `fresh is the last week and not the future`() {
        assertTrue(ReleaseMath.isFresh("2026-11-22", now, zone))
        assertTrue(ReleaseMath.isFresh("2026-11-16", now, zone))
        assertFalse(ReleaseMath.isFresh("2026-11-14", now, zone))
        assertFalse(ReleaseMath.isFresh("2026-11-30", now, zone))
        assertFalse(ReleaseMath.isFresh("мусор", now, zone))
        assertFalse(ReleaseMath.isFresh("", now, zone))
        assertFalse(ReleaseMath.isFresh("2026-13-40", now, zone))
        assertFalse(ReleaseMath.isFresh("2026-11-22T10:00:00Z", now, zone))
    }

    @Test
    fun `after page refresh not more often than every five minutes`() {
        val base = Instant.ofEpochSecond(1_800_000_000)
        assertTrue(ReleaseMath.afterPageDue(null, base))
        assertFalse(ReleaseMath.afterPageDue(base.minusSeconds(60), base))
        assertTrue(ReleaseMath.afterPageDue(base.minus(ReleaseMath.AFTER_PAGE_GAP), base))
        assertEquals(Duration.ofMinutes(5), ReleaseMath.AFTER_PAGE_GAP)
    }

    @Test
    fun `unseen fresh keeps feed order`() {
        val feed = listOf(item("a", "2026-11-21"), item("b", "2026-11-20"), item("c", "2026-11-01"))
        assertEquals(listOf("b"), ReleaseMath.unseenFresh(feed, setOf("a"), now, zone).map { it.ref })
        assertEquals(listOf("a", "b"), ReleaseMath.unseenFresh(feed, emptySet(), now, zone).map { it.ref })
    }

    @Test
    fun `merge dedupes sorts and limits`() {
        val first = listOf(item("a", "2026-11-01"), item("b", "2026-11-20"))
        val second = listOf(item("b", "2026-11-20"), item("c", "2026-11-10", ReleaseItem.Kind.Track))
        assertEquals(listOf("b", "c", "a"), ReleaseMath.merge(listOf(first, second)).map { it.ref })
        assertEquals(listOf("b", "c"), ReleaseMath.merge(listOf(first, second), limit = 2).map { it.ref })
        assertTrue(ReleaseMath.merge(emptyList()).isEmpty())
        val many = (0 until 80).map { item("r$it", "2026-10-%02d".format(1 + it % 28)) }
        assertEquals(ReleaseMath.FEED_LIMIT, ReleaseMath.merge(listOf(many)).size)
    }

    @Test
    fun `soundcloud date falls back through the fields`() {
        fun date(json: String) = ReleaseMath.soundCloudDate(SonarJson.parseToJsonElement(json))
        assertEquals("2026-11-20", date("""{"release_date":"2026-11-20T00:00:00Z","created_at":"2026-11-01T10:00:00Z"}"""))
        assertEquals("2026-11-18", date("""{"display_date":"2026-11-18T09:00:00Z","created_at":"2026-11-01T10:00:00Z"}"""))
        assertEquals("2026/11/01", date("""{"created_at":"2026/11/01 10:00:00 +0000"}"""))
        assertNull(date("""{"release_date":"2026"}"""))
        assertNull(date("""{"id":1}"""))
    }

    @Test
    fun `remember appends and caps`() {
        assertEquals(listOf("a", "b", "c"), ReleaseMath.remember(listOf("b", "c", "b"), listOf("a", "b")))
        val many = (0 until 700).map { "r$it" }
        val kept = ReleaseMath.remember(listOf("new"), many)
        assertEquals(ReleaseMath.SEEN_LIMIT, kept.size)
        assertEquals("new", kept.last())
        assertFalse("r0" in kept)
    }

    // --- Записи: общий пример с ПК `windows/src/lib/release-groups.fixture.json`

    @Serializable
    private data class FixtureGroup(val key: String, val kind: String, val ref: String, val title: String, val count: Int)

    private class Fixture(val items: List<ReleaseItem>, val groups: List<FixtureGroup>)

    private fun fixture(): Fixture {
        var dir: File? = File("").absoluteFile
        while (dir != null) {
            val file = File(dir, "windows/src/lib/release-groups.fixture.json")
            if (file.exists()) {
                val root = SonarJson.parseToJsonElement(file.readText()) as JsonObject
                return Fixture(
                    SonarJson.decodeFromJsonElement(ListSerializer(ReleaseItem.serializer()), root.getValue("items")),
                    SonarJson.decodeFromJsonElement(ListSerializer(FixtureGroup.serializer()), root.getValue("groups")),
                )
            }
            dir = dir.parentFile
        }
        error("release-groups.fixture.json не найден выше ${File("").absolutePath}")
    }

    private val today = at(12, 5)

    private val allKeys = listOf("album:ym:album:100", "album:ym:album:201", "album:sp:album:300", "day:тихий:2026-12-02")

    @Test
    fun `group matches the pc fixture`() {
        val fx = fixture()
        val got = ReleaseMath.group(fx.items)
        assertTrue(fx.groups.isNotEmpty())
        assertEquals(fx.groups.size, got.size)
        for ((group, want) in got.zip(fx.groups)) {
            assertEquals(want.key, group.key)
            assertEquals(want.kind, group.kind.raw, want.key)
            assertEquals(want.ref, group.ref, want.key)
            assertEquals(want.title, group.title, want.key)
            assertEquals(want.count, group.count, want.key)
        }
    }

    @Test
    fun `track added to an album later does not remind again`() {
        val items = fixture().items
        val album = assertNotNull(ReleaseMath.group(items).firstOrNull())
        val known = ReleaseMath.groupMarks(album).toSet()
        val source = items.first { it.kind == ReleaseItem.Kind.Track && it.track?.album != null }
        val bonusTrack = requireNotNull(source.track).copy(ref = "ym:1999")
        val bonus = ReleaseItem("ym:1999", ReleaseItem.Kind.Track, "Бонус", source.artist, null, source.released, bonusTrack)
        val later = ReleaseMath.group(items + bonus).first()
        assertEquals(9, later.count)
        assertTrue(ReleaseMath.groupKnown(later, known))
    }

    @Test
    fun `old ref memory recognises a day group`() {
        val day = ReleaseMath.group(fixture().items).first { it.kind == ReleaseGroup.Kind.Tracks }
        assertTrue(ReleaseMath.groupKnown(day, setOf("sc:500", "sc:501", "sc:502")))
        assertFalse(ReleaseMath.groupKnown(day, setOf("sc:500")))
    }

    @Test
    fun `unseen groups give one notice per album`() {
        val items = fixture().items
        val fresh = ReleaseMath.unseenGroups(items, emptySet(), today, zone)
        assertEquals(allKeys, fresh.map { it.key })
        val after = fresh.flatMap(ReleaseMath::groupMarks).toSet()
        assertTrue(ReleaseMath.unseenGroups(items, after, today, zone).isEmpty())
    }

    @Test
    fun `notice plan sends limited and marks only what was sent`() {
        val items = fixture().items
        val first = ReleaseMath.groupsToNotify(items, emptyList(), emptyList(), today, 3, zone)
        assertEquals(allKeys.take(3), first.map { it.key })

        // разрешения нет / уведомление не ушло: ничего не отправлено — в «уведомили» ничего не пишем
        assertEquals(listOf("x"), ReleaseMath.toastedAfter(emptyList(), listOf("x"), 300))

        // отправили первые три: в память — их ключи и строки; четвёртая осталась новой
        val toasted = ReleaseMath.toastedAfter(first, listOf("x"), 300)
        assertEquals(listOf("x", "album:ym:album:100"), toasted.take(2))
        assertFalse("day:тихий:2026-12-02" in toasted)
        val next = ReleaseMath.groupsToNotify(items, emptyList(), toasted, today, 3, zone)
        assertEquals(listOf("day:тихий:2026-12-02"), next.map { it.key })

        // ПК открыл колокольчик («увидел») — телефон об этом не говорит, хотя «уведомили» пусто
        val seenOnPc = listOf("album:ym:album:100", "album:ym:album:201")
        val rest = ReleaseMath.groupsToNotify(items, seenOnPc, emptyList(), today, 3, zone)
        assertEquals(listOf("album:sp:album:300", "day:тихий:2026-12-02"), rest.map { it.key })
        assertTrue(ReleaseMath.groupsToNotify(items, emptyList(), emptyList(), today, 0, zone).isEmpty())
        assertTrue(ReleaseMath.groupsToNotify(items, emptyList(), emptyList(), today, -1, zone).isEmpty())
    }

    @Test
    fun `lone album track without the album item becomes a single that plays`() {
        val track = fixture().items.first { it.kind == ReleaseItem.Kind.Track && it.track?.album?.ref == "sp:album:300" }
        val group = ReleaseMath.group(listOf(track)).single()
        assertEquals(ReleaseGroup.Kind.Single, group.kind)
        assertEquals(track.ref, group.ref)
        assertEquals("album:sp:album:300", group.key)
    }

    @Test
    fun `release key uses album, else artist and day`() {
        assertEquals("album:ym:album:1", ReleaseMath.releaseKey(item("ym:album:1", "2026-11-21")))
        val withAlbum = item("sc:1", "2026-11-21", ReleaseItem.Kind.Track).copy(
            track = com.folzy.sonar.core.model.Track(ref = "sc:1", title = "t", artist = "a", album = AlbumRef("scalb:5", "LP")),
        )
        assertEquals("album:scalb:5", ReleaseMath.releaseKey(withAlbum))
        assertEquals("day:шипы:2026-11-21", ReleaseMath.releaseKey(item("sc:2", "2026-11-21", ReleaseItem.Kind.Track)))
    }
}

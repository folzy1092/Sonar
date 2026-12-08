package com.folzy.sonar.core.library

import com.folzy.sonar.core.history.PlayRow
import com.folzy.sonar.core.history.PlaySignal
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

/** Оттенки вкуса — те же примеры, что `ios/SonarTests/TasteShadesTests.swift` и `windows/src/lib/taste-shades.test.ts` (правила общие). */
class TasteShadesTest {
    private fun art(
        key: String,
        plays: Int,
        recent: Int = 0,
        liked: Int = 0,
        skips: Int = 0,
        covers: List<String>? = null,
    ) = ShadeArtist(key, key.uppercase(), plays, recent, liked, skips, covers ?: listOf("c-$key"))

    private fun edge(a: String, b: String, w: Double = 1.0) = ShadeEdge(a, b, w)

    @Test
    fun `linked group together lonely alone`() {
        val g = TasteShades.groups(
            listOf(art("a", 50), art("b", 30), art("c", 10), art("d", 5)),
            listOf(edge("a", "b"), edge("b", "c")),
        )
        assertEquals(listOf(listOf("a", "b", "c"), listOf("d")), g)
    }

    @Test
    fun `weak bridge does not merge`() {
        val a = listOf(art("a1", 40), art("a2", 30), art("a3", 20), art("b1", 35), art("b2", 25), art("b3", 15))
        val e = listOf("a1" to "a2", "a2" to "a3", "a1" to "a3", "b1" to "b2", "b2" to "b3", "b1" to "b3")
            .map { edge(it.first, it.second, 3.0) } + edge("a3", "b3", 0.5)
        val g = TasteShades.groups(a, e).map { it.sorted() }.toSet()
        assertEquals(setOf(listOf("a1", "a2", "a3"), listOf("b1", "b2", "b3")), g)
    }

    @Test
    fun `shares tail order`() {
        val v = TasteShades.view(
            listOf(art("a", 60), art("b", 39), art("tiny", 1), art("liked-only", 0, liked = 2)),
            listOf(edge("a", "liked-only")),
            emptyMap(),
        )
        assertEquals(100, v.total)
        assertEquals(listOf("shade:a", "shade:b", "shade:tiny"), v.shades.map { it.id })
        assertEquals(listOf(60, 39, 1), v.shades.map { it.share })
        assertEquals(listOf("a", "liked-only"), v.shades[0].keys)
        val v2 = TasteShades.view(listOf(art("a", 300), art("b", 199), art("tiny", 1)), emptyList(), emptyMap())
        assertEquals(0, v2.rest?.share)
        assertEquals(1, v2.rest?.count)
    }

    @Test
    fun `at most twelve`() {
        val a = (0 until 15).map { art("x%02d".format(it), 100 - it) }
        val v = TasteShades.view(a, emptyList(), emptyMap())
        assertEquals(12, v.shades.size)
        assertEquals(3, v.rest?.count)
    }

    @Test
    fun names() {
        val three = TasteShades.view(
            listOf(art("a", 3), art("b", 2), art("c", 1)),
            listOf(edge("a", "b"), edge("b", "c")),
            emptyMap(),
        )
        assertEquals(listOf("A", "B", "C"), three.shades[0].names)
        assertEquals(0, three.shades[0].more)
        val five = TasteShades.view(
            listOf("a", "b", "c", "d", "e").mapIndexed { i, key -> art(key, 10 - i) },
            listOf("b", "c", "d", "e").map { edge("a", it) },
            emptyMap(),
        )
        assertEquals(listOf("A", "B"), five.shades[0].names)
        assertEquals(3, five.shades[0].more)
    }

    @Test
    fun `empty and collage`() {
        assertEquals(TasteView(emptyList(), null, 0), TasteShades.view(emptyList(), emptyList(), emptyMap()))
        assertEquals(
            listOf("1", "5", "2", "3"),
            TasteShades.covers(listOf(art("a", 1, covers = listOf("1", "2")), art("b", 1, covers = listOf("1", "3", "4")), art("c", 1, covers = listOf("5")))),
        )
    }

    @Test
    fun `level majority and apply`() {
        val less = ArtistPref("A", ArtistLevel.Less)
        assertEquals(ShadeLevel.Less, TasteShades.level(listOf("a", "b", "c"), mapOf("a" to less, "b" to ArtistPref("B", ArtistLevel.Less))))
        assertNull(TasteShades.level(listOf("a", "b"), mapOf("a" to less)))
        assertEquals(ShadeLevel.Mid, TasteShades.level(listOf("a", "b", "c"), emptyMap()))
        val p = TasteShades.with(emptyMap(), listOf("A", "B"), ShadeLevel.Never)
        assertEquals(mapOf("a" to ArtistPref("A", ArtistLevel.Never), "b" to ArtistPref("B", ArtistLevel.Never)), p)
        assertEquals(emptyMap(), TasteShades.with(p, listOf("A", "B"), ShadeLevel.Mid))
    }

    @Test
    fun hints() {
        val now = 1_000 * TasteShades.HINT_HIDE_MS
        val a = listOf(art("fresh", 5, recent = 4), art("fresh2", 4, recent = 3), art("skipped", 2, skips = 4))
        val hints = TasteShades.hints(a, emptyMap(), listOf(AroundCandidate("Neighbour", "A")), emptyMap(), now)
        assertEquals(listOf(TasteHintKind.Listening, TasteHintKind.Around, TasteHintKind.Skips), hints.map { it.kind })
        assertEquals(listOf("fresh", "neighbour", "skipped"), hints.map { it.key })
        assertEquals(listOf(ArtistLevel.More, ArtistLevel.More, ArtistLevel.Less), hints.map { it.level })

        val one = listOf(art("fresh", 5, recent = 4))
        assertTrue(TasteShades.hints(one, mapOf("fresh" to ArtistPref("FRESH", ArtistLevel.More)), emptyList(), emptyMap(), now).isEmpty())
        val hidden = TasteShades.hide(emptyMap(), "listening:fresh", now)
        assertTrue(TasteShades.hints(one, emptyMap(), emptyList(), hidden, now + 1000).isEmpty())
        assertEquals(1, TasteShades.hints(one, emptyMap(), emptyList(), hidden, now + TasteShades.HINT_HIDE_MS).size)
        assertEquals(mapOf("x" to now), TasteShades.hide(mapOf("old" to 0L), "x", now))
    }

    @Test
    fun `release keys`() {
        val v = TasteShades.view(listOf(art("big", 98), art("lonely", 1), art("one", 1)), emptyList(), emptyMap())
        val keys = TasteShades.releaseKeys(
            v,
            mapOf("one" to ArtistPref("One", ArtistLevel.More), "big" to ArtistPref("Big", ArtistLevel.Less)),
            listOf("Follow Me"),
        )
        assertEquals(setOf("follow me", "one"), keys)
    }

    @Test
    fun `sources from log`() {
        val now = 2_000_000_000_000L
        fun tr(ref: String, names: List<String>, cover: String) = Track(
            ref = ref,
            title = ref,
            artist = names.joinToString(", "),
            artists = names.map { ArtistRef(ref = "sca:$it", name = it) },
            durationMs = 1000,
            coverUrl = cover,
        )
        val t1 = tr("sc:1", listOf("Lil Peep", "XXX"), "c1")
        val t2 = tr("sc:2", listOf("Lil Peep"), "c2")
        val rows = listOf(
            PlayRow("sc:1", "Lil Peep", now, 1000),
            PlayRow("sc:2", "Lil Peep", now, 1000),
            PlayRow("sc:2", "Lil Peep", now - 100 * 86_400_000L, 1000),
        )
        val skip = PlaySignal("sc:9", listOf("other"), PlaySignal.Kind.Skip, 1.0, now)
        val src = TasteSources.build(rows, mapOf("sc:1" to t1, "sc:2" to t2), listOf(t1), listOf(skip), now)
        val peep = src.artists.firstOrNull { it.key == "lil peep" }
        assertEquals(2, peep?.plays)
        assertEquals(1, peep?.liked)
        assertEquals(listOf("c1", "c2"), peep?.covers)
        assertEquals(1, src.artists.firstOrNull { it.key == "other" }?.skips)
        assertEquals(listOf(ShadeEdge("lil peep", "xxx", 1.0)), src.edges)
    }

    @Test
    fun `release refs follow allow and block`() {
        val t = Track(
            ref = "sc:1",
            title = "t",
            artist = "Big",
            artists = listOf(ArtistRef("sca:1", "Big"), ArtistRef("sca:2", "Once")),
            durationMs = 1,
        )
        val saved = listOf(SavedArtist("sca:9", "Tired"))
        assertEquals(listOf("sca:9", "sca:1"), TasteShades.releaseRefs(saved, listOf(t), setOf("big"), emptySet(), 10))
        assertEquals(emptyList(), TasteShades.releaseRefs(saved, listOf(t), setOf("big"), setOf("tired", "big"), 10))
    }

    @Test
    fun `hidden hints survive a round trip and junk is empty`() {
        val map = mapOf("listening:a" to 5L, "skips:b" to 7L)
        assertEquals(map, TasteHidden.decode(TasteHidden.encode(map)))
        assertEquals(emptyMap(), TasteHidden.decode("не json"))
        assertEquals(emptyMap(), TasteHidden.decode(null))
    }
}

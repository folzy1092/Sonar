package com.folzy.sonar.core.home

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.Executor
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * «Капсула дня» — порт `windows/src/lib/daily-capsule.test.ts` и `ios/SonarTests/DailyCapsuleTests.swift`. Общий пример —
 * `windows/src/lib/daily-capsule.fixture.json`: выбор и порядок сходятся с ПК.
 */
class DailyCapsuleTest {
    private lateinit var dir: File
    private val inline = Executor { it.run() }

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("capsule").toFile()
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    private fun track(ref: String, artist: String = "A $ref") =
        Track(ref = ref, title = ref, artist = artist, artists = listOf(ArtistRef("sca:$artist", artist)), durationMs = 1000)

    private fun fixtureFile(): File? {
        // тесты бегут из `android/app`; репо — на два уровня выше
        var folder: File? = File("").absoluteFile
        while (folder != null) {
            val candidate = File(folder, "windows/src/lib/daily-capsule.fixture.json")
            if (candidate.exists()) return candidate
            folder = folder.parentFile
        }
        return null
    }

    private fun tracks(array: JsonArray): List<Track> = array.map {
        val row = it.jsonObject
        Track(
            ref = row["ref"]!!.jsonPrimitive.content,
            title = row["title"]!!.jsonPrimitive.content,
            artist = row["artist"]!!.jsonPrimitive.content,
            durationMs = row["duration_ms"]?.jsonPrimitive?.int ?: 0,
        )
    }

    @Test
    fun `fixture matches the PC`() {
        val file = fixtureFile()
        assumeTrue("нет общего примера рядом с тестами", file != null)
        val cases = Json.parseToJsonElement(file!!.readText()).jsonObject["cases"]!!.jsonArray
        assertTrue(cases.isNotEmpty())
        for (case in cases) {
            val input: JsonObject = case.jsonObject["input"]!!.jsonObject
            val got = DailyCapsule.pick(
                day = input["day"]!!.jsonPrimitive.content,
                stale = tracks(input["stale"]!!.jsonArray),
                near = tracks(input["near"]!!.jsonArray),
                pool = tracks(input["pool"]!!.jsonArray),
                never = input["never"]!!.jsonArray.mapNotNull { (it as JsonPrimitive).contentOrNull },
            )
            val want = case.jsonObject["expect"]!!.jsonArray.map {
                it.jsonObject["ref"]!!.jsonPrimitive.content + "/" + it.jsonObject["slot"]!!.jsonPrimitive.content
            }
            val name = case.jsonObject["name"]!!.jsonPrimitive.content
            assertEquals(want, got.map { it.track.ref + "/" + it.slot.name.lowercase() }, name)
        }
    }

    @Test
    fun `same day gives the same capsule of fifteen`() {
        val list = (0 until 30).map { track("sc:$it", "a$it") }
        val a = DailyCapsule.pick("2026-12-03", list, emptyList(), list, emptyList())
        val b = DailyCapsule.pick("2026-12-03", list, emptyList(), list, emptyList())
        assertEquals(a, b)
        assertEquals(15, a.size)
        assertEquals(15, a.distinctBy { it.track.ref }.size)
    }

    @Test
    fun `never artists are left out`() {
        val list = (0 until 30).map { track("sc:$it", "a$it") }
        val got = DailyCapsule.pick("2026-12-03", list, emptyList(), list, never = listOf("A0", "a1 ", "A-2"))
        assertTrue(got.none { it.track.artist in setOf("a0", "a1") })
    }

    @Test
    fun nearSelectionPrefersNonLeadingDiscoveriesWithoutLosingSlots() {
        val day = "2026-12-03"
        fun list(prefix: String, count: Int) = List(count) { track("$prefix:$it", "$prefix$it") }
        val stale = list("sc", 6)
        val near = list("ym", 12)
        val pool = list("yt", 3)
        val baseline = DailyCapsule.pick(day, stale, near, pool, emptyList())
        val visible = baseline.filter { it.slot == DailyCapsule.Slot.Near }.take(DailyCapsule.VISIBLE_NEAR_COUNT).map { it.track.ref }.toSet()
        val ordered = near.filter { it.ref in visible } + near.filter { it.ref !in visible }
        val avoid = ordered.take(DailyCapsule.VISIBLE_NEAR_COUNT).map { it.ref }.toSet()
        val before = DailyCapsule.pick(day, stale, ordered, pool, emptyList())
        assertEquals(baseline, before)
        val diverse = DailyCapsule.pick(day, stale, ordered, pool, emptyList(), avoidNear = avoid)
        assertEquals(4, before.count { it.track.ref in avoid })
        assertTrue(diverse.none { it.track.ref in avoid })
        assertEquals(before.map { it.slot }, diverse.map { it.slot })
        assertEquals(15, diverse.size)
        assertEquals(15, diverse.distinctBy { it.track.ref }.size)
        assertEquals(diverse, DailyCapsule.pick(day, stale, ordered, pool, emptyList(), avoidNear = avoid))
        val short = ordered.take(2)
        assertEquals(DailyCapsule.pick(day, stale, short, pool, emptyList()),
            DailyCapsule.pick(day, stale, short, pool, emptyList(), avoidNear = short.map { it.ref }.toSet()))
    }

    @Test
    fun `stale order skips recent and puts never played first`() {
        val day = 86_400_000L
        val now = 100 * day
        val liked = listOf("a", "b", "c", "d").map { track(it) }
        val last = mapOf("a" to now - 5 * day, "b" to now - 60 * day, "c" to now - 40 * day)
        assertEquals(listOf("d", "b", "c"), DailyCapsule.staleOrder(liked, { last[it] }, now).map { it.ref })
    }

    @Test
    fun `day is local`() {
        // 2026-12-03 22:30 UTC — в UTC+3 уже 4-е
        val ms = 1_796_337_000_000L
        assertEquals("2026-12-04", DailyCapsule.day(ms, ZoneOffset.ofHours(3)))
        assertEquals("2026-12-03", DailyCapsule.day(ms, ZoneOffset.UTC))
    }

    @Test
    fun `helpers match the PC bit for bit`() {
        assertEquals(0xe40c292c.toInt(), CapsuleRandom.fnv1a("a"))
        assertEquals("zemfira2", CapsuleRandom.key("Zemfira-2!"))
        assertEquals("земфира", CapsuleRandom.key(" Земфира "))
    }

    // --- CapsuleStore

    private class Rig(dir: File, var nowMs: Long = 1_796_337_000_000L, inline: Executor) {
        var liked: List<Track> = emptyList()
        var recent: List<Track> = emptyList()
        var discoveries: List<Track> = emptyList()
        var never: List<String> = emptyList()
        var played: Map<String, Long> = emptyMap()
        var disliked = emptySet<String>()
        var reasonText = ""
        val file = File(dir, "capsule.json")
        private val writer = inline

        fun store(version: String? = null, valid: () -> Boolean = { true }) = CapsuleStore(
            edits = version, current = valid,
            file = file,
            sources = CapsuleSources(
                liked = { liked },
                isLiked = { ref -> liked.any { it.ref == ref } },
                isDisliked = { it in disliked },
                recent = { recent },
                lastPlayed = { { ref -> played[ref] } },
                discoveries = { discoveries },
                reason = { reasonText },
                never = { never },
            ),
            now = { nowMs },
            zone = { ZoneOffset.UTC },
            writer = writer,
        )
    }

    @Test fun cachedCapsuleRequiresSameEditAndOwner() {
        val rig = rig()
        var active = true
        val store = rig.store("v1") { active }
        store.refresh()
        assertTrue(store.tracks.value.isNotEmpty())
        assertEquals(store.tracks.value, rig.store("v1").tracks.value)
        assertTrue(rig.store("v2").tracks.value.isEmpty())
        active = false
        store.invalidate()
        store.refresh()
        assertTrue(store.tracks.value.isEmpty())
        assertTrue(rig.store("v1") { false }.tracks.value.isEmpty())
    }

    private fun rig() = Rig(dir, inline = inline).apply {
        liked = (0 until 12).map { track("sc:l$it", "liked$it") }
        recent = (0 until 5).map { track("sc:r$it", "recent$it") }
        discoveries = (0 until 4).map { track("ym:d$it", "disc$it") }
    }

    @Test
    fun `store builds up to fifteen tracks with slots and notes`() {
        val rig = rig()
        val store = rig.store()
        store.refresh()
        assertEquals(DailyCapsule.SIZE, store.tracks.value.size)
        val notes = store.tracks.value.map { store.note(it.ref) }
        assertTrue(notes.all { it.isNotEmpty() })
        assertTrue("Из Любимых — давно не играл" in notes)
        assertTrue("Случайный из твоей медиатеки" in notes)
        assertEquals("", store.note("sc:nobody"))
    }

    @Test
    fun `near note is the discovery reason, or a default one`() {
        val rig = rig()
        rig.reasonText = "Похоже на Земфира"
        val withReason = rig.store().also { it.refresh() }
        val near = withReason.tracks.value.filter { it.ref.startsWith("ym:") }
        assertEquals(rig.discoveries.size, near.size)
        assertTrue(near.all { withReason.note(it.ref) == "Похоже на Земфира" })

        val plain = Rig(dir = Files.createTempDirectory(dir.toPath(), "plain").toFile(), inline = inline).apply {
            liked = rig.liked
            recent = rig.recent
            discoveries = rig.discoveries
        }.store().also { it.refresh() }
        assertTrue(plain.tracks.value.filter { it.ref.startsWith("ym:") }.all { plain.note(it.ref) == "Новое рядом с твоим вкусом" })
    }

    @Test
    fun `same day does not reshuffle and next day does`() {
        val rig = rig()
        val store = rig.store()
        store.refresh()
        val first = store.tracks.value.map { it.ref }
        rig.nowMs += 3_600_000
        store.refresh()
        assertEquals(first, store.tracks.value.map { it.ref })
        rig.nowMs += 86_400_000
        store.refresh()
        assertEquals(DailyCapsule.SIZE, store.tracks.value.size)
        assertTrue(first != store.tracks.value.map { it.ref })
    }

    @Test
    fun `capsule survives restart and is not rebuilt the same day`() {
        val rig = rig()
        val store = rig.store()
        store.refresh()
        rig.liked = emptyList() // если бы пересчитали — вышло бы другое
        val reloaded = rig.store()
        assertEquals(store.tracks.value.map { it.ref }, reloaded.tracks.value.map { it.ref })
        reloaded.refresh()
        assertEquals(store.tracks.value.map { it.ref }, reloaded.tracks.value.map { it.ref })
    }

    @Test
    fun `discoveries that appear later rebuild the capsule once`() {
        val rig = rig()
        rig.discoveries = emptyList()
        val store = rig.store()
        store.refresh()
        assertTrue(store.tracks.value.none { it.ref.startsWith("ym:") })
        rig.discoveries = (0 until 4).map { track("ym:d$it", "disc$it") }
        store.refresh()
        assertEquals(DailyCapsule.SIZE, store.tracks.value.size)
        assertTrue(store.tracks.value.any { it.ref.startsWith("ym:") }, "утренняя капсула без «Открытий» добирает их, как появятся")
    }

    @Test
    fun `liked discoveries are not near and never artists are skipped`() {
        val rig = rig()
        rig.discoveries = listOf(track("sc:l0", "liked0"), track("ym:d9", "blocked"))
        rig.never = listOf("Blocked")
        val store = rig.store()
        store.refresh()
        assertTrue(store.tracks.value.none { it.ref == "ym:d9" })
        assertTrue(store.tracks.value.map { store.note(it.ref) }.none { it == "Новое рядом с твоим вкусом" }, "своих Любимых в «рядом» нет")
    }

    @Test
    fun `a five track snapshot grows the same day and new exclusions replace cached tracks`() {
        val rig = rig()
        val all = rig.liked
        rig.liked = all.take(5)
        rig.recent = emptyList()
        rig.discoveries = emptyList()
        val first = rig.store().also { it.refresh() }
        assertEquals(5, first.tracks.value.size)
        rig.liked = all
        rig.discoveries = (0 until 8).map { track("ym:new$it") }
        val restored = rig.store().also { it.refresh() }
        assertEquals(15, restored.tracks.value.size)
        val blocked = restored.tracks.value.first { it.ref.startsWith("ym:") }.ref
        rig.disliked = setOf(blocked)
        restored.refresh()
        assertEquals(15, restored.tracks.value.size)
        assertTrue(restored.tracks.value.none { it.ref == blocked })
    }

    @Test
    fun `small library fills what it can`() {
        val rig = rig()
        rig.liked = listOf(track("sc:l0", "only"))
        rig.recent = emptyList()
        rig.discoveries = emptyList()
        val store = rig.store()
        store.refresh()
        assertEquals(listOf("sc:l0"), store.tracks.value.map { it.ref })
    }

    @Test
    fun `local midnight moves the day`() {
        val msk: ZoneId = ZoneOffset.ofHours(3)
        // 2026-12-03 20:59 UTC = 23:59 MSK; через две минуты в Москве уже 4-е
        val before = 1_796_331_540_000L
        assertEquals("2026-12-03", DailyCapsule.day(before, msk))
        assertEquals("2026-12-04", DailyCapsule.day(before + 120_000, msk))
    }
}

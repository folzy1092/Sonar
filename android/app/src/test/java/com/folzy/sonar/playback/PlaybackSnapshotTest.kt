package com.folzy.sonar.playback

import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Test

// Модель снимка очереди, разбор, окно, выбор ячейки, восстановление по режимам (docs/RELIABILITY_7.md п.7).
class PlaybackSnapshotTest {
    private fun track(ref: String, duration: Int = 200_000, available: Boolean = true, url: String? = null) =
        Track(ref = ref, title = "t-$ref", artist = "a", durationMs = duration, available = available, url = url)

    private fun build(
        tracks: List<Track>,
        order: List<Int> = tracks.indices.toList(),
        pos: Int = 0,
        positionMs: Long = 1_000,
        shuffle: Boolean = false,
        repeat: RepeatMode = RepeatMode.Off,
        context: String? = "Любимые",
        account: String = "u1",
    ) = PlaybackSnapshot.build(account, 5, 100, tracks, order, pos, positionMs, shuffle, repeat, context)

    private fun roundTrip(s: PlaybackSnapshot, account: String = s.account) = PlaybackSnapshot.parse(PlaybackSnapshot.encode(s), account)

    // --- сборка и разбор

    @Test
    fun remapsRepeatedEntriesWhenSavingWindowAndRestoringSingleTrack() {
        val x = track("sc:x")
        val tracks = List(PlaybackSnapshot.MAX_TRACKS + 5) { x }
        val order = tracks.indices.reversed().toList()
        val raw = PlaybackSnapshot.build(
            "a", 43, 20, tracks, order, order.lastIndex, 55L, true, RepeatMode.All, "Тест",
            origins = QueueOrigins(manual = setOf(0, tracks.lastIndex), automatic = setOf(1)),
        )!!
        val restored = roundTrip(raw)!!
        assertNull(roundTrip(raw, account = "b"))
        assertEquals(QueueOrigins(setOf(0), setOf(1)), restored.origins)
        val full = QueueRestore.plan(restored, RestoreMode.QUEUE) { true }!!
        assertEquals(QueueOrigins(setOf(full.pos), setOf(full.pos - 1)), full.origins.inOrder(full.order))
        val current = QueueRestore.plan(restored, RestoreMode.TRACK) { true }!!
        assertEquals(QueueOrigins(manual = setOf(0)), current.origins)
    }

    @Test
    fun missingOrStaleOriginFieldsDoNotGuessByRefOrLoseTracks() {
        val snapshot = build(listOf(track("sc:x"), track("sc:x")))!!
        val legacy = PlaybackSnapshot.encode(snapshot)
            .replace(",\"manual_indices\":[]", "").replace(",\"auto_indices\":[]", "")
        assertFalse("indices" in legacy)
        assertEquals(QueueOrigins(), PlaybackSnapshot.parse(legacy, snapshot.account)!!.origins)
        val stale = snapshot.copy(manualIndices = setOf(1, 5), autoIndices = setOf(-1, 0, 1))
        val clean = roundTrip(stale)!!
        assertEquals(snapshot.order, clean.order)
        assertEquals(QueueOrigins(setOf(1), setOf(0)), clean.origins)
    }

    @Test
    fun keepsDuplicatesAndShuffledOrder() {
        val a = track("sc:1")
        val tracks = listOf(a, track("sc:2"), a, track("sc:3"))
        val s = build(tracks, order = listOf(2, 3, 0, 1), pos = 1, shuffle = true, repeat = RepeatMode.All)!!
        val back = roundTrip(s)!!
        assertEquals(listOf("sc:1", "sc:2", "sc:1", "sc:3"), back.tracks.map { it.ref })
        assertEquals(listOf(2, 3, 0, 1), back.order)
        assertEquals(1, back.pos)
        assertTrue(back.shuffle)
        assertEquals(RepeatMode.All, back.repeat)
        assertEquals("Любимые", back.context)
        assertEquals(1_000, back.positionMs)
        assertEquals(2, back.v)
    }

    @Test
    fun streamUrlAndSecretsAreNotStored() {
        val dirty = Track(
            ref = "sc:1", title = "t", artist = "a", durationMs = 1000,
            url = "https://cdn.example/stream.mp3?sig=abc", coverUrl = "https://img.example/c.jpg?size=500&token=zzz&auth=1",
            artists = listOf(ArtistRef("sca:1", "a", "https://img.example/a.jpg?jwt=qq")),
        )
        val encoded = PlaybackSnapshot.encode(build(listOf(dirty))!!)
        assertFalse(encoded.contains("stream.mp3"))
        assertFalse(encoded.contains("sig=abc"))
        assertFalse(encoded.contains("token"))
        assertFalse(encoded.contains("jwt"))
        val back = PlaybackSnapshot.parse(encoded, "u1")!!
        assertNull(back.tracks[0].url)
        assertEquals("https://img.example/c.jpg?size=500", back.tracks[0].coverUrl)
        assertNull(back.tracks[0].artists[0].avatarUrl.takeIf { it?.contains("jwt") == true })
    }

    @Test
    fun urlInRawJsonIsDroppedOnParse() {
        val raw = PlaybackSnapshot.encode(build(listOf(track("sc:1")))!!).replace("\"url\":null", "\"url\":\"https://x/y?sig=1\"")
        assertNull(PlaybackSnapshot.parse(raw, "u1")!!.tracks[0].url)
    }

    @Test
    fun positionPastTrackEndIsClampedOnBuild() {
        val s = build(listOf(track("a", duration = 180_000)), positionMs = 181_500)!!
        assertEquals(180_000, s.positionMs)
        assertNotNull(roundTrip(s), "обрезанное читается обратно")
        assertEquals(0, build(listOf(track("a")), positionMs = -7)!!.positionMs)
        assertEquals(500_000, build(listOf(track("a", duration = 0)), positionMs = 500_000)!!.positionMs, "длительность неизвестна — как есть")
    }

    @Test
    fun repeatedIndexesInOrderAreRejectedOnParse() {
        val good = PlaybackSnapshot.encode(build(listOf(track("a"), track("b")), pos = 1)!!)
        assertNotNull(PlaybackSnapshot.parse(good, "u1"))
        assertNull(PlaybackSnapshot.parse(good.replace("\"order\":[0,1]", "\"order\":[1,1]"), "u1"), "индекс дважды в порядке")
        assertNull(PlaybackSnapshot.parse(good.replace("\"order\":[0,1]", "\"order\":[0,1,0]"), "u1"))
    }

    @Test
    fun emptyQueueAndBrokenPositionBuildNothing() {
        assertNull(build(emptyList()))
        assertNull(build(listOf(track("sc:1")), pos = 1))
        assertNull(build(listOf(track("sc:1")), order = listOf(0, 3)))
    }

    @Test
    fun tracksRemovedFromOrderDropOut() {
        val tracks = listOf(track("a"), track("b"), track("c"))
        val s = build(tracks, order = listOf(2, 0), pos = 0)!!
        assertEquals(listOf("a", "c"), s.tracks.map { it.ref })
        assertEquals(listOf(1, 0), s.order)
        assertEquals("c", s.tracks[s.order[s.pos]].ref)
    }

    @Test
    fun longQueueKeepsWindowAroundCurrent() {
        val tracks = (0 until 4000).map { track("t$it") }
        val middle = build(tracks, pos = 1000)!!
        assertEquals(PlaybackSnapshot.MAX_TRACKS, middle.order.size)
        assertEquals(PlaybackSnapshot.PAST_KEEP, middle.pos)
        assertEquals("t1000", middle.tracks[middle.order[middle.pos]].ref)
        assertEquals("t950", middle.tracks[middle.order.first()].ref)

        val head = build(tracks, pos = 10)!!
        assertEquals(10, head.pos)
        assertEquals("t0", head.tracks[head.order.first()].ref)

        val tail = build(tracks, pos = 3900)!!
        assertEquals(PlaybackSnapshot.MAX_TRACKS, tail.order.size)
        assertEquals("t3999", tail.tracks[tail.order.last()].ref)
        assertEquals("t3900", tail.tracks[tail.order[tail.pos]].ref)
        assertEquals("t2000", tail.tracks[tail.order.first()].ref, "хвост короче окна — прошлых больше 50")
        assertNotNull(roundTrip(tail))
    }

    @Test
    fun longShuffledQueueStaysConsistent() {
        val tracks = (0 until 2100).map { track("t$it") }
        val order = (0 until 2100).toList().reversed()
        val s = build(tracks, order = order, pos = 2000, shuffle = true)!!
        assertEquals("t99", s.tracks[s.order[s.pos]].ref)
        assertTrue(s.order.size <= PlaybackSnapshot.MAX_TRACKS)
        assertNotNull(roundTrip(s))
    }

    @Test
    fun brokenInputParsesToNull() {
        val good = PlaybackSnapshot.encode(build(listOf(track("a"), track("b")), pos = 1)!!)
        assertNotNull(PlaybackSnapshot.parse(good, "u1"))
        assertNull(PlaybackSnapshot.parse(null, "u1"))
        assertNull(PlaybackSnapshot.parse("", "u1"))
        assertNull(PlaybackSnapshot.parse("{not json", "u1"))
        assertNull(PlaybackSnapshot.parse(good.dropLast(20), "u1"))
        assertNull(PlaybackSnapshot.parse(good, "other"), "чужой аккаунт")
        assertNull(PlaybackSnapshot.parse(good.replace("\"v\":2", "\"v\":1"), "u1"), "версия")
        assertNull(PlaybackSnapshot.parse(good.replace("\"v\":2", "\"v\":3"), "u1"), "версия")
        assertNull(PlaybackSnapshot.parse(good.replace("\"pos\":1", "\"pos\":7"), "u1"), "позиция в порядке мимо")
        assertNull(PlaybackSnapshot.parse(good.replace("\"order\":[0,1]", "\"order\":[0,9]"), "u1"), "индекс мимо списка")
        assertNull(PlaybackSnapshot.parse(good.replace("\"order\":[0,1]", "\"order\":[]"), "u1"), "пустой порядок")
        assertNull(PlaybackSnapshot.parse(good.replace("\"position_ms\":1000", "\"position_ms\":999999"), "u1"), "дальше конца трека")
        assertNull(PlaybackSnapshot.parse(good.replace("\"position_ms\":1000", "\"position_ms\":-5"), "u1"), "отрицательная секунда")
        assertNull(PlaybackSnapshot.parse(good.replace("\"repeat\":\"off\"", "\"repeat\":\"bogus\""), "u1"), "повтор")
        assertNull(PlaybackSnapshot.parse(good.replace("\"shuffle\":false", "\"shuffle\":\"yes\""), "u1"), "тип")
        assertNull(PlaybackSnapshot.parse(good.replace("\"ref\":\"a\"", "\"ref\":\"\""), "u1"), "пустой ref")
        assertNull(PlaybackSnapshot.parse(good.replace("\"seq\":5", "\"seq\":-1"), "u1"), "номер")
    }

    @Test
    fun tooLongListsAreRejected() {
        val tracks = (0 until 2001).map { track("t$it") }
        val s = PlaybackSnapshot(
            account = "u1", seq = 1, savedAt = 1, tracks = tracks, order = tracks.indices.toList(), pos = 0,
            positionMs = 0, shuffle = false, repeat = RepeatMode.Off,
        )
        assertNull(roundTrip(s))
    }

    // --- выбор ячейки

    private fun cell(ref: String, seq: Long = 1) =
        PlaybackSnapshot.encode(PlaybackSnapshot.build("u1", seq, 1, listOf(track(ref)), listOf(0), 0, 0, false, RepeatMode.Off, null)!!)

    private fun refOf(p: Picked) = p.snapshot?.tracks?.first()?.ref

    @Test
    fun firstAttemptTakesCurAndFallsBackToPrev() {
        assertEquals("cur", refOf(PlaybackSnapshot.pick(SnapshotLoad(cell("cur"), cell("prev"), 2, 0), "u1")))
        assertEquals("prev", refOf(PlaybackSnapshot.pick(SnapshotLoad("{broken", cell("prev"), 2, 0), "u1")))
        assertEquals("prev", refOf(PlaybackSnapshot.pick(SnapshotLoad(null, cell("prev"), null, 0), "u1")))
        assertNull(PlaybackSnapshot.pick(SnapshotLoad("{broken", "{broken", 2, 0), "u1").snapshot)
        assertFalse(PlaybackSnapshot.pick(SnapshotLoad(null, null, null, 0), "u1").clear)
    }

    @Test
    fun secondAttemptTakesPrevOnly() {
        val picked = PlaybackSnapshot.pick(SnapshotLoad(cell("cur"), cell("prev"), 2, 1), "u1")
        assertEquals("prev", refOf(picked))
        assertFalse(picked.clear)
        assertNull(PlaybackSnapshot.pick(SnapshotLoad(cell("cur"), null, 2, 1), "u1").snapshot)
    }

    @Test
    fun thirdAttemptRestoresNothingAndAsksToClear() {
        for (attempts in listOf(2, 3, 10)) {
            val picked = PlaybackSnapshot.pick(SnapshotLoad(cell("cur"), cell("prev"), 2, attempts), "u1")
            assertNull(picked.snapshot)
            assertTrue(picked.clear)
        }
        assertNull(PlaybackSnapshot.pick(null, "u1").snapshot)
    }

    @Test
    fun otherAccountSnapshotIsNeverPicked() {
        assertNull(PlaybackSnapshot.pick(SnapshotLoad(cell("cur"), cell("prev"), 2, 0), "u2").snapshot)
    }

    // --- ближайший доступный

    @Test
    fun nearestAvailablePrefersSelfThenForwardThenBack() {
        val list = listOf("a", "b", "c", "d", "e")
        assertEquals(2, nearestAvailable(list, 2) { true })
        assertEquals(3, nearestAvailable(list, 2) { it == "d" || it == "a" })
        assertEquals(0, nearestAvailable(list, 2) { it == "a" })
        assertEquals(4, nearestAvailable(list, 0) { it == "e" })
        assertNull(nearestAvailable(list, 2) { false })
        assertNull(nearestAvailable(emptyList<String>(), 0) { true })
        assertEquals(1, nearestAvailable(list, 9) { it == "b" }, "позиция за краем — назад")
    }

    // --- режимы

    private fun sample(context: String? = "Любимые", repeat: RepeatMode = RepeatMode.All) = PlaybackSnapshot.build(
        "u1", 1, 1, listOf(track("a"), track("b", available = false), track("c"), track("d")),
        order = listOf(2, 0, 3, 1), pos = 1, positionMs = 42_000, shuffle = true, repeat = repeat, context = context,
    )!!

    @Test
    fun queueModeRestoresEverythingOnTheSameSecond() {
        val s = sample()
        val r = QueueRestore.plan(s, RestoreMode.QUEUE) { it.available }!!
        assertEquals(4, r.tracks.size, "недоступный остаётся в очереди")
        assertEquals(s.tracks, r.tracks)
        assertEquals(listOf(2, 0, 3, 1), r.order)
        assertEquals(1, r.pos)
        assertEquals(42_000, r.positionMs)
        assertTrue(r.shuffle)
        assertEquals(RepeatMode.All, r.repeat)
        assertEquals("Любимые", r.context)
    }

    @Test
    fun trackModeKeepsOnlyCurrentTrack() {
        val r = QueueRestore.plan(sample(repeat = RepeatMode.One), RestoreMode.TRACK) { true }!!
        assertEquals(listOf("a"), r.tracks.map { it.ref })
        assertEquals(listOf(0), r.order)
        assertEquals(0, r.pos)
        assertEquals(42_000, r.positionMs)
        assertTrue(r.shuffle, "шаффл остаётся")
        assertEquals(RepeatMode.One, r.repeat)
        assertEquals(RepeatMode.All, QueueRestore.plan(sample(repeat = RepeatMode.All), RestoreMode.TRACK) { true }!!.repeat, "повтор остаётся")
    }

    @Test
    fun noAvailableTracksOnlineStaysOnOriginalTrack() {
        val s = sample()
        val queue = QueueRestore.plan(s, RestoreMode.QUEUE) { false }!!
        assertEquals(s.order, queue.order)
        assertEquals(s.pos, queue.pos)
        assertEquals(42_000, queue.positionMs)
        val track = QueueRestore.plan(s, RestoreMode.TRACK) { false }!!
        assertEquals(listOf("a"), track.tracks.map { it.ref }, "исходный трек, а не null")
        assertEquals(42_000, track.positionMs)
        assertNull(QueueRestore.plan(s, RestoreMode.QUEUE, pruneUnavailable = true) { false }, "офлайн — играть нечего")
        assertNull(QueueRestore.plan(s, RestoreMode.TRACK, pruneUnavailable = true) { false })
    }

    @Test
    fun noneModeRestoresNothing() {
        assertNull(QueueRestore.plan(sample(), RestoreMode.NONE) { true })
    }

    @Test
    fun unavailableCurrentMovesToNearestWithoutLosingQueue() {
        val s = sample()
        // порядок игры: c, a, d, b; текущий — a (pos 1)
        val ahead = QueueRestore.plan(s, RestoreMode.QUEUE) { it.ref != "a" }!!
        assertEquals(2, ahead.pos, "вперёд: d")
        assertEquals(0, ahead.positionMs, "другой трек — с начала")
        assertEquals(s.order, ahead.order)
        assertEquals(s.tracks, ahead.tracks)
        val back = QueueRestore.plan(s, RestoreMode.QUEUE) { it.ref == "c" }!!
        assertEquals(0, back.pos, "вперёд никого — назад: c")
        assertEquals(listOf("d"), QueueRestore.plan(s, RestoreMode.TRACK) { it.ref != "a" }!!.tracks.map { it.ref })
    }

    @Test
    fun offlineKeepsOnlyAvailableTracks() {
        val s = sample()
        val r = QueueRestore.plan(s, RestoreMode.QUEUE, pruneUnavailable = true) { it.ref == "c" || it.ref == "d" }!!
        val played = r.order.map { r.tracks[it].ref }
        assertEquals(listOf("c", "d"), played, "a и b ушли, текущий — ближайший доступный")
        assertEquals("d", played[r.pos])
    }

    @Test
    fun shuffleAfterOfflineRestoreKeepsOnlyAvailableRowsAndTheSameDuplicate() {
        val same = track("sc:1")
        val saved = build(
            tracks = listOf(track("remote"), same, track("local"), same, track("remote2")),
            order = listOf(0, 2, 3, 4, 1), pos = 2, positionMs = 42_000, shuffle = true,
        )!!
        val restored = QueueRestore.plan(roundTrip(saved)!!, RestoreMode.QUEUE, pruneUnavailable = true) {
            it.ref == same.ref || it.ref == "local"
        }!!
        assertEquals(listOf(2, 3, 1), restored.order)
        assertEquals(3, restored.order[restored.pos])
        assertEquals(42_000L, restored.positionMs)

        val (plain, pos) = PlaybackPlan.reorder(restored.order, restored.pos, shuffle = false)
        assertEquals(listOf(1, 2, 3), plain)
        assertEquals(3, plain[pos])
        val (shuffled, nextPos) = PlaybackPlan.reorder(plain, pos, shuffle = true) { 0.2 }
        assertEquals(0, nextPos)
        assertEquals(3, shuffled[nextPos])
        assertEquals(plain, shuffled.sorted())
    }

    @Test
    fun roomContextIsDropped() {
        assertNull(QueueRestore.plan(sample(context = "room:42"), RestoreMode.QUEUE) { true }!!.context)
    }

    @Test
    fun restoreModeReadsSettingWithQueueDefault() {
        assertEquals(RestoreMode.NONE, RestoreMode.of("none"))
        assertEquals(RestoreMode.TRACK, RestoreMode.of("track"))
        assertEquals(RestoreMode.QUEUE, RestoreMode.of("queue"))
        assertEquals(RestoreMode.QUEUE, RestoreMode.of(null))
        assertEquals(RestoreMode.QUEUE, RestoreMode.of("мусор"))
        assertEquals("general.restore", RestoreMode.KEY)
    }

    // --- когда писать

    @Test
    fun pacerWritesOnChangeAndEveryTenSecondsWhilePlaying() {
        val tracks = listOf(track("a"))
        val order = listOf(0)
        fun key(pos: Int = 0, playing: Boolean = true) = SnapshotPacer.Key(tracks, order, pos, false, RepeatMode.Off, null, playing)
        val pacer = SnapshotPacer()
        assertTrue(pacer.due(key(), true, 0), "первая запись")
        assertFalse(pacer.due(key(), true, 9_999))
        assertTrue(pacer.due(key(), true, 10_000), "срок позиции")
        assertFalse(pacer.due(key(), true, 15_000))
        assertTrue(pacer.due(key(pos = 1), true, 15_001), "сменился трек — сразу")
        assertTrue(pacer.due(key(playing = false), false, 15_002), "пауза — сразу")
        assertFalse(pacer.due(key(playing = false), false, 99_000), "на паузе позиция не меняется")
        assertTrue(pacer.due(key(playing = false), false, 99_001, force = true), "перемотка")
    }

    @Test
    fun pacerSeesNewListInstanceAsChange() {
        val pacer = SnapshotPacer()
        val order = listOf(0)
        assertTrue(pacer.due(SnapshotPacer.Key(listOf(track("a")), order, 0, false, RepeatMode.Off, null, false), false, 0))
        assertTrue(pacer.due(SnapshotPacer.Key(listOf(track("a"), track("b")), order, 0, false, RepeatMode.Off, null, false), false, 1))
    }

    @Test
    fun adoptedStateIsNotWrittenAgain() {
        val tracks = listOf(track("a"))
        val order = listOf(0)
        val key = SnapshotPacer.Key(tracks, order, 0, false, RepeatMode.Off, null, false)
        val pacer = SnapshotPacer()
        pacer.adopt(key, 0)
        assertFalse(pacer.due(key, false, 50_000))
    }

    @Test
    fun seqNeverGoesBackEvenWhenClockDoes() {
        val pacer = SnapshotPacer()
        val first = pacer.nextSeq(1_000)
        assertEquals(1_000, first)
        assertEquals(1_001, pacer.nextSeq(500), "часы откатились")
        assertEquals(1_002, pacer.nextSeq(1_002))
        pacer.seed(5_000)
        assertEquals(5_001, pacer.nextSeq(10))
        pacer.forget()
        assertEquals(5_002, pacer.nextSeq(10), "выход не сбрасывает номер")
    }
}

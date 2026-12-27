package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.history.Taste
import com.folzy.sonar.core.library.ArtistPrefsSplit
import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Волна целиком на заглушках сервисов — порт `WaveTests.swift` («Волна целиком»). */
class MyWaveTest {
    private class FakeSource : WaveSource {
        val similarByRef = HashMap<String, List<Track>>()
        val topByRef = HashMap<String, List<Track>>()
        var fresh: List<DatedTrack> = emptyList()
        var freshCalls = 0
        var failAll = false

        override suspend fun similar(ref: String, limit: Int): List<Track> {
            if (failAll) error("сеть не ответила")
            return similarByRef[ref].orEmpty()
        }

        override suspend fun artistTop(ref: String, limit: Int): List<Track> {
            if (failAll) error("сеть не ответила")
            return topByRef[ref].orEmpty()
        }

        override suspend fun freshReleases(artists: List<String>): List<DatedTrack> {
            freshCalls += 1
            return fresh
        }
    }

    private class FakeInputs : WaveInputs {
        var liked = emptyList<Track>()
        var disliked = emptySet<String>()
        var recent = emptyList<Track>()
        var selected = emptyList<Pair<String,String>>()
        var known = emptySet<String>()
        var source = WaveSourceChoice()
        var excluded = emptySet<String>()
        var chosenStyle = WaveStyle.Policy("any", "any")
        override fun catalog() = source
        override fun style() = chosenStyle
        override fun starterArtists() = selected

        override fun liked() = liked

        override fun disliked() = disliked

        override fun moods() = emptyMap<String, List<String>>()

        override fun recent() = recent

        override fun finishedRefs(limit: Int) = emptyList<String>()

        override fun allPlayedRefs() = emptySet<String>()

        override fun playedRefs(withinDays: Double) = emptySet<String>()

        override fun taste(liked: List<Track>) = Taste(likedArtists = known)

        override fun artistPrefs() = ArtistPrefsSplit(emptyMap(), excluded)

        override fun followedArtists() = emptyList<String>()
    }

    private fun wave(source: WaveSource, inputs: WaveInputs, now: () -> Long = { 0L }) =
        MyWave(source, inputs, random = zero, now = now)

    @Test
    fun twoStarterArtistsSupplyTheOrdinaryWaveWithoutCreatingHistory() = runBlocking {
        val source = FakeSource()
        val inputs = FakeInputs()
        inputs.selected = listOf("sca:1" to "One", "yma:2" to "Two")
        val one = makeTrack("sc:101", "One", artistRef = "sca:1")
        val two = makeTrack("ym:202", "Two", artistRef = "yma:2")
        source.topByRef["sca:1"] = listOf(makeTrack("sc:wrong", "One", artistRef = "sca:other"), one)
        source.topByRef["yma:2"] = listOf(two)
        source.similarByRef[one.ref] = (1..5).map { makeTrack("sc:s$it", "Next$it", plays = 100000) }
        source.similarByRef[two.ref] = (1..5).map { makeTrack("ym:s$it", "Else$it", plays = 100000) }
        inputs.disliked = setOf("sc:s1")
        val wave = wave(source, inputs)
        val first = wave.start(null).map { it.ref }.toSet()
        assertTrue(first.containsAll(listOf(one.ref, two.ref)))
        assertFalse("sc:wrong" in first || "sc:s1" in first)
        assertTrue(first.size <= 4 && first.isNotEmpty())
        val next = wave.more().map { it.ref }.toSet()
        assertTrue(next.isNotEmpty() && first.intersect(next).isEmpty())
        assertTrue(inputs.liked.isEmpty() && inputs.allPlayedRefs().isEmpty())
    }

    @Test
    fun serviceAndLyricsFiltersAreExplicitAndNeverRelaxedWithFewMatches() = runBlocking {
        val input = FakeInputs()
        val source = FakeSource()
        val seed = makeTrack("ym:1", "Seed")
        input.liked = listOf(seed)
        input.chosenStyle = WaveStyle.Policy("en", "rap")
        val good = makeTrack("ym:10", "Alpha", tags = "rap vocals en")
        source.similarByRef[seed.ref] = listOf(good, makeTrack("sc:10", "Beta", tags = "rap vocals en"), good.copy(ref = "ym:11", tags = "rap vocals ru"),
            good.copy(ref = "ym:12", tags = "jazz vocals en"))
        input.source = WaveSourceChoice(com.folzy.sonar.core.model.ServiceID.Ym)
        val mix = wave(source, input)
        assertEquals(listOf(good), mix.start(null))
        assertEquals(WaveReason.Similar, mix.feedback.explanation[good.ref])
        input.source = WaveSourceChoice(com.folzy.sonar.core.model.ServiceID.Yt)
        val shortage = runCatching { mix.more() }.exceptionOrNull()
        assertEquals(WaveSources.EMPTY, (shortage as WaveError).ru)
        input.source = WaveSourceChoice()
        assertEquals(listOf("sc:10"), mix.more().map { it.ref })
    }

    @Test
    fun lessPersistsAcrossPortionsButUndoDoesNotRemovePermanentExclusions() = runBlocking {
        val input = FakeInputs()
        val source = FakeSource()
        val seed = makeTrack("sc:1", "Seed")
        input.recent = listOf(seed)
        input.excluded = setOf("bad")
        val artist = makeTrack("sc:2", "Alpha")
        val blocked = listOf(artist.copy(ref = "ym:4", artist = "BAD", artists = emptyList()),
            makeTrack("sc:5", "Guest", title = "Song (feat. BAD)"), makeTrack("yt:6", "Uploader", title = "BAD - Song"))
        source.similarByRef[seed.ref] = listOf(artist) + blocked
        val mix = wave(source, input)
        assertEquals(listOf(artist), mix.start(null))
        assertTrue(mix.feedback.reduce(artist))
        val copy = makeTrack("ym:9", "ALPHA")
        // Три других артиста между повторами обязательны даже при отмене.
        val others = (1..3).map { makeTrack("sc:1$it", "Other $it") }
        source.similarByRef[seed.ref] = listOf(copy) + others + blocked
        assertEquals(others, mix.more())
        assertFalse(mix.feedback.undo("bad"))
        assertTrue(mix.feedback.undo("alpha"))
        assertEquals(listOf(copy), mix.more())
        assertEquals(setOf("bad"), input.excluded)
    }

    @Test
    fun shortageReflectsOnlyTheCurrentDeliveredPortion() = runBlocking {
        val input = FakeInputs()
        val source = FakeSource()
        val seed = makeTrack("sc:1", "Seed")
        input.recent = listOf(seed)
        val familiar = candidates((0..11).map { "Known $it" })
        input.known = familiar.mapTo(hashSetOf()) { it.artistKey }
        source.similarByRef[seed.ref] = familiar
        val mix = wave(source, input)
        assertEquals(10, mix.start(null).size)
        assertTrue(mix.shortage)
        source.similarByRef[seed.ref] = candidates((0..11).map { "New $it" }, prefix = "sc:fresh")
        assertEquals(10, mix.more().size)
        assertFalse(mix.shortage)
    }

    @Test
    fun startsFromLikesWithoutDislikes() = runBlocking {
        val source = FakeSource()
        val inputs = FakeInputs()
        inputs.liked = listOf(makeTrack("sc:liked", "Fav"))
        val similar = (0 until 30).map { makeTrack("sc:s$it", "Artist${it % 15}", plays = 10_000) }
        source.similarByRef["sc:liked"] = similar
        inputs.disliked = setOf("sc:s0")
        val wave = wave(source, inputs)

        val first = wave.start(null)
        assertEquals(WaveMath.PORTION, first.size)
        assertFalse("дизлайк не попадает", first.any { it.ref == "sc:s0" })
        assertEquals(first.size, first.map { it.ref }.toSet().size)
        val more = wave.more()
        assertTrue("следующая порция без выданного", more.map { it.ref }.toSet().intersect(first.map { it.ref }.toSet()).isEmpty())
    }

    /** Приёмник суточной сводки: что волна в него записала (RELEASE_1.0 §Д). */
    private class FakeSink : com.folzy.sonar.core.telemetry.TelemetrySink {
        val served = ArrayList<Pair<String, Int>>()
        val ended = ArrayList<com.folzy.sonar.core.telemetry.DailySummary.TrackInput>()

        override fun mixServed(mode: String, n: Int) {
            served.add(mode to n)
        }

        override fun mixEnded(input: com.folzy.sonar.core.telemetry.DailySummary.TrackInput) {
            ended.add(input)
        }

        override fun blendDone(done: com.folzy.sonar.core.blend.BlendDone) = Unit

        override fun blendFallback(stat: com.folzy.sonar.core.telemetry.TransitionStat) = Unit

        override fun blendRated(done: com.folzy.sonar.core.blend.BlendDone, score: Int) = Unit
    }

    @Test
    fun waveReportsServedEndedAndUnservedToTelemetry() = runBlocking {
        val source = FakeSource()
        val inputs = FakeInputs()
        inputs.liked = listOf(makeTrack("sc:liked", "Fav"))
        source.similarByRef["sc:liked"] = (0 until 30).map { makeTrack("sc:s$it", "Artist${it % 15}", plays = 10_000) }
        val sink = FakeSink()
        val wave = MyWave(source, inputs, random = zero, now = { 0L }, telemetry = sink)

        val first = wave.start(null, WaveMode.Calm)
        assertEquals("порция выдана в режиме Mix", listOf("calm" to first.size), sink.served)
        wave.unserve(first.take(2))
        assertEquals("выдача отменена — минус", "calm" to -2, sink.served.last())
        wave.unserve(emptyList())
        assertEquals("пустой список — ничего не пишем", 2, sink.served.size)

        wave.ended(makeTrack("sc:x1", "X"), -1.0, true, listenedMs = 10_000)
        val input = sink.ended.single()
        assertEquals("calm", input.mode)
        assertEquals("sc:x1", input.ref)
        assertEquals(10_000, input.listenedMs)
        assertEquals(200_000, input.durationMs)
        assertTrue(input.skipped)
        assertNull("анализа в кэше нет — темп неизвестен", input.bpm)
    }

    @Test
    fun waveByTrackReportsSeedModeAndAnalysisOfEndedTrack() = runBlocking {
        val source = FakeSource()
        val seed = makeTrack("ym:seed", "Seed")
        source.similarByRef["ym:seed"] = (0 until 12).map { makeTrack("ym:s$it", "A$it") }
        val sink = FakeSink()
        val bpmOf = { ref: String -> if (ref == "ym:seed") 128.0 else null }
        val wave = MyWave(
            source, FakeInputs(), random = zero, now = { 0L }, telemetry = sink,
            analysis = { ref -> bpmOf(ref)?.let { com.folzy.sonar.core.blend.BlendFixtures.an(ref, -10.0, it).copy(key = 21) } },
        )

        val list = wave.start(seed)
        assertEquals("«волна по треку» — свой режим seed", setOf("seed"), sink.served.map { it.first }.toSet())
        assertEquals("сид и порция — вместе", list.size, sink.served.sumOf { it.second })
        wave.ended(seed, 1.0, false, listenedMs = 190_000)
        assertEquals(128.0, sink.ended.single().bpm)
        assertEquals(21, sink.ended.single().key)
    }

    @Test
    fun waveByTrackPlaysSeedFirst() = runBlocking {
        val source = FakeSource()
        val seed = makeTrack("ym:seed", "Seed")
        source.similarByRef["ym:seed"] = (0 until 12).map { makeTrack("ym:s$it", "A$it") }
        val wave = wave(source, FakeInputs())

        val list = wave.start(seed)
        assertEquals("ym:seed", list.first().ref)
        assertEquals(1, list.count { it.ref == "ym:seed" })
        assertTrue(list.size > 5)
        assertTrue("сид выдан — повторно не попадёт", "ym:seed" in wave.session.served)
    }

    @Test
    fun nothingToStartFromIsAnError() = runBlocking {
        val wave = wave(FakeSource(), FakeInputs())
        try {
            wave.start(null)
            fail("без Любимых и истории волне не от чего оттолкнуться")
        } catch (e: WaveError) {
            assertTrue(e.ru.contains("не от чего"))
        }
    }

    @Test
    fun networkFailureIsAnError() = runBlocking {
        val source = FakeSource()
        val inputs = FakeInputs()
        inputs.liked = listOf(makeTrack("sc:1", "A"))
        source.failAll = true
        val wave = wave(source, inputs)
        try {
            wave.start(null)
            fail("сеть не ответила")
        } catch (e: WaveError) {
            assertEquals("Не удалось проверить все источники Sonar Mix. Попробуй ещё раз", e.ru)
        }
    }

    @Test
    fun endedForwardsSessionAndRebuildFlag() = runBlocking {
        val source = FakeSource()
        val inputs = FakeInputs()
        inputs.liked = listOf(makeTrack("sc:liked", "Fav"))
        source.similarByRef["sc:liked"] = (0 until 30).map { makeTrack("sc:s$it", "Artist${it % 15}", plays = 10_000) }
        var nowMs = 1_000_000L
        val wave = wave(source, inputs) { nowMs }
        wave.start(null)

        assertFalse(wave.ended(makeTrack("sc:x1", "X"), -1.0, true, listenedMs = 5_000))
        assertTrue("две ранние подряд — пересборка", wave.ended(makeTrack("sc:x2", "Y"), -1.0, true, listenedMs = 5_000))
        assertTrue("x" in wave.session.skippedArtists)
        nowMs += 10
        wave.ended(makeTrack("sc:g", "Good"), 1.0, false, listenedMs = 190_000)
        assertEquals(listOf("sc:g"), wave.session.good.map { it.ref })
    }

    @Test
    fun unserveReturnsTracksToPool() = runBlocking {
        val source = FakeSource()
        val inputs = FakeInputs()
        inputs.liked = listOf(makeTrack("sc:liked", "Fav"))
        source.similarByRef["sc:liked"] = (0 until 30).map { makeTrack("sc:s$it", "Artist${it % 15}", plays = 10_000) }
        val wave = wave(source, inputs)
        val first = wave.start(null)
        assertEquals(first.size, wave.session.served.size)

        wave.unserve(first)
        assertTrue(wave.session.served.isEmpty())
        assertTrue(wave.session.servedArtists.isEmpty())
    }

    @Test
    fun restartReplacesSession() = runBlocking {
        val source = FakeSource()
        val inputs = FakeInputs()
        inputs.liked = listOf(makeTrack("sc:liked", "Fav"))
        source.similarByRef["sc:liked"] = (0 until 30).map { makeTrack("sc:s$it", "Artist${it % 15}", plays = 10_000) }
        val wave = wave(source, inputs)
        wave.start(null, WaveMode.Own)
        wave.start(null, WaveMode.Fun)
        assertEquals(WaveMode.Fun, wave.session.mode)
    }

    @Test
    fun freshModeUsesNewReleasesAndCachesThem() = runBlocking {
        val source = FakeSource()
        val inputs = FakeInputs()
        inputs.liked = listOf(makeTrack("sc:liked", "Fav"))
        val nowMs = WaveMath.dayNumber("2026-11-30")!! * 86_400_000L
        source.fresh = (0 until 12).map { DatedTrack(makeTrack("sc:f$it", "New$it"), "2026-11-29") }
        val wave = wave(source, inputs) { nowMs }

        val first = wave.start(null, WaveMode.Fresh)
        assertTrue("новинок хватает — только они", first.all { it.ref.startsWith("sc:f") })
        assertFalse("добора не было — плашки нет", wave.takeFreshNote())
        wave.more()
        assertEquals("кэш новинок держится полчаса", 1, source.freshCalls)
    }
}

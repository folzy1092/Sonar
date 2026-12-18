package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.history.Taste
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// Порт `ios/SonarTests/WaveTests.swift` (математика): сиды, порция, режимы, «Свежее».
class WaveMathTest {
    private fun pick(
        cands: List<com.folzy.sonar.core.model.Track>,
        taste: Taste = Taste(),
        origin: WaveOrigin = WaveOrigin(),
        session: WaveSession = WaveSession(),
        filter: WaveFilter = WaveFilter(),
        n: Int = WaveMath.PORTION,
        relaxed: Boolean = false,
    ) = WaveMath.pick(cands, taste, origin, session, filter, n, relaxed, zero)

    // Сиды

    @Test
    fun seedsByTrackKeepStyleAndLearn() {
        val seed = makeTrack("sc:seed", "S")
        val good = listOf(makeTrack("sc:g1", "A"), makeTrack("sc:g2", "B"), makeTrack("sc:g3", "C"))
        assertEquals(listOf("sc:seed", "sc:g3", "sc:g2"), WaveMath.seeds(seed, good, listOf("sc:l"), emptyList(), emptyList(), random = zero))
    }

    @Test
    fun seedsAtStartFromLikesFinishedThenRecent() {
        val likes = (0 until 20).map { "sc:l$it" }
        val seeds = WaveMath.seeds(null, emptyList(), likes, listOf("sc:f"), emptyList(), random = zero)
        assertEquals(6, seeds.size, "5 свежих + 1 старый лайк")
        assertTrue("sc:l15" in seeds, "старый лайк для разведки")
        assertEquals(seeds.size, seeds.toSet().size)
        assertEquals(
            listOf("sc:r1", "sc:r2"),
            WaveMath.seeds(null, emptyList(), emptyList(), emptyList(), listOf("sc:r1", "sc:r2"), random = zero).sorted(),
        )
        assertTrue(WaveMath.seeds(null, emptyList(), emptyList(), emptyList(), emptyList(), random = zero).isEmpty())
    }

    @Test
    fun seedsDuringSessionStartFromWhatWorked() {
        val good = listOf(makeTrack("sc:g1", "A"), makeTrack("sc:g2", "B"))
        val seeds = WaveMath.seeds(null, good, listOf("sc:l1", "sc:l2", "sc:l3"), emptyList(), emptyList(), random = zero)
        assertEquals(listOf("sc:g2", "sc:g1"), seeds.take(2))
        assertEquals(4, seeds.size)
    }

    @Test
    fun moodModeTakesMoreSeeds() {
        val likes = (0 until 12).map { "sc:l$it" }
        val seeds = WaveMath.seeds(null, emptyList(), likes, emptyList(), emptyList(), WaveMode.Calm, zero)
        assertEquals(8, seeds.size)
    }

    // Порция

    @Test
    fun pickRespectsFiltersAndVariety() {
        val artists = listOf("A", "A", "A", "B", "B", "C", "D", "E", "F", "G", "H", "I", "J", "K")
        val cands = candidates(artists) + listOf(
            makeTrack("sc:banned", "Z", plays = 5000),
            makeTrack("sc:gone", "Y", plays = 5000, available = false),
            makeTrack("sc:paused", "P", plays = 5000),
        )
        val out = pick(cands, filter = WaveFilter(banned = setOf("sc:banned"), pausedArtists = setOf("p")))
        assertEquals(10, out.size)
        assertFalse(out.any { it.ref in setOf("sc:banned", "sc:gone", "sc:paused") })
        assertTrue(out.count { it.artistKey == "a" } <= 2, "≤ 2 трека артиста в порции")
        for ((x, y) in out.zipWithNext()) assertNotEquals(x.artistKey, y.artistKey, "не два подряд")
    }

    @Test
    fun styleFiltersForgottenAndKeepsNovelty() {
        val style = WaveStyle.Policy("en", "rap")
        val wrong = makeTrack("sc:wrong", "Other").copy(tags = "rap vocals:ru")
        val banned = makeTrack("sc:banned", "Blocked").copy(tags = "rap vocals:en")
        val candidates = (0 until 20).map { makeTrack("sc:$it", "Artist $it").copy(tags = "rap vocals:en") } + listOf(wrong, banned)
        val evidence = candidates.mapNotNull { track ->
            style.rank(track.ref, track.tags.orEmpty(), WaveStyle.Language.Unknown)?.let { track.ref to it }
        }.toMap()
        val filter = WaveFilter(banned = setOf(banned.ref), discovery = "high", forgotten = setOf(wrong.ref, banned.ref), evidence = evidence)
        val taste = Taste(likedArtists = (0 until 10).mapTo(HashSet()) { "artist $it" })
        val out = pick(candidates, taste = taste, filter = filter)
        assertEquals(10, out.size)
        assertEquals(7, out.count { !taste.isKnown(it) })
        assertFalse(out.any { it.ref == wrong.ref || it.ref == banned.ref })
        assertTrue(WaveMath.pickLiked(listOf(wrong, banned), taste, WaveSession(), filter, emptySet(), 3, zero).isEmpty())
    }

    @Test
    fun pickSkipsRecentUnlessRelaxed() {
        val cands = candidates(listOf("A", "B"))
        val filter = WaveFilter(recent = setOf("sc:c0"))
        assertEquals(listOf("sc:c1"), pick(cands, filter = filter).map { it.ref })
        assertEquals(2, pick(cands, filter = filter, relaxed = true).size)
    }

    @Test
    fun neverArtistIsNeverPicked() {
        val cands = candidates(listOf("A", "B", "C"))
        val out = pick(cands, filter = WaveFilter(neverArtists = setOf("b")))
        assertEquals(listOf("a", "c"), out.map { it.artistKey })
    }

    @Test
    fun sessionArtistCapAndUnknownLimit() {
        var session = WaveSession()
        for (i in 0 until 4) session = session.serve(makeTrack("sc:s$i", "A"))
        val out = pick(candidates(listOf("A", "B")), session = session)
        assertEquals(listOf("b"), out.map { it.artistKey }, "четыре за сессию — хватит")

        val taste = Taste(likedArtists = setOf("known"))
        val mixed = candidates(listOf("U1", "U2", "U3", "U4", "Known", "U5"))
        val limited = pick(mixed, taste = taste, filter = WaveFilter(maxUnknown = 2))
        assertEquals(2, limited.count { !taste.isKnown(it) })
        assertTrue(limited.any { it.artistKey == "known" })
        // знакомого мало — запасной проход снимает лимит
        val open = WaveMath.portion(mixed, taste, WaveOrigin(), WaveSession(), WaveFilter(maxUnknown = 2), noise = zero)
        assertEquals(6, open.size)
    }

    @Test
    fun unknownSoundCloudWithFewPlaysDropped() {
        val cands = listOf(makeTrack("sc:few", "U", plays = 50), makeTrack("sc:many", "V", plays = 50_000), makeTrack("ym:1", "W"))
        val out = pick(cands, filter = WaveFilter(minPlaysUnknown = 1000))
        assertEquals(setOf("sc:many", "ym:1"), out.map { it.ref }.toSet())
    }

    @Test
    fun scorePrefersLikedArtistAndPenalizesSkips() {
        val taste = Taste(likedArtists = setOf("fav"), trackSkips = mapOf("sc:bad" to 2.0))
        val session = WaveSession()
        val fav = makeTrack("sc:1", "Fav")
        val other = makeTrack("sc:2", "Other")
        val bad = makeTrack("sc:bad", "Other2")
        val none = WaveOrigin()
        assertTrue(WaveMath.score(fav, taste, none, session) > WaveMath.score(other, taste, none, session))
        assertTrue(WaveMath.score(bad, taste, none, session) < WaveMath.score(other, taste, none, session))
        val voted = WaveOrigin().add("s1", listOf(other), false).add("s2", listOf(other), false)
        assertTrue(WaveMath.score(other, taste, voted, session) > WaveMath.score(other, taste, none, session), "голоса сидов")
    }

    @Test
    fun artistPrefsMoveScoreByWeight() {
        val more = Taste(artistPref = mapOf("a" to 1.0))
        val less = Taste(artistPref = mapOf("a" to -1.0))
        val track = makeTrack("sc:1", "A")
        val diff = WaveMath.score(track, more, WaveOrigin(), WaveSession()) - WaveMath.score(track, less, WaveOrigin(), WaveSession())
        assertEquals(4.0, diff, 1e-9, "«Чаще» против «Реже» — 2 × вес 2")
    }

    @Test
    fun seedCapIsSoft() {
        val fromOne = candidates(listOf("A", "B", "C", "D", "E", "F"))
        val origin = WaveOrigin().add("s1", fromOne, false)
        val out = pick(fromOne, origin = origin, n = 6)
        assertEquals(6, out.size, "один сид — второй проход добирает без лимита")
    }

    @Test
    fun insertLikedAtSlots() {
        val portion = candidates(listOf("A", "B", "C", "D", "E", "F", "G", "H", "I", "J"))
        val liked = listOf(makeTrack("sc:l1", "L1"), makeTrack("sc:l2", "L2"), makeTrack("sc:l3", "L3"))
        val out = WaveMath.insertLiked(portion, liked)
        assertEquals(10, out.size)
        assertEquals("sc:l1", out[2].ref)
        assertEquals("sc:l2", out[5].ref)
        assertEquals("sc:l3", out[8].ref)
        // тот же артист рядом — место сдвигается
        val same = WaveMath.insertLiked(portion, listOf(makeTrack("sc:l", "C")))
        assertNotEquals("sc:l", same[2].ref)
        assertTrue(same.any { it.ref == "sc:l" })
    }

    @Test
    fun pickLikedForgottenOnly() {
        val liked = listOf(makeTrack("sc:1", "A"), makeTrack("sc:2", "A"), makeTrack("sc:3", "B"), makeTrack("sc:4", "C"))
        val out = WaveMath.pickLiked(liked, Taste(), WaveSession(), WaveFilter(banned = setOf("sc:4")), setOf("sc:3"), 3, zero)
        assertEquals(listOf("a"), out.map { it.artistKey }, "слушанный за месяц, 👎 и второй трек артиста — мимо")
    }

    @Test
    fun favoriteArtistRefs() {
        val liked = listOf(
            makeTrack("sc:1", "A", artistRef = "sca:1"), makeTrack("sc:2", "A", artistRef = "sca:1"),
            makeTrack("sc:3", "Z", artistRef = "sca:0"),
        )
        val recent = listOf(makeTrack("ym:1", "B", artistRef = "yma:2"))
        assertEquals(listOf("sca:1", "yma:2"), WaveMath.favoriteArtistRefs(liked, recent, 5))
    }

    // Режимы

    @Test
    fun legacyDiscoverModeReadsAsOwn() {
        assertEquals(WaveMode.Own, WaveMode.stored("new"), "«Незнакомое» убрано — сохранённое значение читается как «Обычное»")
        assertEquals(WaveMode.Night, WaveMode.stored("night"))
        assertEquals(WaveMode.Own, WaveMode.stored(""))
        assertEquals(WaveMode.Own, WaveMode.stored(null))
    }

    @Test
    fun modesListLikeWindows() {
        assertEquals(
            listOf("own", "fun", "calm", "sad", "hard", "night", "sleep", "popular", "focus", "fresh"),
            WaveMode.entries.map { it.raw },
        )
        assertEquals(
            listOf("Обычное", "Весёлое", "Спокойное", "Грустное", "Жёсткое", "Ночное", "Сон", "Популярное", "Концентрация", "Новые релизы"),
            WaveMode.entries.map { it.label },
        )
        assertEquals("настроение::Обычное", WaveMode.Own.titleKey)
        assertEquals("фонк, рэйдж, рок", WaveMode.Hard.subtitleKey)
        assertEquals(WaveMode.Fresh, WaveMode.Focus.next)
        assertEquals(WaveMode.Own, WaveMode.Fresh.next)
    }

    @Test
    fun nineMoodsHaveOwnDictionaries() {
        assertFalse(WaveMode.Own.isMood)
        assertFalse(WaveMode.Fresh.isMood, "«Свежее» — отбор по дате, а не словарь")
        assertEquals(0, WaveMath.likedShare(WaveMode.Fresh, false), "забытые лайки — не свежее")
        assertNull(WaveMath.familiarity(WaveMode.Fresh, false).maxUnknown)
        for (mode in WaveMode.entries.filter { it != WaveMode.Own && it != WaveMode.Fresh }) {
            assertTrue(mode.isMood, mode.raw)
            assertTrue(WaveMath.moods.any { it.first == mode }, "${mode.raw} — свой словарь")
            assertTrue(WaveWeights.of(mode).mood > 0, mode.raw)
        }
        assertEquals(listOf(WaveMode.Sleep, WaveMode.Focus), WaveMode.entries.filter { it.isFunctional })
    }

    @Test
    fun moodFit() {
        val phonk = makeTrack("sc:1", "A", tags = "phonk drift")
        val lofi = makeTrack("sc:2", "A", tags = "lofi chill")
        val plain = makeTrack("sc:3", "A", title = "Untitled")
        val sadTitle = makeTrack("sc:4", "A", title = "грустная песня (slowed + reverb)")
        assertTrue(WaveMath.moodFit(WaveMode.Hard, phonk) > 0)
        assertEquals(1.9, WaveMath.moodFit(WaveMode.Hard, phonk), 1e-9, "два совпадения: 1.6 + 0.3")
        assertTrue(WaveMath.moodFit(WaveMode.Hard, lofi) < 0, "похож на другое настроение")
        assertTrue(WaveMath.moodFit(WaveMode.Calm, lofi) > 0)
        assertEquals(0.0, WaveMath.moodFit(WaveMode.Sad, plain), "ничего не известно")
        assertTrue(WaveMath.moodFit(WaveMode.Sad, sadTitle) > 0, "по названию тоже")
        assertTrue(WaveMath.moodFit(WaveMode.Fun, sadTitle) < 0)
        assertEquals(0.0, WaveMath.moodFit(WaveMode.Own, phonk), "«Обычное» — без настроения")
    }

    @Test
    fun ownMoodTagsBeatGenre() {
        val phonk = makeTrack("sc:1", "A", tags = "phonk")
        val own = mapOf("sc:1" to listOf("sleep"))
        assertEquals(TrackMoods.OWN_FIT, WaveMath.moodScore(WaveMode.Sleep, phonk, own))
        assertEquals(TrackMoods.OWN_MISS, WaveMath.moodScore(WaveMode.Hard, phonk, own), "свой тег про другое — не подходит")
        assertEquals(WaveMath.moodFit(WaveMode.Hard, phonk), WaveMath.moodScore(WaveMode.Hard, phonk, emptyMap()))
        assertEquals(0.0, WaveMath.moodScore(WaveMode.Own, phonk, own))
    }

    @Test
    fun ownMoodRefsSkipRecentAndAreSorted() {
        val own = mapOf("sc:b" to listOf("run"), "sc:a" to listOf("run", "sad"), "sc:c" to listOf("sad"), "sc:r" to listOf("run"))
        assertEquals(listOf("sc:a", "sc:b"), WaveMath.ownMoodRefs(own, WaveMode.Hard, setOf("sc:r")))
        assertTrue(WaveMath.ownMoodRefs(own, WaveMode.Own, emptySet()).isEmpty())
    }

    @Test
    fun moodModePrefersFittingTracks() {
        val session = WaveSession(mode = WaveMode.Calm)
        val calm = makeTrack("sc:1", "A", tags = "ambient piano")
        val hard = makeTrack("sc:2", "A", tags = "phonk")
        assertTrue(WaveMath.score(calm, Taste(), WaveOrigin(), session) > WaveMath.score(hard, Taste(), WaveOrigin(), session))
        // подходящих хватает — неподходящие мимо совсем
        val cands = listOf(makeTrack("sc:loud", "Loud", plays = 5000, tags = "metal")) +
            (0 until 30).map { makeTrack("sc:c$it", "Artist$it", plays = 5000, tags = "chill") }
        val out = pick(cands, session = session)
        assertFalse(out.any { it.ref == "sc:loud" })
    }

    @Test
    fun newMoodsHaveOwnProfiles() {
        fun fit(mode: WaveMode, tags: String) = WaveMath.moodFit(mode, makeTrack("sc:x", "A", tags = tags))
        assertTrue(fit(WaveMode.Night, "synthwave midnight") > 1)
        assertTrue(fit(WaveMode.Sleep, "sleep ambient drone") > 1)
        assertTrue(fit(WaveMode.Focus, "study instrumental chillhop") > 1)
        assertTrue(fit(WaveMode.Popular, "viral tiktok hits") > 1)
        assertTrue(fit(WaveMode.Sleep, "phonk drift") < 0)
        assertTrue(fit(WaveMode.Focus, "phonk drift") < 0)
        assertTrue(fit(WaveMode.Focus, "lofi study beats to relax") > fit(WaveMode.Sleep, "lofi study beats to relax"))
    }

    @Test
    fun popularPrefersManyPlays() {
        assertEquals(0.0, WaveMath.popularity(makeTrack("ym:1", "A")), "нет числа — не штраф")
        val big = makeTrack("sc:1", "Big", plays = 10_000_000)
        val small = makeTrack("sc:2", "Small", plays = 60_000)
        assertEquals(1.0, WaveMath.popularity(big), 1e-9)
        assertTrue(WaveMath.popularity(small) < 0.5)
        val out = pick(listOf(small, big), session = WaveSession(mode = WaveMode.Popular))
        assertEquals("sc:1", out.first().ref)
        assertEquals(0.0, WaveWeights.of(WaveMode.Own).popularity, "популярность весит только в «Популярном»")
    }

    @Test
    fun sleepKeepsOnlyFittingWhenEnough() {
        val cands = listOf(makeTrack("sc:plain", "Plain", plays = 5000)) +
            (0 until 25).map { makeTrack("sc:c$it", "Artist$it", plays = 5000, tags = "sleep ambient") }
        val out = pick(cands, session = WaveSession(mode = WaveMode.Sleep))
        assertTrue(out.isNotEmpty())
        assertFalse(out.any { it.ref == "sc:plain" }, "трек без признаков сна не попадает, когда подходящих хватает")
    }

    @Test
    fun familiarityAndLikedShareByMode() {
        assertEquals(3, WaveMath.familiarity(WaveMode.Own, false).maxUnknown)
        assertEquals(4, WaveMath.familiarity(WaveMode.Sad, false).maxUnknown)
        assertEquals(6, WaveMath.familiarity(WaveMode.Popular, false).maxUnknown)
        assertEquals(50_000, WaveMath.familiarity(WaveMode.Popular, false).minPlays)
        assertEquals(5, WaveMath.familiarity(WaveMode.Own, true).maxUnknown)
        assertEquals(3, WaveMath.likedShare(WaveMode.Own, false))
        assertEquals(2, WaveMath.likedShare(WaveMode.Fun, false))
        assertEquals(2, WaveMath.likedShare(WaveMode.Night, false))
        assertEquals(0, WaveMath.likedShare(WaveMode.Own, true))
        assertEquals(25, WaveMath.similarLimit(WaveMode.Own))
        assertEquals(35, WaveMath.similarLimit(WaveMode.Calm))
    }

    // «Свежее» — порт тестов `wave.rs`

    @Test
    fun dayNumberMatchesCivilCalendar() {
        assertEquals(0, WaveMath.dayNumber("1970-01-01"))
        assertEquals(20_772, WaveMath.dayNumber("2026-11-15"))
        assertEquals(29, WaveMath.dayNumber("2024-03-01T10:00:00Z")!! - WaveMath.dayNumber("2024-02-01")!!)
        assertNull(WaveMath.dayNumber("2026-13-01"))
        assertNull(WaveMath.dayNumber("2026/11/15"))
        assertNull(WaveMath.dayNumber("2026"))
        assertEquals(20_772, WaveMath.today(20_772L * 86_400_000 + 5000))
        assertEquals(-1, WaveMath.today(-1), "до 1970 — вниз, не к нулю")
    }

    @Test
    fun freshOnlyDatedRecentAndUnplayed() {
        val now = WaveMath.dayNumber("2026-11-30")!!
        val filter = WaveFilter(banned = setOf("sc:banned"), neverArtists = setOf("nobody"))
        fun d(ref: String, artist: String, date: String?) = DatedTrack(makeTrack(ref, artist), date)
        val cands = listOf(
            d("sc:new", "A", "2026-11-20"),
            d("sc:edge", "B", "2026-10-31"),
            d("sc:old", "C", "2026-10-30"),
            d("sc:nodate", "D", null),
            d("sc:played", "E", "2026-11-29"),
            d("sc:banned", "F", "2026-11-29"),
            d("sc:never", "Nobody", "2026-11-29"),
            d("sc:tomorrow", "G", "2026-12-01"),
            d("sc:future", "H", "2026-12-05"),
            d("sc:new", "A", "2026-11-20"),
            d("sc:bad", "I", "вчера"),
        )
        val out = WaveMath.freshPool(cands, now, setOf("sc:played"), filter)
        assertEquals(listOf("sc:new", "sc:edge", "sc:tomorrow"), out.map { it.ref })
    }

    @Test
    fun freshSkipsUnavailable() {
        val gone = makeTrack("sc:gone", "A", available = false)
        val out = WaveMath.freshPool(listOf(DatedTrack(gone, "2026-11-29")), WaveMath.dayNumber("2026-11-30")!!, emptySet(), WaveFilter())
        assertTrue(out.isEmpty())
    }
}

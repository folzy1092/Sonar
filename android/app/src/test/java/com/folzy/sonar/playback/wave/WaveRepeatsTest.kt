package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.history.Taste
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import java.io.File
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Повторы исполнителей волны (docs/WAVE_ARTIST_REPEATS.md): общий набор примеров `docs/fixtures/wave-repeats.tsv` (тот же
 * читают ПК и iPhone) и настоящий отбор `WaveMath.pick` — жалоба «один артист в 7 из 10», 40 выдач со всеми окнами по 10,
 * стык порций, источники, «Чаще» и любимые, узкий пул, повторный старт, волна по треку.
 */
class WaveRepeatsTest {
    private fun keysOf(spec: String): WaveRepeats.Keys {
        if (spec == "-") return WaveRepeats.Keys.NONE
        val parts = spec.split("|")
        return WaveRepeats.Keys(parts.filter { !it.startsWith("~") }, parts.filter { it.startsWith("~") }.map { it.drop(1) })
    }

    private fun rows(kind: String): List<List<String>> =
        File("../../docs/fixtures/wave-repeats.tsv").readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { it.split("\t") }
            .filter { it[0] == kind }

    @Test
    fun fixtureKeys() {
        val rows = rows("keys")
        assertTrue(rows.size >= 20)
        for (r in rows) {
            val artists = if (r[3] == "-") emptyList() else r[3].split("|")
            val got = WaveRepeats.keys(r[1], r[2], artists, r[4]).flat().toSet()
            assertEquals(r[5].split("|").toSet(), got, r.joinToString(" "))
        }
    }

    @Test
    fun fixtureOrder() {
        val rows = rows("order")
        assertTrue(rows.size >= 7)
        for (r in rows) {
            val history = if (r[2] == "-") emptyList() else r[2].split(";").map(::keysOf)
            val exempt = if (r[3] == "-") emptySet() else r[3].split("|").toSet()
            val cands = r[4].split(";").map(::keysOf)
            val rules = WaveRepeats.Repeats(history, exempt)
            val out = rules.arrange(cands, r[5].toInt())
            assertEquals(r[6].split(",").map(String::toInt), out, r[1])
            val rest = cands.indices.filter { it !in out }.map(cands::get)
            val stats = rules.audit(out.map(cands::get), rest)
            assertEquals(r[7].toInt(), stats.relaxedGap, r[1])
            assertEquals(r[8].toInt(), stats.relaxedCap, r[1])
            assertEquals(0, stats.blocked, r[1])
        }
    }

    @Test
    fun levelsGapThenCap() {
        val x = keysOf("x")
        val a = keysOf("a")
        val rules = WaveRepeats.Repeats(listOf(x, a))
        assertEquals(WaveRepeats.Cost(1, 2), rules.cost(emptyList(), x), "между x один трек — нарушен только интервал")
        assertEquals(WaveRepeats.Cost(0, 0), rules.cost(listOf(keysOf("b"), keysOf("c")), x), "три других — можно")
        assertEquals(2, rules.cost(listOf(keysOf("b"), keysOf("c"), x, keysOf("d"), keysOf("e"), keysOf("f")), x).level)
        assertEquals(WaveRepeats.Cost(), WaveRepeats.Repeats(listOf(x), on = false).cost(emptyList(), x))
        assertEquals(9, WaveRepeats.Repeats(List(30) { a }).history.size, "хватает хвоста окна")
    }

    // Настоящий отбор

    private fun tr(ref: String, artist: String, artists: List<String>, title: String) = Track(
        ref = ref, title = title, artist = artist, artists = artists.map { ArtistRef("a:$it", it, null) }, durationMs = 180_000,
    )

    /** Семь появлений OBLADAET у разных основных исполнителей и загрузчиков — все формы из жалобы. */
    private fun xForms(tag: String) = listOf(
        tr("ym:${tag}1", "OBLADAET", listOf("OBLADAET"), "Трек 1"),
        tr("ym:${tag}2", "Другой", listOf("Другой", "OBLADAET"), "Трек 2"),
        tr("sc:${tag}3", "Русская Рэп-Сцена", emptyList(), "OBLADAET - Трек 3"),
        tr("sc:${tag}4", "KILL ME, OBLADAET", emptyList(), "Трек 4"),
        tr("sc:${tag}5", "Другой2 feat. OBLADAET", emptyList(), "Трек 5"),
        tr("ym:${tag}6", "Y", listOf("Y"), "Трек 6 (feat. OBLADAET)"),
        tr("yt:${tag}7", "Rap Channel", emptyList(), "OBLADAET - Трек 7"),
    )

    private fun others(prefix: String, n: Int) = (0 until n).map { tr("ym:$prefix$it", "$prefix artist $it", emptyList(), "Song $it") }

    /** Первые [top] — с четырьмя голосами (выше в рейтинге). Сид у каждого свой — лимит «4 от сида» не вмешивается. */
    private fun originFor(tracks: List<Track>, top: Int): WaveOrigin {
        var o = WaveOrigin()
        tracks.forEachIndexed { i, t -> repeat(if (i < top) 4 else 1) { o = o.add("s$i", listOf(t), false) } }
        return o
    }

    private fun isX(t: Track) = "obladaet" in WaveRepeats.keys(t).all

    private fun xPerWindow(seq: List<Track>) =
        seq.indices.maxOfOrNull { s -> seq.subList(s, minOf(s + WaveRepeats.WINDOW, seq.size)).count(::isX) } ?: 0

    private data class Run(val seq: List<Track>, val stats: WaveRepeats.Stats)

    /** [portions] порций подряд, как MyWave: выданное — в `exclude` и в сессию (история через стык порций). */
    private fun simulate(
        pool: List<Track>,
        origin: WaveOrigin,
        filter: WaveFilter,
        portions: Int,
        on: Boolean = true,
        taste: Taste = Taste(),
        seed: Track? = null,
        mode: WaveMode = WaveMode.Own,
    ): Run {
        var session = WaveSession(seed = seed, mode = mode)
        val seq = mutableListOf<Track>()
        var stats = WaveRepeats.Stats()
        repeat(portions) {
            val rules = if (on) session.repeats() else WaveRepeats.Repeats(on = false)
            var s = WaveRepeats.Stats()
            val f = filter.copy(exclude = session.served)
            val out = WaveMath.pick(pool, taste, origin, session, f, noise = zero, onStats = { s = it }, rules = rules)
            if (out.isEmpty()) return@repeat
            stats = WaveRepeats.Stats(
                stats.relaxedGap + s.relaxedGap, stats.relaxedCap + s.relaxedCap, stats.short + s.short, stats.blocked + s.blocked,
            )
            for (t in out) session = session.serve(t)
            seq += out
        }
        return Run(seq, stats)
    }

    private val filters = listOf("по рейтингу" to WaveFilter(), "«Новое» средне" to WaveFilter(discovery = "medium"))

    @Test
    fun sevenOfTenReproducedBeforeAndTwoAfter() {
        val pool = xForms("x") + others("a", 3) + others("alt", 20)
        val origin = originFor(pool, 10)
        for ((name, filter) in filters) {
            val before = simulate(pool, origin, filter, 1, on = false)
            assertEquals(10, before.seq.size, name)
            assertTrue(before.seq.count(::isX) >= 7, "$name: до правки один артист в 7 из 10")
            val after = simulate(pool, origin, filter, 1)
            assertEquals(10, after.seq.size, name)
            assertTrue(xPerWindow(after.seq) <= 2, "$name: после — не больше двух на окно")
            assertEquals(WaveRepeats.Stats(), after.stats, "$name: альтернатив хватает — без ослаблений")
        }
    }

    @Test
    fun partialProviderCreditsDoNotHideTheGuestInOwnOrPopular() {
        val hits = (1..7).map { n ->
            tr("sp:duet$n", "Main $n ft. Guest", listOf("Main $n"), "Hit $n").copy(plays = 1_000_000)
        }
        val pool = hits + others("other", 30)
        val hitRefs = hits.mapTo(HashSet()) { it.ref } // independent of the key extractor under test
        val origin = originFor(pool, 7)
        for (mode in listOf(WaveMode.Own, WaveMode.Popular)) for ((_, filter) in filters) {
            val seq = simulate(pool, origin, filter, 3, mode = mode)
            assertEquals(30, seq.seq.size)
            val appearances = seq.seq.indices.filter { seq.seq[it].ref in hitRefs }
            assertTrue(appearances.isNotEmpty())
            assertTrue(appearances.zipWithNext().all { (a, b) -> b - a >= 4 })
            assertTrue(seq.seq.windowed(10).all { w -> w.count { it.ref in hitRefs } <= 2 })
            assertEquals(WaveRepeats.Stats(), seq.stats)
        }
    }

    /** Разные источники, второй частый артист Y, ложные совпадения (ремикс, упоминание в названии) и много других. */
    private fun bigPool(): Pair<List<Track>, WaveOrigin> {
        val top = listOf("p", "q", "r").flatMap(::xForms) +
            (0 until 6).map { tr("ym:y$it", "Y", listOf("Y"), "Y song $it") } +
            tr("ym:fp1", "Z1", listOf("Z1"), "Love Is Here (OBLADAET Remix)") +
            tr("sc:fp2", "Z2", emptyList(), "Track about OBLADAET")
        val pool = top + others("o", 60)
        return pool to originFor(pool, top.size)
    }

    @Test
    fun fortyTracksEveryWindowOfTen() {
        val (pool, origin) = bigPool()
        assertFalse(isX(pool.first { it.ref == "ym:fp1" }), "ремикс в скобках — не OBLADAET")
        assertFalse(isX(pool.first { it.ref == "sc:fp2" }), "упоминание в названии — не OBLADAET")
        for ((name, filter) in filters) {
            val run = simulate(pool, origin, filter, 4)
            assertEquals(40, run.seq.size, name)
            val keys = run.seq.map(WaveRepeats::keys)
            assertEquals(0, WaveRepeats.violations(keys, emptySet()), "$name: все окна по 10, все стыки порций")
            assertTrue(xPerWindow(run.seq) <= 2, name)
            assertEquals(WaveRepeats.Stats(), run.stats, name)
            assertEquals(run.seq.size, run.seq.map { it.ref }.toSet().size, "$name: ref не повторяется")
        }
    }

    @Test
    fun likedAndMoreStayInsideLimits() {
        val (pool, origin) = bigPool()
        // «Чаще» OBLADAET и его треки — «забытые любимые»: оценка выше, лимит тот же
        val taste = Taste(artistPref = mapOf("obladaet" to 1.0))
        val forgotten = pool.filter(::isX).mapTo(HashSet()) { it.ref }
        for ((name, base) in filters) {
            val run = simulate(pool, origin, base.copy(forgotten = forgotten), 4, taste = taste)
            assertEquals(40, run.seq.size, name)
            assertEquals(0, WaveRepeats.violations(run.seq.map(WaveRepeats::keys), emptySet()), name)
            assertEquals(2, run.seq.take(10).count(::isX), "$name: «Чаще» работает — два раза в первых десяти")
        }
    }

    @Test
    fun narrowPoolRelaxesGapThenCapAndKeepsLength() {
        // 8 OBLADAET и 4 других — правило выполнить нельзя: порция не короче, ослабления — нехватка альтернатив
        val pool = xForms("n") + tr("ym:n8", "OBLADAET", listOf("OBLADAET"), "Трек 8") + others("w", 4)
        val origin = originFor(pool, 8)
        for ((name, filter) in filters) {
            val before = simulate(pool, origin, filter, 1, on = false)
            val after = simulate(pool, origin, filter, 1)
            assertEquals(before.seq.size, after.seq.size, "$name: длина порции не падает")
            assertTrue(after.stats.relaxedGap + after.stats.relaxedCap > 0, name)
            assertEquals(0, after.stats.blocked, "$name: только нехватка альтернатив")
            assertTrue(after.seq.take(5).zipWithNext().none { (a, b) -> isX(a) && isX(b) }, "$name: пока есть другие — не подряд")
        }
    }

    @Test
    fun restartStartsCleanAndSeedWaveKeepsItsArtist() {
        val (pool, origin) = bigPool()
        val first = simulate(pool, origin, WaveFilter(), 1)
        val again = simulate(pool, origin, WaveFilter(), 1)
        assertEquals(first.seq.map { it.ref }, again.seq.map { it.ref }, "новая сессия — прошлая история не тянется")
        val seed = tr("ym:seed", "OBLADAET", listOf("OBLADAET"), "Сид")
        val wave = simulate(pool, origin, WaveFilter(), 1, seed = seed)
        assertTrue(xPerWindow(wave.seq) > 2, "артист волны по треку — вне правила")
        assertEquals(0, WaveRepeats.violations(wave.seq.map(WaveRepeats::keys), setOf("obladaet")), "к остальным правило применяется")
    }

    @Test
    fun sessionHistoryGroupsByTrackAndReturnsUnplayed() {
        val x = xForms("h")
        var session = WaveSession()
        for (t in x.take(3)) session = session.serve(t)
        session = session.serve(x[0])
        assertEquals(listOf("ym:h1", "ym:h2", "sc:h3"), session.repeatHistory.map { it.first }, "повторная выдача — одна группа")
        session = session.unserve(x[2])
        assertEquals(listOf("ym:h1", "ym:h2"), session.repeatHistory.map { it.first }, "непрозвучавший — вне окна")
        assertEquals(2, session.repeats().cost(emptyList(), WaveRepeats.keys(x[3])).level, "соавтор и фит — тот же исполнитель")
        val seeded = WaveSession(seed = x[0]).serve(x[1])
        assertEquals(0, seeded.repeats().cost(emptyList(), WaveRepeats.keys(x[2])).level, "волна по треку: его артист вне правила")
    }
}

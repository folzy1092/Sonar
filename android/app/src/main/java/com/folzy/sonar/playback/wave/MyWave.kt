package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.history.Taste
import com.folzy.sonar.core.home.RELEASE_ARTIST_LIMIT
import com.folzy.sonar.core.library.ArtistPrefsSplit
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.telemetry.DailySummary
import com.folzy.sonar.core.telemetry.TelemetrySink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

// Android — playback/wave/, менять в обоих местах: порт iOS `Playback/MyWave.swift` (`MyWave`; чистая часть — `WaveMath.kt`,
// модели — `WaveModels.kt`), на ПК — `wave.rs` + `my-wave.svelte.ts`. Волна Sonar Mix: сессия + подбор порций из «похожих»
// SoundCloud и Яндекса от сидов и популярного привычных артистов; три «забытых любимых» на места 2, 5, 8.
// Сводка для обучения (RELEASE_1.0 §Д, `core/telemetry/`): выдача и исходы треков — в [TelemetrySink], как `MyWave.telemetry` iOS.
// Не перенесено с iOS: журнал выдач на сервер (`WaveEventLog`), офлайн-кэш волны.

/** Что волне нужно от сервисов; `SonarWaveSource` — настоящая, в тестах — своя. */
interface WaveSource {
    suspend fun similar(ref: String, limit: Int): List<Track>

    suspend fun artistTop(ref: String, limit: Int): List<Track>

    /** «Свежее»: треки новинок исполнителей с датой выхода. */
    suspend fun freshReleases(artists: List<String>): List<DatedTrack>
}

/** Что волне нужно от медиатеки и истории; `SonarWaveInputs` — настоящая, в тестах — своя. */
interface WaveInputs {
    /** Любимые, новые первыми. */
    fun liked(): List<Track>

    /** 👎. */
    fun disliked(): Set<String>

    /** Свои теги настроения: ref → теги. */
    fun moods(): Map<String, List<String>>

    /** Недавнее, новые первыми. */
    fun recent(): List<Track>

    fun finishedRefs(limit: Int): List<String>

    /** Всё, что хоть раз играло. */
    fun allPlayedRefs(): Set<String>

    fun playedRefs(withinDays: Double): Set<String>

    fun taste(liked: List<Track>): Taste

    /** «Чаще / Реже» и «Никогда» с экрана «Вкус». */
    fun artistPrefs(): ArtistPrefsSplit

    /** ref исполнителей, на которых подписан пользователь. */
    fun followedArtists(): List<String>

    fun starterArtists(): List<Pair<String, String>> = emptyList()

    fun discovery(): String = "medium"

    fun style() = WaveStyle.Policy("any", "any")

    fun optionRevision(): Long = 0L

    fun catalog(): WaveSourceChoice = WaveSourceChoice()

    fun ownerId(): String? = null

    suspend fun waveOriginals(refs: Set<String>): Map<String, List<String>> = emptyMap()
}

/** Волна не смогла подобрать порцию. [ru] — русская строка для `t()`: переводит тот, кто показывает. */
class WaveError(val ru: String) : Exception(ru)

/**
 * Волна на телефоне: сессия + подбор порций. Плеер зовёт [start], [more] и [ended]. Не потокобезопасна: вызывать с главного
 * потока (состояние — одна изменяемая ссылка на неизменяемую [WaveSession]). [start] отменяет подбор прошлой сессии: порция,
 * пришедшая после нового старта, в новую сессию не попадает.
 */
class MyWave(
    private val source: WaveSource,
    private val inputs: WaveInputs,
    private val random: () -> Double = { Math.random() },
    private val now: () -> Long = System::currentTimeMillis,
    /** Обезличенная суточная сводка (`privacy.improve_mix`); null — не пишем (подбор впрок, тесты). */
    private val telemetry: TelemetrySink? = null,
    /** Готовый анализ сведения по ref (темп и тон трека для сводки); null — анализа нет. */
    private val analysis: (String) -> BlendAnalysis? = { null },
) {
    var session = WaveSession()
        private set

    private var generation = 0
    internal var shortage = false
        private set
    internal var feedback = WaveFeedback()
        private set

    internal fun retune(mode: WaveMode) {
        generation++
        shortage = false
        session = session.copy(mode = mode)
    }

    private val styleMemo = WaveStyle.Memo()

    /** «Свежее»: новинки исполнителей держатся полчаса — не обходить всех на каждой порции. */
    private var freshCache: Pair<Long, List<DatedTrack>>? = null

    /** В последней порции «Свежего» есть добор не из новинок — плашку показать один раз за сессию. */
    private var freshShort = false
    private var freshNoted = false

    /**
     * Повторы исполнителей в последней порции: сколько мест пришлось ослабить, из них нехватка альтернатив (`short`) или
     * их не пустили другие правила (`blocked`). Только в памяти — для отладки, никуда не отправляется.
     */
    var repeatStats = WaveRepeats.Stats()
        private set

    /** Режим для суточной сводки: «волна по треку» — своим режимом `seed`, иначе настроение. */
    private val statMode: String get() = if (session.seed != null) "seed" else session.mode.raw

    /** Владелец сейчас (аккаунт): старт, начатый под другим, молча сворачивается (`WaveDriver`). */
    fun ownerId(): String? = inputs.ownerId()

    /** Новая сессия и первая порция. [seed] — «Волна по треку»: он играет первым; [mode] — режим волны. */
    suspend fun start(seed: Track?, mode: WaveMode = WaveMode.Own): List<Track> {
        shortage = false
        feedback = WaveFeedback()
        session = WaveSession(seed = seed, mode = mode)
        generation += 1
        freshNoted = false
        val list = portion().toMutableList()
        if (seed != null) {
            list.removeAll { it.ref == seed.ref }
            list.add(0, seed)
            // сид играет первым — и в истории повторов он первый
            session = session.serve(seed).let { s -> s.copy(repeatHistory = s.repeatHistory.sortedBy { it.first != seed.ref }) }
            telemetry?.mixServed(statMode)
        }
        if (list.isEmpty()) throw WaveError("Sonar Mix пока нечего предложить")
        return list
    }

    /** Следующая порция в конец очереди. */
    suspend fun more(): List<Track> = portion()

    /** Исход трека волны ([reward] — оценка исхода). `true` — пора пересобрать «Далее». */
    fun ended(track: Track, reward: Double, manualSkip: Boolean, listenedMs: Int): Boolean {
        // исход, темп и тон из анализа сведения, если он есть в кэше; без названий и id. Жанра у трека нет — null
        telemetry?.let { sink ->
            val found = analysis(track.ref)
            sink.mixEnded(
                DailySummary.TrackInput(
                    mode = statMode, ref = track.ref, listenedMs = listenedMs, durationMs = track.durationMs, skipped = manualSkip,
                    bpm = found?.bpm, key = found?.key, genre = null,
                ),
            )
        }
        val result = session.ended(track, reward, manualSkip, now())
        session = result.session
        return result.rebuild
    }

    /** «Свежего мало, добавил незнакомое»: `true` один раз за сессию, если в порции был добор. */
    fun takeFreshNote(): Boolean {
        if (!freshShort || freshNoted) return false
        freshNoted = true
        return true
    }

    /** Выданные треки так и не прозвучали — вернуть в пул. */
    fun unserve(tracks: List<Track>) {
        feedback.discard(tracks)
        for (track in tracks) session = session.unserve(track)
        if (tracks.isNotEmpty()) telemetry?.mixServed(statMode, -tracks.size)
    }

    /** Новинки исполнителей для «Свежего»: из кэша на полчаса или с сервисов. */
    private suspend fun freshCandidates(liked: List<Track>): List<DatedTrack> {
        // кэш — только непустой: моргнула сеть — не держим полчаса пустоту
        freshCache?.let { (at, list) -> if (now() - at < FRESH_CACHE_MS) return list }
        val artists = inputs.followedArtists().toMutableList()
        for (ref in WaveMath.favoriteArtistRefs(liked, inputs.recent(), RELEASE_ARTIST_LIMIT)) {
            if (ref !in artists) artists.add(ref)
        }
        val list = source.freshReleases(artists)
        if (list.isNotEmpty()) freshCache = now() to list
        return list
    }

    private suspend fun portion(): List<Track> {
        val gen = generation
        val optionsRevision = inputs.optionRevision()
        val owner = inputs.ownerId()
        val catalog = inputs.catalog()
        val starterDecision = inputs.starterArtists()
        val liked = inputs.liked()
        val selectedLikes = liked.filter { catalog.accepts(it.ref) }
        val likeRefs = selectedLikes.map { it.ref }
        val mode = session.mode
        val prefs = inputs.artistPrefs()
        val never = prefs.never + feedback.excluded
        val disliked = inputs.disliked()
        fun checkSelection() {
            if (gen != generation || optionsRevision != inputs.optionRevision() || owner != inputs.ownerId() ||
                catalog != inputs.catalog() || prefs != inputs.artistPrefs() || disliked != inputs.disliked() ||
                starterDecision != inputs.starterArtists()) throw CancellationException("Настройки волны изменились")
        }
        // «Свежее»: хватает новинок — только они; мало — добор похожими, которых нет в прослушиваниях
        val played = if (mode == WaveMode.Fresh) inputs.allPlayedRefs() else emptySet()
        var fresh = emptyList<Track>()
        if (mode == WaveMode.Fresh) {
            val dated = freshCandidates(liked)
            // уже выданные в этой сессии — не «свежие кандидаты»: иначе, когда новинки кончились, порог FRESH_MIN
            // всё равно проходил и волна вставала вместо добора незнакомым
            fresh = WaveMath.freshPool(
                dated.filter { catalog.accepts(it.track.ref) }, WaveMath.today(now()), played + session.served,
                WaveFilter(banned = disliked, neverArtists = never),
            )
        }
        val freshOnly = fresh.size >= WaveMath.FRESH_MIN
        val recent = inputs.recent().filter { catalog.accepts(it.ref) }
        val seedRefs = if (freshOnly) {
            emptyList()
        } else {
            WaveMath.seeds(
                session.seed?.takeIf { catalog.accepts(it.ref) }, session.good.filter { catalog.accepts(it.ref) }, likeRefs,
                inputs.finishedRefs(FINISHED_SEEDS).filter(catalog::accepts), recent.map { it.ref }, mode, random,
            )
        }
        val starters = if (session.seed == null && mode == WaveMode.Own) starterDecision
            .filter { catalog.accepts(it.first) }.filterNot { it.second.trim().lowercase() in never }.map { it.first }.distinct().take(2) else emptyList()
        val onboarding = if (starters.isEmpty()) emptyList() else StarterWavePool.candidates(
            source, starters, liked, inputs.allPlayedRefs().size, disliked, never, session.served)
        checkSelection()
        if (seedRefs.isEmpty() && fresh.isEmpty() && onboarding.isEmpty()) {
            if (catalog.service != null) throw WaveError(WaveSources.EMPTY)
            throw WaveError("Sonar Mix пока не от чего оттолкнуться — лайкни или послушай пару треков.")
        }
        // знакомое в котёл: популярное 1–2 привычных артистов (у волны по треку — его артиста)
        val artists: List<String> = when {
            freshOnly -> emptyList()
            session.seed?.let { catalog.accepts(it.ref) } == true -> listOfNotNull(session.seed?.mainArtistRef)
            else -> WaveMath.sample(
                WaveMath.favoriteArtistRefs(selectedLikes, recent, FAVORITE_ARTISTS), if (mode == WaveMode.Own || mode == WaveMode.Popular) 2 else 1, random,
            )
        }
        val selectedDiscovery = inputs.discovery()
        val limit = if (selectedDiscovery == "high") 40 else WaveMath.similarLimit(mode)
        val (similar, tops) = coroutineScope {
            val similarLists = async { mapLimited(seedRefs, PARALLEL) { source.similar(it, limit) } }
            val topLists = async { mapLimited(artists, PARALLEL) { source.artistTop(it, TOP_LIMIT) } }
            similarLists.await() to topLists.await()
        }
        // пока шёл подбор, волну запустили заново — эта порция уже не нужна
        checkSelection()

        var origin = WaveOrigin()
        val candidates = onboarding.toMutableList()
        val live = session.good.mapTo(HashSet()) { it.ref }
        for ((seed, list) in seedRefs.zip(similar)) {
            if (list == null) continue
            origin = origin.add(seed, list, seed in live)
            candidates += list
        }
        for ((artist, list) in artists.zip(tops)) {
            if (list == null) continue
            origin = origin.addArtist(artist, list)
            candidates += list
        }
        val pool = (if (mode == WaveMode.Fresh) {
            // добор — только то, чего нет в прослушиваниях; свежие — первыми
            fresh + candidates.filter { it.ref !in played }
        } else {
            candidates
        }).filter { catalog.accepts(it.ref) }
        if (pool.isEmpty() && (similar.any { it == null } || tops.any { it == null })) {
            throw WaveError("Не удалось проверить все источники Sonar Mix. Попробуй ещё раз")
        }
        if (pool.isEmpty() && catalog.service != null) throw WaveError(WaveSources.EMPTY)
        if (pool.isEmpty()) throw WaveError("Похожих треков не нашлось — попробуй лайкнуть что-нибудь ещё.")

        val taste = inputs.taste(liked).copy(starterRefs = starterDecision.mapTo(HashSet()) { it.first }, artistPref = prefs.pref, ownMoods = inputs.moods())
        val bySeed = session.seed != null
        val familiar = WaveMath.familiarity(mode, bySeed)
        var filter = WaveFilter(
            recent = inputs.playedRefs(RECENT_DAYS),
            banned = disliked,
            exclude = session.served + listOfNotNull(session.seed?.ref),
            pausedArtists = session.paused,
            discovery = selectedDiscovery,
            fresh = fresh.mapTo(HashSet()) { it.ref },
            minPlaysUnknown = familiar.minPlays,
            neverArtists = never,
        )
        val share = WaveMath.likedShare(mode, bySeed)
        var likedPool: List<Track> = emptyList()
        var playedMonth: Set<String> = emptySet()
        if (share > 0) {
            val likedRefs = liked.mapTo(HashSet()) { it.ref }
            val tagged = WaveMath.ownMoodRefs(taste.ownMoods, mode, filter.recent).toSet()
            val extra = recent.filter { it.ref in tagged && it.ref !in likedRefs }
            // свои теги ограничены только недельным «недавно» (внутри ownMoodRefs), не месяцем
            playedMonth = inputs.playedRefs(FORGOTTEN_DAYS) - tagged
            likedPool = selectedLikes + extra
        }
        val style = inputs.style()
        if (style.active) {
            val possible = (pool + likedPool.filter { it.ref !in playedMonth }).asSequence().filter {
                it.available && it.ref !in filter.banned && it.ref !in filter.exclude && !filter.isNever(it)
            }.distinctBy { it.ref }.toList()
            val originals = if (style.needsLyrics) inputs.waveOriginals(possible.mapTo(HashSet()) { it.ref }) else emptyMap()
            checkSelection()
            if (style != inputs.style() || selectedDiscovery != inputs.discovery()) throw CancellationException("настройки волны изменились")
            val evidence = possible.mapNotNull { track ->
                val original = originals[track.ref]?.let { styleMemo.assess(track.ref, it) } ?: WaveStyle.Language.Unknown
                style.rank(track.ref, track.tags.orEmpty(), original)?.let { track.ref to it }
            }.toMap()
            filter = filter.copy(evidence = evidence)
        }
        val forgotten = WaveMath.pickLiked(likedPool, taste, session, filter, playedMonth, share, random)
        filter = filter.copy(forgotten = forgotten.mapTo(HashSet()) { it.ref })
        val rankedPool = pool + forgotten
        val out = WaveMath.portion(rankedPool, taste, origin, session, filter, noise = random) { repeatStats = it }
        checkSelection()
        if (out.isEmpty() && catalog.service != null) throw WaveError(WaveSources.EMPTY)
        if (out.isEmpty() && style.active) throw WaveError(WaveOptionsStore.NO_MATCH)
        shortage = WaveDiscovery.fromSetting(selectedDiscovery).shortage(out.size, out.count { !taste.isKnown(it) })
        feedback.accountFor(out, origin, filter.fresh, filter.forgotten.intersect(likeRefs.toSet()),
            onboarding.mapTo(hashSetOf()) { it.ref })
        for (track in out) session = session.serve(track)
        if (out.isNotEmpty()) telemetry?.mixServed(statMode, out.size)
        freshShort = if (mode == WaveMode.Fresh) {
            val freshRefs = fresh.mapTo(HashSet()) { it.ref }
            out.any { it.ref !in freshRefs }
        } else {
            false
        }
        return out
    }

    private companion object {
        const val FRESH_CACHE_MS = 30 * 60 * 1000L
        const val FINISHED_SEEDS = 10
        const val FAVORITE_ARTISTS = 15
        const val TOP_LIMIT = 10
        const val PARALLEL = 8
        const val RECENT_DAYS = 7.0
        const val FORGOTTEN_DAYS = 30.0
    }
}

package com.folzy.sonar.core.history

import com.folzy.sonar.core.model.Outcome
import com.folzy.sonar.core.model.Track
import java.io.File
import java.util.concurrent.Executor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Порт `ios/Sonar/Core/Storage/PlayHistory.swift` (там же `PlaySignal`, `Taste`) — история прослушиваний и вкус для
// волны и «Для вас». Правила (окно 180 дней, полураспад 30, веса 0.4 / 0.6, лимиты 100 и 5000) — **менять в обоих
// местах: iOS и Android.** Упрощённый `store/wave.rs` `taste()` на ПК.
// Отличия от iOS: время — миллисекунды Unix (`Long`), не `Date` (в `history.json` iPhone — секунды от 2001 года);
// файл читается и пишется не на главном потоке; переноса старой истории в журнал (`backfill`) нет — на Android старой
// истории не было. Синк прослушиваний (`POST /plays`, `PlayHistory.onChange`) — отдельный шаг, здесь не перенесён.

/** Сигнал прослушивания — короткая запись для вкуса волны и подборок. */
@Serializable
data class PlaySignal(
    val ref: String,
    /** Артисты трека (`Track.artistKeys`), первый — главный. */
    val artists: List<String>,
    val kind: Kind,
    /** Для пропуска — |оценка| (0.4 / 1); для остальных — 1. */
    val weight: Double,
    /** Миллисекунды Unix. */
    val at: Long,
    val occurrence: Long? = null,
) {
    @Serializable
    enum class Kind {
        /** Засчитано прослушивание: ≥ min(30 с, половины трека) — SPEC §3.8. */
        @SerialName("play") Play,

        /** Дослушан (оценка исхода ≥ +1, f ≥ 0.8). */
        @SerialName("finish") Finish,

        /** Пропущен вручную с минусом. */
        @SerialName("skip") Skip,
    }
}

/**
 * Вкус по истории и Любимым: кого слушаешь, кого пропускаешь (с затуханием) — для волны и «Для вас».
 * Окно 180 дней, полураспад 30 дней.
 */
data class Taste(
    /** Артисты из Любимых. */
    val likedArtists: Set<String> = emptySet(),
    /** Артист → плюсы с затуханием (прослушивание 0.4, дослушанное — ещё 0.6). */
    val plays: Map<String, Double> = emptyMap(),
    /** Артист → минусы с затуханием (|оценка| пропуска). */
    val skips: Map<String, Double> = emptyMap(),
    /** Трек → штраф за его собственные пропуски. */
    val trackSkips: Map<String, Double> = emptyMap(),
    /** «Чаще» (+1) / «Реже» (−1) по артисту — экран «Вкус» (`ArtistPrefs`), ставит волна перед подбором. */
    val artistPref: Map<String, Double> = emptyMap(),
    /** Свои теги настроения трека (`LibraryStore.moods`) — волна верит им сильнее жанра. */
    val ownMoods: Map<String, List<String>> = emptyMap(),
    val starterRefs: Set<String> = emptySet(),
) {
    /** Знакомый артист: лайкнут или его слушали (по любому из артистов трека). */
    fun isKnown(track: Track): Boolean =
        track.artists.any { it.ref in starterRefs } || track.artistKeys.any { it in likedArtists || (plays[it] ?: 0.0) > 0 }

    /** Признак «Чаще / Реже» трека: «Чаще» любого из соавторов перебивает «Реже» (`wave.rs` `pref_of`). */
    fun pref(track: Track): Double {
        val all = track.artistKeys.mapNotNull { artistPref[it] }
        if (all.any { it > 0 }) return 1.0
        return if (all.any { it < 0 }) -1.0 else 0.0
    }

    fun likesArtist(track: Track): Boolean = track.artistKeys.any { it in likedArtists }

    /**
     * Отношение к артисту −1…1: лучший из артистов трека, (плюсы − минусы) / (плюсы + минусы + 2).
     * Без случайности, шум добавляет сама волна.
     */
    fun affinity(track: Track): Double =
        track.artistKeys.maxOfOrNull { key ->
            val pos = plays[key] ?: 0.0
            val neg = skips[key] ?: 0.0
            (pos - neg) / (pos + neg + 2)
        } ?: 0.0

    companion object {
        const val WINDOW_DAYS = 180.0
        const val HALF_LIFE_DAYS = 30.0
        private const val PLAY_WEIGHT = 0.4
        private const val FINISH_WEIGHT = 0.6
        private const val DAY_MS = 86_400_000.0

        /** [now] — миллисекунды Unix. */
        fun build(signals: List<PlaySignal>, liked: List<Track>, now: Long): Taste {
            val likedArtists = liked.flatMapTo(HashSet()) { it.artistKeys }
            val plays = HashMap<String, Double>()
            val skips = HashMap<String, Double>()
            val trackSkips = HashMap<String, Double>()
            for (signal in signals) {
                val days = (now - signal.at) / DAY_MS
                if (days >= WINDOW_DAYS) continue
                val w = 0.5.pow(max(0.0, days) / HALF_LIFE_DAYS)
                when (signal.kind) {
                    PlaySignal.Kind.Play -> signal.artists.forEach { plays.merge(it, PLAY_WEIGHT * w, Double::plus) }
                    PlaySignal.Kind.Finish -> signal.artists.forEach { plays.merge(it, FINISH_WEIGHT * w, Double::plus) }
                    PlaySignal.Kind.Skip -> {
                        signal.artists.forEach { skips.merge(it, signal.weight * w, Double::plus) }
                        trackSkips.merge(signal.ref, signal.weight * w, Double::plus)
                    }
                }
            }
            return Taste(likedArtists = likedArtists, plays = plays, skips = skips, trackSkips = trackSkips)
        }
    }
}

/**
 * История прослушиваний на телефоне: «Недавнее» на Главной (уникальные по ref, новые первыми, до 100) и сигналы для
 * волны — прослушал / дослушал / пропустил. JSON в `filesDir/history.json`. Прослушивание засчитывается, как в
 * Windows `plays`: ≥ min(30 с, половины трека) (`QueueMath.countsAsPlay`) — плеер зовёт [record], как только порог пройден
 * (`ListeningMeter`). Можно звать с любого потока.
 *
 * [log] — журнал «Статистики»: [record] пишет в него начало, [ended] — итог, [clear] очищает.
 */
class PlayHistory(
    file: File,
    /** Часы, мс Unix — тесты подставляют свои. */
    internal val now: () -> Long = System::currentTimeMillis,
    writer: Executor = SnapshotFile.defaultWriter,
    @Volatile var log: PlayLog? = null,
    private val generation: () -> Long = { 0 },
) {
    @Serializable
    private data class Profile(val recent: List<Track> = emptyList(), val signals: List<PlaySignal> = emptyList())

    @Serializable
    private data class Snapshot(
        val recent: List<Track> = emptyList(), val signals: List<PlaySignal> = emptyList(),
        val profiles: Map<String, Profile> = emptyMap(),
    )

    internal data class Owner(val profile: String?, val generation: Long)
    internal fun owner() = Owner(log?.profile(), generation())
    private var profile: String? = null
    private var local = Profile()
    private val profiles = mutableMapOf<String, Profile>()

    private val storage = SnapshotFile(file, Snapshot.serializer(), writer)
    private val lock = Any()
    private val recentFlow = MutableStateFlow<List<Track>>(emptyList())
    private var signalList: List<PlaySignal> = emptyList()

    /** Недавно игравшие, новые первыми. */
    private val recentReadOnly = recentFlow.asStateFlow()
    val recent: StateFlow<List<Track>> get() {
        refreshOwner()
        return recentReadOnly
    }

    internal fun refreshOwner() = synchronized(lock) {
        val next = log?.profile()
        if (next != profile) {
            profile = next
            val selected = if (next == null) local else profiles[next] ?: Profile()
            signalList = selected.signals
            recentFlow.value = selected.recent
        }
    }

    private data class Active(val ref: String, val id: Long, val owner: Owner)
    private var active: Active? = null

    /** Снимок для рекомендаций, без правок самого history.json. Затрагиваем только одно вхождение. */
    val signals: List<PlaySignal> get() {
        val source = synchronized(lock) { refreshOwner(); signalList }
        val exclusions = log?.exclusions().orEmpty()
        if (exclusions.isEmpty()) return source
        val omitted = exclusions.mapNotNullTo(hashSetOf()) { it.occurrence }
        val old = exclusions.filter { it.occurrence == null }.mapTo(hashSetOf()) { it.ref to it.at }
        var oldPlay: PlaySignal? = null
        return source.filterNot { signal ->
            val previous = oldPlay
            oldPlay = null
            when {
                signal.occurrence != null -> signal.occurrence in omitted
                signal.kind == PlaySignal.Kind.Play && (signal.ref to signal.at) in old -> {
                    oldPlay = signal
                    true
                }
                // В старом формате к прослушиванию можно привязать только непосредственно следующий исход.
                else -> previous != null && signal.kind != PlaySignal.Kind.Play && signal.ref == previous.ref &&
                    signal.at - previous.at in 0..21_600_000L
            }
        }
    }

    /** Список «Недавнее» остаётся целым. Затравки подбираются по последнему неисключённому повтору. */
    internal fun recommendationRecent(): List<Track> {
        val recent = this.recent.value
        val excluded = log?.exclusions().orEmpty()
        if (excluded.isEmpty()) return recent
        val affected = excluded.mapTo(hashSetOf()) { it.ref }
        val last = signals.asSequence().filter { it.kind == PlaySignal.Kind.Play }.associate { it.ref to it.at }
        return recent.filter { it.ref !in affected || it.ref in last }.sortedByDescending { last[it.ref] }
    }

    /** Новое прослушивание или очистка — сюда придёт синк прослушиваний (не перенесён, см. шапку). */
    @Volatile
    var onChange: (() -> Unit)? = null

    init {
        storage.read()?.let {
            local = Profile(it.recent, it.signals)
            profiles.putAll(it.profiles)
            recentFlow.value = it.recent
            signalList = it.signals
        }
        refreshOwner()
    }

    // region Запись

    /** Трек засчитан как прослушанный: наверх «Недавнего» и сигнал `play`. */
    fun record(track: Track, spans: List<PlaySpan> = emptyList()) = recordFor(owner(), track, spans)

    internal fun recordFor(expected: Owner, track: Track, spans: List<PlaySpan>) {
        val at = now()
        val id = kotlin.random.Random.nextLong()
        synchronized(lock) {
            refreshOwner()
            if (expected.profile != profile || expected != owner()) return
            active = Active(track.ref, id, expected)
            recentFlow.value = (listOf(track) + recentFlow.value.filter { it.ref != track.ref }).take(RECENT_LIMIT)
            appendLocked(signal(track, PlaySignal.Kind.Play, 1.0, at, id))
        }
        log?.started(track, at, min(COUNT_MS, if (track.durationMs > 0) track.durationMs / 2 else COUNT_MS), spans, id, expected.profile)
        onChange?.invoke()
    }

    /** Дослушан (f ≥ 0.8). */
    fun finished(track: Track, occurrence: Long? = null) {
        synchronized(lock) {
            refreshOwner()
            appendLocked(signal(track, PlaySignal.Kind.Finish, 1.0, now(), occurrence))
        }
        onChange?.invoke()
    }

    /** Пропущен вручную с минусом. [reward] — оценка исхода (−1 ранний, −0.4 мягкий). */
    fun skipped(track: Track, reward: Double = -1.0, occurrence: Long? = null) {
        if (reward >= 0) return
        synchronized(lock) {
            refreshOwner()
            appendLocked(signal(track, PlaySignal.Kind.Skip, min(2.0, -reward), now(), occurrence))
        }
        onChange?.invoke()
    }

    /**
     * Трек сменился: записать дослушанный или пропуск по оценке исхода. Вернёт полную оценку (с лайком и 👎) — её берёт
     * волна. Само прослушивание пишет [record], не это.
     */
    fun ended(
        track: Track, listenedMs: Int, manualSkip: Boolean, liked: Boolean = false, disliked: Boolean = false,
        spans: List<PlaySpan>? = emptyList(),
    ): Double {
        return endFor(owner(), track, listenedMs, manualSkip, liked, disliked, spans) ?: 0.0
    }

    internal fun endFor(
        expected: Owner, track: Track, listenedMs: Int, manualSkip: Boolean, liked: Boolean, disliked: Boolean,
        spans: List<PlaySpan>?,
    ): Double? {
        val plain = Outcome.reward(listenedMs, track.durationMs, manualSkip)
        val changed = synchronized(lock) {
            refreshOwner()
            if (expected.profile != profile || expected != owner()) return null
            val current = active?.takeIf { spans != null && it.ref == track.ref }
            active = null
            if (current != null && current.owner != expected) return null
            if (spans != null) log?.ended(track, listenedMs, now(), spans, expected.profile, current?.id)
            val outcome = when {
                plain >= 1 -> signal(track, PlaySignal.Kind.Finish, 1.0, now(), current?.id)
                manualSkip && plain < 0 -> signal(track, PlaySignal.Kind.Skip, min(2.0, -plain), now(), current?.id)
                else -> null
            }
            if (outcome != null) appendLocked(outcome)
            outcome != null
        }
        if (changed) onChange?.invoke()
        return Outcome.reward(listenedMs, track.durationMs, manualSkip, liked, disliked)
    }

    /** Убрать из «Недавнего» (меню трека) — сигналы вкуса остаются. */
    fun removeRecent(ref: String) {
        synchronized(lock) {
            refreshOwner()
            recentFlow.value = recentFlow.value.filter { it.ref != ref }
            save()
        }
    }

    /** Очистить историю целиком (Хранилище). */
    fun clear() {
        val cleared = synchronized(lock) {
            refreshOwner()
            recentFlow.value = emptyList()
            active = null
            signalList = emptyList()
            save()
            profile
        }
        log?.clear(cleared)
        onChange?.invoke()
    }

    private fun signal(track: Track, kind: PlaySignal.Kind, weight: Double, at: Long, occurrence: Long? = null) =
        PlaySignal(track.ref, track.artistKeys, kind, weight, at, occurrence)

    private fun appendLocked(signal: PlaySignal) {
        val cutoff = now() - (Taste.WINDOW_DAYS * 86_400_000).toLong()
        var list = signalList + signal
        if (list.first().at < cutoff) list = list.filter { it.at >= cutoff }
        if (list.size > SIGNAL_LIMIT) list = list.drop(list.size - SIGNAL_LIMIT)
        signalList = list
        save()
    }

    private fun save() {
        val next = Profile(recentFlow.value, signalList)
        val id = profile
        if (id == null) local = next else profiles[id] = next
        storage.write(Snapshot(local.recent, local.signals, profiles.toMap()))
    }

    // endregion

    // region Чтение

    /** Все треки, которые хоть раз играли (то, что помнит история), — «Свежее» берёт только то, чего здесь нет. */
    fun allPlayedRefs(): Set<String> =
        signals.asSequence().filter { it.kind == PlaySignal.Kind.Play }.mapTo(HashSet()) { it.ref }

    /** Слушали за последние [days] дней — волна их не повторяет. */
    fun playedRefs(withinDays: Double): Set<String> {
        val cutoff = now() - (withinDays * 86_400_000).toLong()
        return signals.asSequence().filter { it.kind == PlaySignal.Kind.Play && it.at >= cutoff }.mapTo(HashSet()) { it.ref }
    }

    /** Последние дослушанные, уникальные, новые первыми. */
    fun finishedRefs(limit: Int): List<String> {
        val out = LinkedHashSet<String>()
        for (signal in signals.asReversed()) {
            if (signal.kind != PlaySignal.Kind.Finish) continue
            out.add(signal.ref)
            if (out.size >= limit) break
        }
        return out.toList()
    }

    fun taste(liked: List<Track>): Taste = Taste.build(signals, liked, now())

    // endregion

    companion object {
        const val RECENT_LIMIT = 100
        const val SIGNAL_LIMIT = 5000
        const val FILE_NAME = "history.json"
        private const val COUNT_MS = 30_000
    }
}

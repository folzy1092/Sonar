package com.folzy.sonar.playback.wave

import com.folzy.sonar.core.model.Track

// Модели волны Sonar Mix — порт iOS `Playback/MyWave.swift` (менять в обоих местах; на ПК — `wave.rs` и `my-wave.svelte.ts`).
// Отличия от iOS: структуры со значением там мутабельны, здесь — неизменяемые `data class` (каждая правка возвращает новую
// копию); время — миллисекунды Unix (`Long`), не `Date`; случай `fun` у настроения — `Fun` (`fun` — слово Kotlin), сырое
// значение `raw` то же, что в настройке `wave.mode` на всех платформах.

/** Настроение Sonar Mix. Хранится в настройке `wave.mode` ([raw]); незнакомое значение (старое `new`) — «Обычное». */
enum class WaveMode(val raw: String, val titleKey: String, val subtitleKey: String) {
    Own("own", "настроение::Обычное", "по твоим лайкам"),
    Fun("fun", "Весёлое", "поп, хаус, движ"),
    Calm("calm", "Спокойное", "чилл, лоу-фай, акустика"),
    Sad("sad", "Грустное", "когда накрыло"),
    Hard("hard", "Жёсткое", "фонк, рэйдж, рок"),
    Night("night", "Ночное", "синтвейв, трип-хоп, дип-хаус"),
    Sleep("sleep", "Сон", "эмбиент, тихо, без слов"),
    Popular("popular", "Популярное", "хиты и тренды"),
    Focus("focus", "Концентрация", "инструментал, лоу-фай, классика"),

    /** «Свежее»: релизы за 30 дней, которых нет в прослушиваниях, — отбор по дате, не словарь. */
    Fresh("fresh", "Новые релизы", "релизы за месяц, которых ты не слышал"),
    ;

    /** Настроение (подбор по словарю `moods`); «Обычное» и «Свежее» — нет. */
    val isMood: Boolean get() = this != Own && this != Fresh

    /** Сон и Концентрация — музыка под дело: словарь важнее вкуса, подбор строже (`is_functional`). */
    val isFunctional: Boolean get() = this == Sleep || this == Focus

    /** Подпись без контекста перевода — для русских строк вроде «Спокойное · похож на …». */
    val label: String get() = titleKey.substringAfter("::")

    /** Следующий по кругу. */
    val next: WaveMode get() = entries[(ordinal + 1) % entries.size]

    companion object {
        /** Из настройки: незнакомое значение (старое `new` — «Незнакомое») — «Обычное». */
        fun stored(raw: String?): WaveMode = entries.firstOrNull { it.raw == raw } ?: Own
    }
}

/** Веса признаков режима — `wave.rs` `weights` (без профиля тегов, времени суток и платформы). */
data class WaveWeights(
    val affinity: Double = 0.0,
    val likedArtist: Double = 0.0,
    val known: Double = 0.0,
    val fresh: Double = 0.0,
    val votes: Double = 0.6,
    val rank: Double = 0.5,
    val fromSession: Double = 0.7,
    val sessionSkipped: Double = -0.9,
    val trackSkips: Double = -1.2,
    val mood: Double = 0.0,
    val skipRate: Double = 0.0,
    val popularity: Double = 0.0,
) {
    companion object {
        fun of(mode: WaveMode): WaveWeights = when (mode) {
            WaveMode.Popular -> WaveWeights(mood = 0.8, popularity = 2.2, likedArtist = 0.8, known = 0.3, affinity = 0.4)
            WaveMode.Sleep, WaveMode.Focus -> WaveWeights(mood = 2.2, likedArtist = 0.5, known = 0.2, affinity = 0.3)
            WaveMode.Fun, WaveMode.Calm, WaveMode.Sad, WaveMode.Hard, WaveMode.Night ->
                WaveWeights(mood = 1.5, likedArtist = 1.0, known = 0.4, affinity = 0.6)
            WaveMode.Own, WaveMode.Fresh -> WaveWeights(likedArtist = 2.0, known = 0.8, affinity = 1.0)
        }
    }
}

/** Трек с датой выхода `YYYY-MM-DD` (может быть неизвестна) — кандидат режима «Свежее». */
data class DatedTrack(val track: Track, val released: String?)

/** Откуда кандидат: сколько сидов его предложили, как высоко, чей он. Неизменяемое: `add` возвращает новое. */
data class WaveOrigin(
    val votes: Map<String, Int> = emptyMap(),
    /** 1 — первый в списке похожих, ближе к 0 — ниже. */
    val rank: Map<String, Double> = emptyMap(),
    /** Трек → сид, в чьём списке он стоял выше всего. */
    val seedOf: Map<String, String> = emptyMap(),
    /** Предложены сидами из этой сессии («зашло»). */
    val fromSession: Set<String> = emptySet(),
) {
    fun add(seed: String, list: List<Track>, live: Boolean): WaveOrigin {
        val votes = votes.toMutableMap()
        val rank = rank.toMutableMap()
        val seedOf = seedOf.toMutableMap()
        val fromSession = fromSession.toMutableSet()
        val count = maxOf(list.size, 1).toDouble()
        list.forEachIndexed { i, track ->
            votes[track.ref] = (votes[track.ref] ?: 0) + 1
            val r = 1 - i / count
            if (r > (rank[track.ref] ?: -1.0)) {
                rank[track.ref] = r
                seedOf[track.ref] = seed
            }
            if (live) fromSession.add(track.ref)
        }
        return WaveOrigin(votes, rank, seedOf, fromSession)
    }

    /** Популярное привычного артиста — без голосов сида. */
    fun addArtist(artist: String, list: List<Track>): WaveOrigin {
        val rank = rank.toMutableMap()
        val seedOf = seedOf.toMutableMap()
        val count = maxOf(list.size, 1).toDouble()
        list.forEachIndexed { i, track ->
            if (rank[track.ref] != null) return@forEachIndexed
            rank[track.ref] = 0.5 * (1 - i / count)
            seedOf[track.ref] = artist
        }
        return copy(rank = rank, seedOf = seedOf)
    }
}

/** Что нельзя ставить в порцию. */
data class WaveFilter(
    /** Слушали за 7 дней. */
    val recent: Set<String> = emptySet(),
    /** 👎. */
    val banned: Set<String> = emptySet(),
    /** Уже выданы в этой сессии. */
    val exclude: Set<String> = emptySet(),
    /** Артисты на паузе (два ранних пропуска подряд). */
    val pausedArtists: Set<String> = emptySet(),
    /** Сколько треков незнакомых артистов пускать в порцию; null — без лимита. */
    val maxUnknown: Int? = null,
    val discovery: String? = null,
    val fresh: Set<String> = emptySet(),
    val forgotten: Set<String> = emptySet(),
    val evidence: Map<String, Int>? = null,
    /** Трек SoundCloud незнакомого артиста с меньшим числом прослушиваний не берём (случайные заливы). */
    val minPlaysUnknown: Int = 0,
    /** Артисты «Никогда» (экран «Вкус»): ни их треков, ни соавторских — даже в ослабленном проходе. */
    val neverArtists: Set<String> = emptySet(),
) {
    fun isNever(track: Track): Boolean = neverArtists.isNotEmpty() && track.artistKeys.any { it in neverArtists }
}

/** Серия ранних пропусков (`skip-series.ts`): две подряд — «Далее» подобрано не под настроение. */
data class SkipSeries(private val run: Int = 0, private val lastAtMs: Long? = null) {
    /** Итог [push]: новая серия и «пора пересобрать „Далее“». */
    data class Step(val series: SkipSeries, val rebuild: Boolean)

    /** Ранний — ручной пропуск с оценкой ≤ −1 (ранний или 👎). */
    fun push(reward: Double, skipped: Boolean, nowMs: Long): Step {
        if (!skipped || reward > -1) return Step(copy(run = 0), false)
        val count = run + 1
        val cooled = lastAtMs == null || nowMs - lastAtMs >= COOLDOWN_MS
        if (count < LENGTH || !cooled) return Step(copy(run = count), false)
        return Step(SkipSeries(run = 0, lastAtMs = nowMs), true)
    }

    companion object {
        const val LENGTH = 2
        const val COOLDOWN_MS = 60_000L
    }
}

/** Сколько выданных треков помнит история повторов: окно плюс запас на возвраты из «Далее». */
private const val HISTORY_KEEP = 64

/** Состояние одной сессии волны: что выдано, кто на паузе, что зашло и что нет. Неизменяемое. */
data class WaveSession(
    /** «Волна по треку» — стиль держится всю сессию. */
    val seed: Track? = null,
    val mode: WaveMode = WaveMode.Own,
    val served: Set<String> = emptySet(),
    /** Главные артисты выданных треков по порядку. */
    val servedArtists: List<String> = emptyList(),
    val paused: Set<String> = emptySet(),
    val skipRun: Map<String, Int> = emptyMap(),
    /** Зашедшие (оценка ≥ +1), новые в конце — сиды следующих порций. */
    val good: List<Track> = emptyList(),
    /** Артисты, пропущенные в сессии (до следующего плюса). */
    val skippedArtists: Set<String> = emptySet(),
    val series: SkipSeries = SkipSeries(),
    /**
     * Ключи повторов исполнителей выданных треков по порядку выдачи ([WaveRepeats]): один трек — одна группа, в том числе
     * уже стоящие в очереди; через границы порций. Хватает хвоста окна.
     */
    val repeatHistory: List<Pair<String, WaveRepeats.Keys>> = emptyList(),
) {
    /** Итог [ended]: новая сессия и «пора пересобрать „Далее“». */
    data class Ended(val session: WaveSession, val rebuild: Boolean)

    val servedCount: Map<String, Int> get() = servedArtists.groupingBy { it }.eachCount()

    fun serve(track: Track): WaveSession {
        // один и тот же трек — одна группа: повторная выдача (предзагрузка, гонка порций) окно не сдвигает
        val history = if (repeatHistory.any { it.first == track.ref }) repeatHistory
        else (repeatHistory + (track.ref to WaveRepeats.keys(track))).takeLast(HISTORY_KEEP)
        return copy(served = served + track.ref, servedArtists = servedArtists + track.artistKey, repeatHistory = history)
    }

    /** Трек так и не прозвучал (пересборка «Далее») — вернуть в пул. */
    fun unserve(track: Track): WaveSession {
        val i = servedArtists.lastIndexOf(track.artistKey)
        val artists = if (i >= 0) servedArtists.filterIndexed { index, _ -> index != i } else servedArtists
        return copy(served = served - track.ref, servedArtists = artists, repeatHistory = repeatHistory.filter { it.first != track.ref })
    }

    /** Окно повторов для следующей порции. Волна по треку: исполнители сида — её смысл, правило к ним не применяется. */
    fun repeats(): WaveRepeats.Repeats =
        WaveRepeats.Repeats(repeatHistory.map { it.second }, seed?.let { WaveRepeats.keys(it).all } ?: emptySet())

    /** Исход трека волны (`reward` — оценка исхода). `rebuild` — пора пересобрать «Далее». */
    fun ended(track: Track, reward: Double, manualSkip: Boolean, nowMs: Long): Ended {
        val artist = track.artistKey
        var skipped = skippedArtists
        var pausedNow = paused
        val runs = skipRun.toMutableMap()
        if (reward < 0) skipped = skipped + artist
        if (reward == -1.0) {
            val n = (runs[artist] ?: 0) + 1
            runs[artist] = n
            if (n >= 2) pausedNow = pausedNow + artist
        } else {
            runs.remove(artist)
        }
        var goodNow = good
        if (reward >= 1) {
            skipped = skipped - artist
            goodNow = good.filter { it.ref != track.ref } + track
        }
        val step = series.push(reward, manualSkip, nowMs)
        val next = copy(
            paused = pausedNow, skipRun = runs, good = goodNow, skippedArtists = skipped, series = step.series,
        )
        return Ended(next, step.rebuild)
    }
}

/**
 * Что волна играет сейчас — для кнопки ▶/⏸ и подписи на Главной (`PlaybackService.waveState`).
 * [active] — играет Sonar Mix или «Волна по треку»; [seed] — от какого трека (null — Sonar Mix); [loading] — подбирает первую
 * порцию; [mode] — режим сессии, а в покое — сохранённый в `wave.mode`.
 */
data class WaveState(
    val active: Boolean = false,
    val mode: WaveMode = WaveMode.Own,
    val seed: Track? = null,
    val loading: Boolean = false,
)
/** During loading WaveDriver publishes the pending seed, not the seed of the audible queue. */
internal enum class PersonalWaveAction { Start, WaitForStart, Resume, Pause }

internal fun WaveState.personalWaveAction(hasCurrent: Boolean, isPlaying: Boolean): PersonalWaveAction = when {
    loading && seed == null -> PersonalWaveAction.WaitForStart
    !active || !hasCurrent || seed != null -> PersonalWaveAction.Start
    isPlaying -> PersonalWaveAction.Pause
    else -> PersonalWaveAction.Resume
}

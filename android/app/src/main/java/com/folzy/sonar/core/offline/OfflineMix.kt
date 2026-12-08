package com.folzy.sonar.core.offline

import com.folzy.sonar.core.history.PlaySignal
import com.folzy.sonar.core.model.Track
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.pow

// Порт `ios/Sonar/Core/Offline/OfflineMix.swift` — «Sonar Mix офлайн» (`docs/OFFLINE.md` §6.1): микс только из того,
// что играет без сети. Порт ПК `windows/src/lib/offline-mix.ts` — **менять во всех местах: ПК, iOS, Android** (веса,
// пороги, порядок очков). Никаких похожих из сервисов: порядок по своим сигналам (лайк, прослушивания, давность,
// пропуски, теги последних прослушиваний) плюс немного случайности, чтобы микс не был одним и тем же списком.
// Отличие: теги на ПК режет `wave.rs` `parse_tags` (склейка написаний), здесь — упрощённо (`OfflineMixTags`).

/** Что Sonar знает о треке (на ПК — `offline_mix_signals`, на телефоне — из `PlayHistory.signals`). */
data class MixSignalLike(
    val ref: String,
    val plays: Int = 0,
    /** Последнее прослушивание, мс; 0 — не слушали. */
    val lastPlayed: Double = 0.0,
    val skips: Int = 0,
    val tags: List<String> = emptyList(),
)

data class MixInput(
    val liked: Set<String> = emptySet(),
    val signals: List<MixSignalLike> = emptyList(),
    /** Теги последних прослушиваний (с повторами — чем чаще, тем весомее). */
    val recentTags: List<String> = emptyList(),
    /** «Сейчас», мс. */
    val now: Double,
)

/** Трек, который можно поставить в микс. */
interface MixCandidate {
    val ref: String
    val artist: String
}

private data class TrackCandidate(val track: Track) : MixCandidate {
    override val ref: String get() = track.ref
    override val artist: String get() = track.artist
}

object OfflineMix {
    /** Меньше — микс не предлагаем: на пяти треках «умная» волна — враньё. */
    const val MIN_POOL = 20

    /** Сколько треков в одном миксе. */
    const val LENGTH = 50

    private const val W_LIKED = 1.5
    private const val W_PLAYS = 0.5
    private const val W_RECENCY = 0.8
    private const val W_JUST_PLAYED = 1.0
    private const val W_SKIPS = 1.5
    private const val W_TAGS = 1.2
    private const val W_JITTER = 1.0
    private const val DAY_MS = 86_400_000.0

    /** За сколько дней бонус давности падает вдвое. */
    private const val RECENCY_HALF_LIFE_DAYS = 14.0

    /** Только что игравшее в начало микса не ставим. */
    private const val JUST_PLAYED_MS = 2 * 3_600_000.0

    /** Доля тегов трека, которые звучали недавно (0…1). */
    fun tagAffinity(tags: List<String>, recent: Set<String>): Double {
        if (tags.isEmpty() || recent.isEmpty()) return 0.0
        return tags.count { it in recent }.toDouble() / tags.size
    }

    /** Очки трека без случайности: чем выше, тем раньше в миксе. */
    fun score(signal: MixSignalLike?, liked: Boolean, recent: Set<String>, now: Double): Double {
        val likedBonus = if (liked) W_LIKED else 0.0
        if (signal == null) return likedBonus
        val plays = ln1p(signal.plays.toDouble()) * W_PLAYS
        val age = if (signal.lastPlayed > 0) now - signal.lastPlayed else Double.POSITIVE_INFINITY
        val recency = if (age.isFinite()) W_RECENCY * 0.5.pow(age / DAY_MS / RECENCY_HALF_LIFE_DAYS) else 0.0
        val justPlayed = if (age < JUST_PLAYED_MS) W_JUST_PLAYED else 0.0
        val total = signal.plays + signal.skips
        val skipRatio = signal.skips.toDouble() / (if (total == 0) 1 else total)
        val tags = tagAffinity(signal.tags, recent) * W_TAGS
        return likedBonus + plays + recency - justPlayed - skipRatio * W_SKIPS + tags
    }

    /** Тот же исполнитель два раза подряд — следующий другой подтягивается вперёд (порядок остальных тот же). */
    fun <T : MixCandidate> spreadArtists(tracks: List<T>): List<T> {
        val rest = tracks.toMutableList()
        val out = ArrayList<T>(tracks.size)
        while (rest.isNotEmpty()) {
            val prev = out.lastOrNull()?.artist?.lowercase()
            val index = rest.indexOfFirst { it.artist.lowercase() != prev }.takeIf { it >= 0 } ?: 0
            out.add(rest.removeAt(index))
        }
        return out
    }

    /**
     * Микс из доступных треков: очки + случайность, сверху лучшие, исполнители вперемешку. `rand` — снаружи, чтобы
     * тесты были повторяемыми (зовётся по разу на трек пула, в порядке пула).
     */
    fun <T : MixCandidate> rank(pool: List<T>, input: MixInput, rand: () -> Double): List<T> {
        val byRef = input.signals.associateBy { it.ref }
        val recent = input.recentTags.toSet()
        val scored = pool.mapIndexed { index, track ->
            val score = score(byRef[track.ref], input.liked.contains(track.ref), recent, input.now) + rand() * W_JITTER
            Triple(index, track, score)
        }
        // при равных очках — порядок пула
        val top = scored.sortedWith(compareByDescending<Triple<Int, T, Double>> { it.third }.thenBy { it.first }).take(LENGTH)
        return spreadArtists(top.map { it.second })
    }

    /** То же для треков приложения. */
    fun rankTracks(pool: List<Track>, input: MixInput, rand: () -> Double): List<Track> =
        rank(pool.map(::TrackCandidate), input, rand).map { it.track }
}

/** Сигналы микса из истории телефона: `PlaySignal` (прослушан / пропущен) и «Недавнее» с тегами. */
object OfflineMixSignals {
    /** Теги скольких последних прослушиваний берём (на ПК `RECENT_PLAYS`). */
    const val RECENT_PLAYS = 50

    data class Built(val signals: List<MixSignalLike>, val recentTags: List<String>)

    private data class Plays(val count: Int, val last: Long)

    fun build(refs: List<String>, signals: List<PlaySignal>, tracks: List<Track>, recent: List<Track>): Built {
        val wanted = refs.toSet()
        val plays = HashMap<String, Plays>()
        val skips = HashMap<String, Int>()
        for (s in signals) {
            if (s.ref !in wanted) continue
            when (s.kind) {
                PlaySignal.Kind.Play -> {
                    val prev = plays[s.ref] ?: Plays(0, 0)
                    plays[s.ref] = Plays(prev.count + 1, max(prev.last, s.at))
                }
                PlaySignal.Kind.Skip -> skips[s.ref] = (skips[s.ref] ?: 0) + 1
                PlaySignal.Kind.Finish -> Unit // дослушал — это тот же play, второй раз не считаем
            }
        }
        val tagsByRef = HashMap<String, List<String>>()
        for (track in tracks) {
            if (track.ref in wanted) tagsByRef[track.ref] = OfflineMixTags.parse(track.tags.orEmpty(), track.artistKeys)
        }
        val out = refs.map { ref ->
            MixSignalLike(
                ref = ref,
                plays = plays[ref]?.count ?: 0,
                lastPlayed = (plays[ref]?.last ?: 0L).toDouble(),
                skips = skips[ref] ?: 0,
                tags = tagsByRef[ref].orEmpty(),
            )
        }
        val recentTags = recent.take(RECENT_PLAYS).flatMap { OfflineMixTags.parse(it.tags.orEmpty(), it.artistKeys) }
        return Built(out, recentTags)
    }
}

/**
 * Упрощённый разбор строки жанра и тегов (`Track.tags`): нижний регистр, разделители `, ; / & # "` и пробелы,
 * «hip-hop» → «hiphop», без коротких слов, чисел и имени своего артиста, не больше восьми. Полный `parse_tags` ПК
 * (фразы в кавычках, склейка написаний, годы) на телефоне не нужен: это только «похоже ли на то, что слушал».
 */
object OfflineMixTags {
    const val MAX_TAGS = 8
    private const val MIN_LENGTH = 3
    private val separators = Regex("[,;/&#\"\\s]+")

    fun parse(raw: String, own: List<String>): List<String> {
        val out = ArrayList<String>()
        for (part in raw.lowercase().replace("-", "").split(separators)) {
            if (part.length < MIN_LENGTH || part.all { it.isDigit() } || part in own || part in out) continue
            out.add(part)
            if (out.size == MAX_TAGS) break
        }
        return out
    }
}

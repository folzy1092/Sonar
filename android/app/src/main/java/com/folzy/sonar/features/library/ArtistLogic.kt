package com.folzy.sonar.features.library

import com.folzy.sonar.core.model.Artist
import com.folzy.sonar.core.model.ArtistRef
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.ArtistTrack
import java.math.BigInteger
import java.text.Collator
import java.util.Locale

// Правила страницы исполнителя без Compose — порт `ArtistTrackSort` и `SimilarArtists`
// (`ios/Sonar/Core/Library/ArtistPageCore.swift`, IOS_COMPACT Э6). Менять в обоих местах.

/** Сортировка «Все треки» — как на ПК (`ArtistPage.svelte`) и iPhone: популярные · новые · название · длительность. */
enum class ArtistTrackSort(val label: String) {
    Popular("Популярные"),
    Newest("Новые"),
    Title("Название"),
    Duration("Длительность"),
    ;

    /** Упорядочить; при равенстве — исходный порядок сервиса (у Яндекса он и есть «по популярности»). Сортировка устойчивая. */
    fun apply(list: List<ArtistTrack>, locale: Locale = Locale.getDefault()): List<ArtistTrack> = when (this) {
        Popular -> list.sortedByDescending { it.track.plays ?: NO_PLAYS }
        Newest -> list.sortedByDescending { it.released.orEmpty() }
        Title -> {
            val byTitle = TitleOrder.comparator(locale)
            list.sortedWith { a, b -> byTitle.compare(a.track.title, b.track.title) }
        }
        Duration -> list.sortedByDescending { it.track.durationMs }
    }

    private companion object {
        const val NO_PLAYS = -1
    }
}

/** Названия «как в Finder»: без учёта регистра, числа по значению («Трек 2» раньше «Трек 10») — `localizedStandardCompare`. */
internal object TitleOrder {
    private val chunks = Regex("\\d+|\\D+")

    /** Порядок для одной сортировки: [Collator] создаётся один раз, а не на каждое сравнение. */
    fun comparator(locale: Locale): Comparator<String> {
        val collator = Collator.getInstance(locale).apply { strength = Collator.PRIMARY }
        return Comparator { a, b -> compare(a, b, collator) }
    }

    private fun compare(a: String, b: String, collator: Collator): Int {
        val left = chunks.findAll(a).map { it.value }.toList()
        val right = chunks.findAll(b).map { it.value }.toList()
        for (index in 0 until minOf(left.size, right.size)) {
            val order = compareChunk(left[index], right[index], collator)
            if (order != 0) return order
        }
        return left.size.compareTo(right.size)
    }

    private fun compareChunk(a: String, b: String, collator: Collator): Int {
        if (a.first().isDigit() && b.first().isDigit()) return BigInteger(a).compareTo(BigInteger(b))
        return collator.compare(a, b)
    }
}

/**
 * «Похожие» у исполнителя: сначала те, с кем у него есть общие треки в твоей музыке (совместный трек = связь), по числу
 * общих треков; потом похожие от сервиса. На ПК (`lib/artist-similar.ts`) источник шире — вся карта исполнителей
 * (`artist_graph`); iPhone берёт Любимые и историю, Android — пока только Любимые (истории на Android нет). Порядок
 * «свои → сервис» и правило без повторов — общие, **менять во всех местах**.
 */
object SimilarArtists {
    const val LIMIT = 20

    /** Сосед по совместным трекам: [shared] — сколько общих треков. */
    data class Neighbor(val artist: ArtistRef, val shared: Int)

    private class Count(var artist: ArtistRef, var shared: Int, val firstIndex: Int)

    /** Другие исполнители тех треков, где есть этот; ключ — ref. Сначала у кого общих больше, при равенстве — кто раньше встретился. */
    fun fromTracks(tracks: List<Track>, artistRef: String): List<Neighbor> {
        val counts = LinkedHashMap<String, Count>()
        val seenTracks = HashSet<String>()
        tracks.forEachIndexed { index, track ->
            if (!seenTracks.add(track.ref)) return@forEachIndexed
            if (track.artists.none { it.ref == artistRef }) return@forEachIndexed
            for (other in track.artists) {
                if (other.ref == artistRef || other.ref.isEmpty()) continue
                val current = counts.getOrPut(other.ref) { Count(other, 0, index) }
                if (current.artist.avatarUrl == null) current.artist = other
                current.shared++
            }
        }
        return counts.values
            .sortedWith(compareByDescending<Count> { it.shared }.thenBy { it.firstIndex })
            .map { Neighbor(it.artist, it.shared) }
    }

    /** Итог: свои связи, потом похожие сервиса без повторов и без самого исполнителя; не больше [LIMIT]. */
    fun merge(own: List<ArtistRef>, service: List<Artist>, artistRef: String): List<Artist> {
        val seen = hashSetOf(artistRef)
        val out = ArrayList<Artist>()
        for (neighbor in own) {
            if (seen.add(neighbor.ref)) out.add(Artist(ref = neighbor.ref, name = neighbor.name, avatarUrl = neighbor.avatarUrl))
        }
        for (artist in service) {
            if (seen.add(artist.ref)) out.add(artist)
        }
        return out.take(LIMIT)
    }

    /** Свои связи из Любимых + похожие сервиса — то, что показывает полка «Похожие». */
    fun forArtist(liked: List<Track>, service: List<Artist>, artistRef: String): List<Artist> =
        merge(fromTracks(liked, artistRef).map { it.artist }, service, artistRef)
}

/** Репосты: сколько строк показываем свёрнутыми и сколько тянем всего (как iOS `repostRows` / `repostsLimit`). */
object RepostRows {
    const val COLLAPSED = 3
    const val LIMIT = 50

    fun shown(reposts: List<Track>, open: Boolean): List<Track> = if (open) reposts else reposts.take(COLLAPSED)
}

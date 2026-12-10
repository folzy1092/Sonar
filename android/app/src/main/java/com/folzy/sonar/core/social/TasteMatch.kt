package com.folzy.sonar.core.social

import com.folzy.sonar.core.model.Track
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// «Схожесть» вкуса в профиле друга (docs/NEXT_FRIEND.md §2) — порт `ios/Sonar/Core/Account/TasteMatch.swift`, зеркало ПК
// `windows/src/lib/taste-match.ts`; та же формула на сервере (`GET /users/{username}/taste`, docs/API.md): **менять — во
// всех четырёх местах (ПК, iPhone, Android, сервер) и в тестах** (`TasteMatchTest.kt`).
//
// Процент = √(0.7 · исполнители + 0.3 · лайки) · 100, где
//  • исполнители — Σ min(доля у меня, доля у друга) по общим, доля — прослушивания / все прослушивания топа;
//  • лайки — общие / max(меньший список, 20).
// Нет лайков у кого-то — только исполнители; нет топа — только лайки; нет ничего — null.
// Имена сравниваются без регистра, ё = е: у друга тот же артист может быть с другого сервиса.

/** Что сравнивается в треке: ref и «артист — название». */
data class TasteLike(val ref: String, val title: String, val artist: String)

fun Track.toTasteLike(): TasteLike = TasteLike(ref, title, artist)

@Serializable
data class TasteArtist(
    val name: String,
    val ref: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
    val plays: Int,
)

/**
 * Одна сторона сравнения: топ исполнителей и лайки. [view] достаёт из лайка то, что сравнивается (у меня — мои `Track`,
 * которые потом можно сыграть, у друга — что угодно).
 */
class TasteSide<T>(val artists: List<TasteArtist>, val likes: List<T>, val view: (T) -> TasteLike) {
    companion object {
        /** Сторона с моими треками. */
        fun ofTracks(artists: List<TasteArtist>, likes: List<Track>): TasteSide<Track> = TasteSide(artists, likes, Track::toTasteLike)

        fun ofLikes(artists: List<TasteArtist>, likes: List<TasteLike>): TasteSide<TasteLike> = TasteSide(artists, likes) { it }
    }
}

/** ≥ 85 — «Очень похожие вкусы», ≥ 60 — «Похожие вкусы», ниже — «Разные вкусы». */
enum class TasteLevel(val raw: String) {
    Very("very"),
    Similar("similar"),
    Different("different"),
    ;

    companion object {
        /** Из `level` ответа сервера; незнакомое — по проценту нельзя, поэтому «Разные». */
        fun of(raw: String): TasteLevel = entries.firstOrNull { it.raw == raw } ?: Different
    }
}

class TasteResult<T>(
    /** 0…100. */
    val percent: Int,
    val level: TasteLevel,
    /** Общие исполнители: сначала те, кого оба слушают больше всего. */
    val artists: List<TasteArtist>,
    /** Общие лайки — мои экземпляры (их можно сыграть), в порядке моих Любимых. */
    val tracks: List<T>,
)

object TasteMath {
    const val ARTIST_WEIGHT = 0.7
    const val LIKES_WEIGHT = 0.3

    /** Меньше этого числа лайков знаменатель не опускается. */
    const val LIKES_FLOOR = 20
    const val VERY_FROM = 85
    const val SIMILAR_FROM = 60

    /** Сколько общих треков отдаёт расчёт. */
    const val TRACKS_SHOWN = 5

    /** Сколько исполнителей и лайков берёт демо-друг. */
    private const val DEMO_STEP = 3

    private val spaces = Regex("\\s+")

    /** Ключ сравнения имён: без регистра, лишних пробелов, ё = е. */
    fun key(name: String): String =
        name.lowercase(Locale.ROOT).replace('ё', 'е').split(spaces).filter { it.isNotEmpty() }.joinToString(" ")

    fun level(percent: Int): TasteLevel = when {
        percent >= VERY_FROM -> TasteLevel.Very
        percent >= SIMILAR_FROM -> TasteLevel.Similar
        else -> TasteLevel.Different
    }

    /** Схожесть меня и друга; не с чем сравнивать (ни топа, ни лайков у кого-то) — `null`. */
    fun <T, F> match(me: TasteSide<T>, friend: TasteSide<F>): TasteResult<T>? {
        val artists = sharedArtists(me.artists, friend.artists)
        val likes = sharedLikes(me.likes.map { it to me.view(it) }, friend.likes.map(friend.view))
        val raw = when {
            artists.known && likes.known -> ARTIST_WEIGHT * artists.overlap + LIKES_WEIGHT * likes.overlap
            artists.known -> artists.overlap
            likes.known -> likes.overlap
            else -> return null
        }
        val percent = Math.round(sqrt(min(1.0, max(0.0, raw))) * 100).toInt()
        return TasteResult(percent, level(percent), artists.list, likes.list.take(TRACKS_SHOWN))
    }

    /**
     * Демо-друг для предпросмотра, пока друзей нет: часть моих исполнителей с другим порядком прослушиваний, свой исполнитель,
     * которого у меня нет, и каждый третий мой лайк. Как `demoFriendTaste` на ПК.
     */
    fun <T> demoFriend(me: TasteSide<T>): TasteSide<T> {
        val kept = me.artists.filterIndexed { i, _ -> i % DEMO_STEP != DEMO_STEP - 1 }
        val artists = kept.mapIndexed { i, artist -> artist.copy(plays = kept[kept.size - 1 - i].plays) }
        val stranger = TasteArtist(name = "\u0000demo", plays = me.artists.firstOrNull()?.plays ?: 1)
        val likes = me.likes.filterIndexed { i, _ -> i % DEMO_STEP == 0 }
        return TasteSide(artists + stranger, likes, me.view)
    }

    // --- Внутри ---

    private class Shared<R>(val overlap: Double, val list: List<R>, val known: Boolean)

    private fun trackKey(like: TasteLike): String = "${key(like.artist)}\u0000${key(like.title)}"

    /** Доли прослушиваний по ключу имени (повторы одного имени складываются). */
    private fun shares(artists: List<TasteArtist>): Map<String, Double> {
        val total = artists.sumOf { max(0, it.plays).toLong() }
        if (total <= 0) return emptyMap()
        val out = LinkedHashMap<String, Double>()
        for (artist in artists) {
            if (artist.plays <= 0) continue
            val name = key(artist.name)
            if (name.isEmpty()) continue
            out[name] = (out[name] ?: 0.0) + artist.plays.toDouble() / total.toDouble()
        }
        return out
    }

    /** Один исполнитель на имя: ref и аватар — мои, чего нет у меня — у друга. */
    private fun artistsByKey(all: List<TasteArtist>): Map<String, TasteArtist> {
        val out = LinkedHashMap<String, TasteArtist>()
        for (artist in all) {
            val name = key(artist.name)
            val known = out[name]
            out[name] = if (known == null) artist else known.copy(ref = known.ref ?: artist.ref, avatarUrl = known.avatarUrl ?: artist.avatarUrl)
        }
        return out
    }

    private fun sharedArtists(mine: List<TasteArtist>, theirs: List<TasteArtist>): Shared<TasteArtist> {
        val a = shares(mine)
        val b = shares(theirs)
        val byKey = artistsByKey(mine + theirs)
        val common = a.mapNotNull { (name, share) -> b[name]?.let { name to min(share, it) } }
            .sortedWith(compareByDescending<Pair<String, Double>> { it.second }.thenBy { it.first })
        return Shared(common.sumOf { it.second }, common.mapNotNull { byKey[it.first] }, a.isNotEmpty() && b.isNotEmpty())
    }

    private fun <T> sharedLikes(mine: List<Pair<T, TasteLike>>, theirs: List<TasteLike>): Shared<T> {
        val refs = theirs.mapTo(HashSet()) { it.ref }
        val keys = theirs.mapTo(HashSet()) { trackKey(it) }
        val seen = HashSet<String>()
        val common = mine.filter { (_, like) ->
            val key = trackKey(like)
            if (key in seen || !(like.ref in refs || key in keys)) {
                false
            } else {
                seen.add(key)
                true
            }
        }.map { it.first }
        val smaller = min(mine.mapTo(HashSet()) { trackKey(it.second) }.size, keys.size)
        val overlap = if (smaller > 0) min(1.0, common.size.toDouble() / max(smaller, LIKES_FLOOR).toDouble()) else 0.0
        return Shared(overlap, common, mine.isNotEmpty() && theirs.isNotEmpty())
    }
}

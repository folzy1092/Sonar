package com.folzy.sonar.core.library

import com.folzy.sonar.core.history.PlayRow
import com.folzy.sonar.core.history.PlaySignal
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import kotlin.math.abs
import kotlin.math.floor
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

// «Вкус» сам из статистики (docs/TASTE_AUTO.md) — порт `ios/Sonar/Core/Library/TasteShades.swift`; на ПК —
// `windows/src/lib/taste-shades.ts`. **Менять во всех местах: ПК, iPhone, Android** (тесты — `TasteShadesTest`,
// `TasteShadesTests.swift` и `taste-shades.test.ts`, одни и те же примеры). Оттенок — группа связанных артистов из твоей
// музыки за 90 дней; уровень оттенка пишется каждому его артисту в `wave.artist_prefs` (`ArtistPrefs`).
// Как на iPhone, связи — только общие треки (feat.) из прослушиваний и Любимых: карты исполнителей у телефона нет, поэтому
// подсказок «Из окружения» (`around`) тоже нет. Время — миллисекунды Unix (как `PlayRow.at` и `PlaySignal.at`).

/** Артист из статистики за окно; ключ — как в `wave.artist_prefs` ([ArtistPrefs.key]). */
data class ShadeArtist(
    val key: String,
    val name: String,
    /** Засчитанные прослушивания за 90 дней (совместный трек — каждому соавтору). */
    val plays: Int,
    /** Из них за 14 дней. */
    val recent: Int = 0,
    val liked: Int = 0,
    /** Ранних пропусков (сигнал волны) за 90 дней. */
    val skips: Int = 0,
    /** Обложки его треков, самые слушаемые первыми. */
    val covers: List<String> = emptyList(),
)

data class ShadeEdge(val a: String, val b: String, val w: Double)

/** «Средне» — уровня нет. [titleKey] — ключ перевода подписи кнопки (общий с ПК). */
enum class ShadeLevel(val titleKey: String, val artistLevel: ArtistLevel?) {
    More("вкус::Чаще", ArtistLevel.More),
    Mid("вкус::Средне", null),
    Less("вкус::Реже", ArtistLevel.Less),
    Never("вкус::Нет", ArtistLevel.Never),
}

data class Shade(
    val id: String,
    val keys: List<String>,
    val names: List<String>,
    val more: Int,
    /** Доля, целые проценты. */
    val share: Int,
    val plays: Int,
    val covers: List<String>,
    val level: ShadeLevel?,
)

/** «Остальное»: оттенки, не попавшие в список (доля меньше 1 % или после двенадцатого). */
data class ShadeRest(val share: Int, val count: Int)

data class TasteView(val shades: List<Shade>, val rest: ShadeRest?, val total: Int)

enum class TasteHintKind { Listening, Around, Skips }

data class TasteHint(
    val id: String,
    val kind: TasteHintKind,
    val key: String,
    val name: String,
    val from: String? = null,
    val level: ArtistLevel,
)

/** Сосед по карте исполнителей (только ПК; на телефоне список пуст). */
data class AroundCandidate(val name: String, val from: String)

/** Подписка для ленты новинок: ref исполнителя и имя. */
data class SavedArtist(val ref: String, val name: String)

/** Сырьё оттенков: артисты и связи между ними. */
data class TasteSource(val artists: List<ShadeArtist>, val edges: List<ShadeEdge>)

object TasteShades {
    const val MAX_SHADES = 12
    const val MIN_SHARE = 0.01
    const val MIN_PLAYS = 10
    const val HINTS_MAX = 3
    const val HINT_HIDE_MS = 30L * 86_400_000
    const val HINT_RECENT = 3
    const val HINT_SKIPS = 3
    const val RELEASE_MIN_SHARE = 2
    private const val LABEL_ROUNDS = 10
    private const val EPS = 1e-9
    private const val NAMED_IN_SMALL = 3
    private const val NAMED_IN_BIG = 2
    private const val COLLAGE_MAX = 4

    /** Порядок: прослушивания, лайки, ключ — как на ПК. */
    val order: Comparator<ShadeArtist> = Comparator { a, b ->
        when {
            a.plays != b.plays -> b.plays.compareTo(a.plays)
            a.liked != b.liked -> b.liked.compareTo(a.liked)
            else -> a.key.compareTo(b.key)
        }
    }

    fun before(a: ShadeArtist, b: ShadeArtist): Boolean = order.compare(a, b) < 0

    /** Группы артистов распространением меток по связям; без связей — своя группа. Сначала самые слушаемые. */
    fun groups(artists: List<ShadeArtist>, edges: List<ShadeEdge>): List<List<String>> {
        val sorted = artists.sortedWith(order)
        val label = HashMap<String, Int>()
        sorted.forEachIndexed { i, a -> label[a.key] = i }
        // порядок соседей важен для равных весов — LinkedHashMap держит порядок появления, как Map в TS
        val adj = HashMap<String, LinkedHashMap<String, Double>>()
        for (e in edges) {
            if (e.a == e.b || e.a !in label || e.b !in label || e.w <= 0) continue
            for ((x, y) in listOf(e.a to e.b, e.b to e.a)) {
                val row = adj.getOrPut(x) { LinkedHashMap() }
                row[y] = (row[y] ?: 0.0) + e.w
            }
        }
        for (round in 0 until LABEL_ROUNDS) {
            var moved = false
            for (a in sorted) {
                val nb = adj[a.key]?.takeIf { it.isNotEmpty() } ?: continue
                val score = LinkedHashMap<Int, Double>()
                for ((k, w) in nb) {
                    val l = label.getValue(k)
                    score[l] = (score[l] ?: 0.0) + w
                }
                var best = label.getValue(a.key)
                var bestScore = score[best] ?: 0.0
                for ((l, s) in score) {
                    if (s > bestScore + EPS || (abs(s - bestScore) <= EPS && l < best)) {
                        best = l
                        bestScore = s
                    }
                }
                if (best != label[a.key]) {
                    label[a.key] = best
                    moved = true
                }
            }
            if (!moved) break
        }
        val out = ArrayList<MutableList<String>>()
        val index = HashMap<Int, Int>()
        sorted.forEachIndexed { i, a ->
            val l = if (adj[a.key]?.isNotEmpty() == true) label.getValue(a.key) else -1 - i
            val at = index[l]
            if (at != null) {
                out[at].add(a.key)
            } else {
                index[l] = out.size
                out.add(mutableListOf(a.key))
            }
        }
        return out
    }

    /** Коллаж: первая обложка каждого, потом вторые… — до [max], без повторов. */
    fun covers(members: List<ShadeArtist>, max: Int = COLLAGE_MAX): List<String> {
        val out = ArrayList<String>()
        val depth = members.maxOfOrNull { it.covers.size } ?: 0
        var i = 0
        while (i < depth && out.size < max) {
            for (m in members) {
                if (i >= m.covers.size) continue
                val c = m.covers[i]
                if (c.isNotEmpty() && c !in out) out.add(c)
                if (out.size >= max) break
            }
            i++
        }
        return out
    }

    /** Уровень строгого большинства («Средне» — без уровня), иначе `null`. */
    fun level(keys: List<String>, prefs: Map<String, ArtistPref>): ShadeLevel? {
        if (keys.isEmpty()) return null
        val count = HashMap<ShadeLevel, Int>()
        for (k in keys) {
            val l = when (prefs[k]?.level) {
                ArtistLevel.More -> ShadeLevel.More
                ArtistLevel.Less -> ShadeLevel.Less
                ArtistLevel.Never -> ShadeLevel.Never
                null -> ShadeLevel.Mid
            }
            count[l] = (count[l] ?: 0) + 1
        }
        return ShadeLevel.entries.firstOrNull { (count[it] ?: 0) * 2 > keys.size }
    }

    private class Group(val members: List<ShadeArtist>, val plays: Int)

    fun view(artists: List<ShadeArtist>, edges: List<ShadeEdge>, prefs: Map<String, ArtistPref>): TasteView {
        val pool = artists.filter { it.key.isNotEmpty() && (it.plays > 0 || it.liked > 0) }
        val byKey = LinkedHashMap<String, ShadeArtist>()
        for (a in pool) byKey.putIfAbsent(a.key, a)
        val total = pool.sumOf { it.plays }
        if (total <= 0) return TasteView(emptyList(), null, 0)
        val gs = groups(pool, edges).map { keys ->
            val members = keys.mapNotNull { byKey[it] }.sortedWith(order)
            Group(members, members.sumOf { it.plays })
        }.sortedWith { a, b -> if (a.plays != b.plays) b.plays.compareTo(a.plays) else a.members[0].key.compareTo(b.members[0].key) }
        val shades = ArrayList<Shade>()
        var restPlays = 0
        var restCount = 0
        for (g in gs) {
            if (shades.size >= MAX_SHADES || g.plays.toDouble() / total < MIN_SHARE) {
                restPlays += g.plays
                restCount += g.members.size
                continue
            }
            val keys = g.members.map { it.key }
            val named = if (g.members.size <= NAMED_IN_SMALL) g.members.size else NAMED_IN_BIG
            shades.add(
                Shade(
                    id = "shade:${keys[0]}",
                    keys = keys,
                    names = g.members.take(named).map { it.name },
                    more = g.members.size - named,
                    share = percent(g.plays, total),
                    plays = g.plays,
                    covers = covers(g.members),
                    level = level(keys, prefs),
                ),
            )
        }
        return TasteView(shades, if (restCount > 0) ShadeRest(percent(restPlays, total), restCount) else null, total)
    }

    /** `Math.round` из JS: половина — вверх. */
    fun percent(part: Int, total: Int): Int = floor(100.0 * part / total + 0.5).toInt()

    fun with(prefs: Map<String, ArtistPref>, names: List<String>, level: ShadeLevel): Map<String, ArtistPref> =
        names.fold(prefs) { acc, name -> ArtistPrefs.with(acc, name, level.artistLevel) }

    // MARK: подсказки

    fun hints(
        artists: List<ShadeArtist>,
        prefs: Map<String, ArtistPref>,
        around: List<AroundCandidate>,
        hidden: Map<String, Long>,
        now: Long,
    ): List<TasteHint> {
        fun shown(id: String) = hidden[id]?.let { now - it >= HINT_HIDE_MS } ?: true
        fun free(key: String) = prefs[key] == null
        val byKey = LinkedHashMap<String, ShadeArtist>()
        for (a in artists) byKey.putIfAbsent(a.key, a)
        val listening = artists.filter { it.recent >= HINT_RECENT && free(it.key) }
            .sortedWith { a, b -> if (a.recent != b.recent) b.recent.compareTo(a.recent) else order.compare(a, b) }
            .map { TasteHint("listening:${it.key}", TasteHintKind.Listening, it.key, it.name, level = ArtistLevel.More) }
        val near = around.map { it to ArtistPrefs.key(it.name) }
            .filter { (_, key) -> key.isNotEmpty() && free(key) && (byKey[key]?.plays ?: 0) <= 1 }
            .map { (c, key) -> TasteHint("around:$key", TasteHintKind.Around, key, c.name, c.from, ArtistLevel.More) }
        val skips = artists.filter {
            it.skips >= HINT_SKIPS && it.skips >= it.plays &&
                prefs[it.key]?.level != ArtistLevel.Less && prefs[it.key]?.level != ArtistLevel.Never
        }
            .sortedWith { a, b -> if (a.skips != b.skips) b.skips.compareTo(a.skips) else order.compare(a, b) }
            .map { TasteHint("skips:${it.key}", TasteHintKind.Skips, it.key, it.name, level = ArtistLevel.Less) }
        val lists = listOf(listening, near, skips).map { list -> list.filter { shown(it.id) } }
        val out = ArrayList<TasteHint>()
        val seen = HashSet<String>()
        var i = 0
        while (out.size < HINTS_MAX && lists.any { i < it.size }) {
            for (l in lists) {
                if (i < l.size && out.size < HINTS_MAX && seen.add(l[i].key)) out.add(l[i])
            }
            i++
        }
        return out
    }

    fun hide(hidden: Map<String, Long>, id: String, now: Long): Map<String, Long> {
        val out = LinkedHashMap(hidden.filterValues { now - it < HINT_HIDE_MS })
        out[id] = now
        return out
    }

    // MARK: новинки

    /**
     * Ссылки исполнителей для ленты новинок (ПК `store/taste.rs` `release_artist_refs_for`): подписки, кроме «Реже» /
     * «Никогда», потом артисты из [allow] по трекам ([tracks] — сначала самые слушаемые), по одной ссылке на артиста.
     */
    fun releaseRefs(saved: List<SavedArtist>, tracks: List<Track>, allow: Set<String>, block: Set<String>, limit: Int): List<String> {
        val out = ArrayList<String>()
        val keys = HashSet<String>()
        for (a in saved) {
            val k = ArtistPrefs.key(a.name)
            if (k !in block && a.ref !in out) {
                keys.add(k)
                out.add(a.ref)
            }
        }
        for (track in tracks) {
            for (a in track.artists) {
                val k = ArtistPrefs.key(a.name)
                if (k !in allow || k in block || k in keys || !a.ref.contains(":")) continue
                keys.add(k)
                out.add(a.ref)
            }
            if (out.size >= limit) break
        }
        return out.take(limit)
    }

    /** Подписки + артисты оттенков с долей ≥ 2 % + «Чаще»; «Реже» и «Никогда» — никогда. */
    fun releaseKeys(view: TasteView, prefs: Map<String, ArtistPref>, follows: List<String>): Set<String> {
        val out = LinkedHashSet(follows.map(ArtistPrefs::key))
        for (s in view.shades) if (s.share >= RELEASE_MIN_SHARE) out.addAll(s.keys)
        for ((k, p) in prefs) if (p.level == ArtistLevel.More) out.add(k)
        for ((k, p) in prefs) if (p.level == ArtistLevel.Less || p.level == ArtistLevel.Never) out.remove(k)
        out.remove("")
        return out
    }
}

/** Закрытые подсказки «Может, чаще?» — только на этом телефоне (на ПК — локальная настройка `wave.taste_hidden`). */
object TasteHidden {
    /** Ключ в `SharedPreferences` (iOS — `sonar.taste.hidden` в `UserDefaults`). */
    const val KEY = "sonar.taste.hidden"
    private val serializer = MapSerializer(String.serializer(), Long.serializer())

    fun decode(raw: String?): Map<String, Long> {
        if (raw.isNullOrBlank()) return emptyMap()
        return try {
            SonarJson.decodeFromString(serializer, raw)
        } catch (_: IllegalArgumentException) {
            emptyMap()
        }
    }

    fun encode(map: Map<String, Long>): String = SonarJson.encodeToString(serializer, map)
}

/**
 * Сырьё оттенков из журнала телефона: прослушивания (`PlayLog`), Любимые, пропуски волны (`PlaySignal.Kind.Skip` с весом ≥ 1 —
 * ранний пропуск, как −1 у `wave::reward`), связи соавторов — общие треки.
 */
object TasteSources {
    const val WINDOW_DAYS = 90L
    const val RECENT_DAYS = 14L
    private const val DAY_MS = 86_400_000L
    private const val COVERS_PER_ARTIST = 4
    private const val SKIP_MIN_WEIGHT = 1.0

    private class Acc(val name: String) {
        var plays = 0
        var recent = 0
        var liked = 0
        var skips = 0
    }

    /** Имена соавторов трека без повторов (без учёта регистра); нет списка — главный артист строкой. */
    private fun names(track: Track?, fallback: String): List<String> {
        val out = ArrayList<String>()
        for (a in track?.artists.orEmpty()) {
            val n = a.name.trim()
            if (n.isNotEmpty() && out.none { it.lowercase() == n.lowercase() }) out.add(n)
        }
        if (out.isEmpty()) {
            val n = (track?.artist ?: fallback).trim()
            if (n.isNotEmpty()) out.add(n)
        }
        return out
    }

    /** [now] — миллисекунды Unix; [tracks] — карточки журнала по ref (`PlayLog.tracks`). */
    fun build(rows: List<PlayRow>, tracks: Map<String, Track>, liked: List<Track>, signals: List<PlaySignal>, now: Long): TasteSource {
        val since = now - WINDOW_DAYS * DAY_MS
        val recentSince = now - RECENT_DAYS * DAY_MS
        val acc = HashMap<String, Acc>()
        val coverCount = HashMap<String, HashMap<String, Int>>()
        val pairs = HashMap<Pair<String, String>, MutableSet<String>>()

        fun touch(list: List<String>, cover: String?, ref: String, change: (Acc) -> Unit) {
            val keys = list.map(ArtistPrefs::key)
            list.zip(keys).forEach { (name, key) ->
                change(acc.getOrPut(key) { Acc(name) })
                if (!cover.isNullOrEmpty()) {
                    val counts = coverCount.getOrPut(key) { HashMap() }
                    counts[cover] = (counts[cover] ?: 0) + 1
                }
            }
            for (i in keys.indices) {
                for (j in i + 1 until keys.size) {
                    val pair = if (keys[i] < keys[j]) keys[i] to keys[j] else keys[j] to keys[i]
                    pairs.getOrPut(pair) { HashSet() }.add(ref)
                }
            }
        }

        for (row in rows) {
            if (row.excluded || row.at < since) continue
            val track = tracks[row.ref]
            val fresh = row.at >= recentSince
            touch(names(track, row.artist), track?.coverUrl, row.ref) {
                it.plays += 1
                if (fresh) it.recent += 1
            }
        }
        for (track in liked) touch(names(track, track.artist), track.coverUrl, track.ref) { it.liked += 1 }
        for (s in signals) {
            if (s.kind != PlaySignal.Kind.Skip || s.weight < SKIP_MIN_WEIGHT || s.at < since) continue
            val key = s.artists.firstOrNull()?.let(ArtistPrefs::key)?.takeIf { it.isNotEmpty() } ?: continue
            // в сигнале — ключи (нижний регистр); имя как на экране — из карточки трека, если она есть
            val shown = names(tracks[s.ref], "").firstOrNull { ArtistPrefs.key(it) == key } ?: key
            acc.getOrPut(key) { Acc(shown) }.skips += 1
        }
        val artists = acc.map { (key, a) ->
            val covers = (coverCount[key] ?: emptyMap()).entries
                .sortedWith { x, y -> if (x.value != y.value) y.value.compareTo(x.value) else x.key.compareTo(y.key) }
                .take(COVERS_PER_ARTIST).map { it.key }
            ShadeArtist(key, a.name, a.plays, a.recent, a.liked, a.skips, covers)
        }.sortedWith { x, y -> if (x.plays != y.plays) y.plays.compareTo(x.plays) else x.key.compareTo(y.key) }
        val edges = pairs.map { (pair, refs) -> ShadeEdge(pair.first, pair.second, refs.size.toDouble()) }
            .sortedWith { x, y -> if (x.a != y.a) x.a.compareTo(y.a) else x.b.compareTo(y.b) }
        return TasteSource(artists, edges)
    }
}

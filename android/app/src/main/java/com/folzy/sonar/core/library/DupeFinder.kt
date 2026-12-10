package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.TrackMatch
import com.folzy.sonar.core.storage.PlaylistMath
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.text.TrackText

// Поиск дублей в Любимых и своих плейлистах — без сети, по сохранённым метаданным. Порт `ios/Sonar/Core/Library/DupeFinder.swift`
// и `DupePick` из `ios/Sonar/Features/Library/DupesSheet.swift` (на ПК — `windows/src-tauri/src/dupes/mod.rs` и `windows/src/lib/dupes.ts`).
// **Менять во всех местах: iOS, Windows, Android.**
// Дубли: тот же ref ещё раз; тот же трек из другого сервиса и почти то же название того же исполнителя с длительностью ±3 с
// (`TrackMatch`: «версии» — remix, live, sped up… — должны совпасть). Строже, чем `TrackMatch`: числа в названии совпадают
// («Part 1» ≠ «Part 2»), а если длительность одного из треков неизвестна — название без мусора совпадает целиком.
// Кого оставить: доступный > лучше звук (`ServiceRegistry.qualityOrder`) > добавлен раньше > выше в списке.

/** Группа дублей: первым — кого оставить по умолчанию, остальные — по порядку списка. */
data class DupeGroup(
    val tracks: List<Track>,
    /** Места треков в исходном списке — в том же порядке, что [tracks] (первое — место оставляемого). */
    val indices: List<Int>,
) {
    val keep: Track get() = tracks[0]

    /** Лишние — все, кроме оставляемого. */
    val extra: List<Track> get() = tracks.drop(1)
}

object DupeFinder {
    private val number = Regex("""\p{Nd}+""")

    /** Трек с заранее посчитанным: что искать, название и числа для строгой сверки. */
    private class Entry(val track: Track) {
        val match: TrackMatch = TrackMatch.from(track)
        val titleKey: String = TrackText.norm(match.titles.firstOrNull() ?: TrackText.cleanTitle(track.title))
        val numbers: List<String> = number.findAll(titleKey).map { it.value.trimStart('0') }.toList()

        /** Имена исполнителей: общее имя — необходимое условие совпадения. */
        val artistKeys: Set<String>
            get() {
                val names = match.artists.flatMap { TrackMatch.artistNames(it) } +
                    track.artists.map { TrackText.norm(it.name) } +
                    TrackMatch.artistNames(track.artist)
                return names.filter { it.isNotEmpty() }.toSet()
            }
    }

    /**
     * Группы дублей по порядку списка (по первому треку группы); треки без пары не попадают. [newestFirst] — список идёт
     * от новых к старым (Любимые): «добавлен раньше» — тот, что ниже.
     */
    fun groups(tracks: List<Track>, newestFirst: Boolean): List<DupeGroup> {
        val entries = tracks.map(::Entry)
        val sets = DisjointSets(entries.size)
        val byRef = HashMap<String, MutableList<Int>>()
        val byArtist = HashMap<String, MutableList<Int>>()
        for ((i, entry) in entries.withIndex()) {
            byRef.getOrPut(entry.track.ref) { mutableListOf() } += i
            for (key in entry.artistKeys) byArtist.getOrPut(key) { mutableListOf() } += i
        }
        for (same in byRef.values) for (i in same.drop(1)) sets.join(same[0], i)
        for (bucket in byArtist.values) if (bucket.size > 1) scan(bucket, entries, sets)

        val members = sortedMapOf<Int, MutableList<Int>>()
        for (i in entries.indices) members.getOrPut(sets.root(i)) { mutableListOf() } += i
        return members.values.filter { it.size > 1 }.map { group(it, tracks, newestFirst) }
    }

    /** Один ли это трек (см. описание). */
    private fun twins(a: Entry, b: Entry): Boolean {
        if (a.track.ref == b.track.ref) return true
        if (a.numbers != b.numbers) return false
        if ((a.track.durationMs <= 0 || b.track.durationMs <= 0) && a.titleKey != b.titleKey) return false
        return a.match.score(b.track, reuploads = b.track.service == Service.Soundcloud) != null ||
            b.match.score(a.track, reuploads = a.track.service == Service.Soundcloud) != null
    }

    /**
     * Пары внутри «корзины» одного исполнителя: с известной длительностью — соседи в окне ±3 с, с неизвестной — со всеми.
     */
    private fun scan(bucket: List<Int>, entries: List<Entry>, sets: DisjointSets) {
        val known = bucket.filter { entries[it].track.durationMs > 0 }.sortedBy { entries[it].track.durationMs }
        val unknown = bucket.filter { entries[it].track.durationMs <= 0 }
        for ((pos, a) in known.withIndex()) {
            for (b in known.subList(pos + 1, known.size)) {
                if (entries[b].track.durationMs - entries[a].track.durationMs > TrackMatch.MAX_DURATION_DIFF_MS) break
                check(a, b, entries, sets)
            }
        }
        for (u in unknown) for (b in bucket) check(u, b, entries, sets)
    }

    private fun check(a: Int, b: Int, entries: List<Entry>, sets: DisjointSets) {
        if (a == b || sets.root(a) == sets.root(b) || !twins(entries[a], entries[b])) return
        sets.join(a, b)
    }

    /** Группа из индексов по порядку списка: лучший — первым. */
    private fun group(indices: List<Int>, tracks: List<Track>, newestFirst: Boolean): DupeGroup {
        val order = compareBy<Int>(
            { if (tracks[it].available) 0 else 1 },
            { ServiceRegistry.qualityRank(tracks[it].ref) },
            { if (newestFirst) -it else it },
        )
        val best = indices.minWithOrNull(order) ?: indices[0]
        val ordered = listOf(best) + indices.filter { it != best }
        return DupeGroup(ordered.map { tracks[it] }, ordered)
    }
}

/** Непересекающиеся множества: дубль дубля — тоже дубль. Корень — меньший индекс (место в списке). */
private class DisjointSets(count: Int) {
    private val parent = IntArray(count) { it }

    fun root(index: Int): Int {
        var i = index
        while (parent[i] != i) {
            parent[i] = parent[parent[i]]
            i = parent[i]
        }
        return i
    }

    fun join(a: Int, b: Int) {
        val ra = root(a)
        val rb = root(b)
        if (ra != rb) parent[maxOf(ra, rb)] = minOf(ra, rb)
    }
}

/** Трек группы дублей вместе с местом в списке: убирать надо одну копию, а не все с тем же ref. */
data class DupeItem(val index: Int, val track: Track)

/** Группа дублей с местами. Первым — кого оставить по умолчанию, остальные — по порядку списка. */
data class DupeSpotGroup(val items: List<DupeItem>) {
    /** Ключ группы: место первого трека. */
    val id: Int get() = items.firstOrNull()?.index ?: -1
    val keeper: DupeItem? get() = items.firstOrNull()
}

/** Почему трек считается дублем (как `DupeReason` на iPhone и ПК). */
enum class DupeReason { Same, Service, Similar }

/** Почему по умолчанию остаётся первый трек группы (как `KeepReason` на ПК). */
enum class DupeKeepReason { Available, Quality, Earlier }

/**
 * Отметки «Найти дубли» без интерфейса — порт `DupePick` (iPhone) и `windows/src/lib/dupes.ts`. Отмечены места в списке
 * ([DupeItem.index]) — то, что уберётся. Сами группы и кого оставить решает [DupeFinder].
 */
object DupePick {
    /**
     * Группы дублей с местами. Порядок и состав — как у [DupeFinder.groups]; место каждого трека — то, на котором его нашёл
     * [DupeFinder] (при одинаковом ref оставляется верхняя копия, а в Любимых, [newestFirst], — нижняя, добавленная раньше).
     */
    fun groups(tracks: List<Track>, newestFirst: Boolean = false): List<DupeSpotGroup> =
        DupeFinder.groups(tracks, newestFirst)
            .map { group -> DupeSpotGroup(group.indices.zip(group.tracks) { index, track -> DupeItem(index, track) }) }
            .filter { it.items.size > 1 }

    /** По умолчанию отмечены все, кроме первого трека каждой группы. */
    fun initialMarks(groups: List<DupeSpotGroup>): Set<Int> = groups.flatMap { group -> group.items.drop(1).map { it.index } }.toSet()

    /** Сколько треков группы остаётся. */
    fun kept(group: DupeSpotGroup, marks: Set<Int>): Int = group.items.count { it.index !in marks }

    /** Переключить отметку. Последний оставленный трек группы отметить нельзя — набор не меняется. */
    fun toggled(marks: Set<Int>, group: DupeSpotGroup, index: Int): Set<Int> {
        if (group.items.none { it.index == index }) return marks
        if (index in marks) return marks - index
        if (kept(group, marks) <= 1) return marks
        return marks + index
    }

    /** Оставить в группе только этот трек, остальные — к удалению. */
    fun keepingOnly(marks: Set<Int>, group: DupeSpotGroup, index: Int): Set<Int> {
        if (group.items.none { it.index == index }) return marks
        val others = group.items.map { it.index }.filter { it != index }
        return marks - index + others
    }

    /** Что убрать: отмеченные места по возрастанию, только те, что есть в группах. */
    fun spots(groups: List<DupeSpotGroup>, marks: Set<Int>): List<PlaylistSpot> =
        groups.flatMap { it.items }
            .filter { it.index in marks }
            .sortedBy { it.index }
            .map { PlaylistSpot(it.index, it.track) }

    /** Сколько треков лишние во всех группах. */
    fun extraCount(groups: List<DupeSpotGroup>): Int = groups.sumOf { maxOf(0, it.items.size - 1) }

    fun reason(item: Track, keeper: Track): DupeReason {
        if (item.ref == keeper.ref) return DupeReason.Same
        return if (ServiceRegistry.serviceOf(item.ref) != ServiceRegistry.serviceOf(keeper.ref)) DupeReason.Service else DupeReason.Similar
    }

    fun keeperReason(group: DupeSpotGroup): DupeKeepReason {
        val keeper = group.items.firstOrNull()?.track ?: return DupeKeepReason.Earlier
        val rest = group.items.drop(1).map { it.track }
        if (keeper.available && rest.any { !it.available }) return DupeKeepReason.Available
        val service = ServiceRegistry.serviceOf(keeper.ref)
        return if (rest.all { ServiceRegistry.serviceOf(it.ref) == service }) DupeKeepReason.Earlier else DupeKeepReason.Quality
    }
}

/** «Убрать отмеченные» без интерфейса: окно массового удаления открывается, только если есть что убирать (`DupesSource.remove` на iPhone). */
object DupeRemoval {
    /**
     * Убирает [spots] из [current] через [remove] и возвращает убранное. [allowMassDelete] вызывается до удаления и только
     * с числом мест, которые ещё совпадают со списком: пусто (список успел поменяться) — не зовётся, [remove] тоже.
     */
    fun run(
        spots: List<PlaylistSpot>,
        current: List<Track>,
        allowMassDelete: (count: Int) -> Unit,
        remove: (List<PlaylistSpot>) -> List<PlaylistSpot>,
    ): List<PlaylistSpot> {
        val real = PlaylistMath.removing(spots, current).removed
        if (real.isEmpty()) return emptyList()
        allowMassDelete(real.size)
        return remove(spots)
    }
}

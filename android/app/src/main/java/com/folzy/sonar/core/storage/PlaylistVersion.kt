package com.folzy.sonar.core.storage

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.sync.PlaylistOrder
import kotlinx.serialization.Serializable

internal enum class VersionKind { Manual, BeforeSync, Conflict, BeforeRestore }

/** Локальные снимки при синхронизации. Manual и BeforeRestore остаются для чтения старых файлов. */
@Serializable
internal data class PlaylistVersion(
    val kind: VersionKind,
    val stamp: Long,
    val name: String,
    val tracks: List<Track>,
    val ids: List<String>,
) {
    fun valid() = tracks.size == ids.size && ids.none { it.isBlank() } && ids.toSet().size == ids.size
    fun matches(list: SonarPlaylist, current: List<String>) = name == list.name && tracks == list.tracks && ids == current
}

@Serializable
internal data class PlaylistHistory(
    val profile: String?,
    val ids: List<String>,
    val versions: List<PlaylistVersion> = emptyList(),
    val retired: Set<String> = emptySet(),
    // У подтверждённых повторов идентификатор нужен синку и после отмены импорта.
    val importedRepeats: Boolean = false,
) {
    /** Освобождённый номер повтора не присваиваем новому вхождению. Явный откат возвращает исходный id. */
    fun withIds(next: List<String>): PlaylistHistory {
        if (next == ids) return this
        val active = next.toHashSet()
        val bases = next.mapTo(HashSet()) { it.substringBeforeLast("_r") }
        val reserved = (retired + ids).filterTo(hashSetOf()) { it !in active && it.substringBeforeLast("_r") in bases }
        return copy(ids = next, retired = reserved)
    }

    fun adding(next: PlaylistVersion): PlaylistHistory {
        val keep = versions.filterNot {
            it.kind == next.kind && (next.kind != VersionKind.Manual ||
                (it.name == next.name && it.ids == next.ids && it.tracks == next.tracks))
        }
        return copy(versions = listOf(next) + keep)
    }
}

/** У старых локальных списков нет идентификаторов. Та же нумерация, что у первого снимка синхронизации. */
internal fun SonarPlaylist.entryIds(known: List<String?> = emptyList(), retired: Set<String> = emptySet()): List<String> {
    val used = known.filterNotNullTo(HashSet())
    used.addAll(retired)
    val next = mutableMapOf<String, Int>()
    return tracks.mapIndexed { i, track ->
        known.getOrNull(i) ?: run {
            val base = PlaylistOrder.itemId(id, track.ref)
            var candidate = base
            var number = next[base] ?: 2
            while (!used.add(candidate)) candidate = "${base}_r${number++}"
            next[base] = number
            candidate
        }
    }
}

internal fun PlaylistHistory.afterEdit(before: SonarPlaylist, after: SonarPlaylist): PlaylistHistory {
    if (before.tracks == after.tracks) return this
    val byRef = mutableMapOf<String, ArrayDeque<String>>()
    for ((i, track) in before.tracks.withIndex()) byRef.getOrPut(track.ref) { ArrayDeque() }.addLast(ids[i])
    return withIds(after.entryIds(after.tracks.map { byRef[it.ref]?.removeFirstOrNull() }, retired))
}

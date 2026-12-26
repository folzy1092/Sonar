package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.Track

/** Сверка по ref в сохранённом порядке. Те же правила в playlist-compare.ts и PlaylistCompare.swift. */
internal class PlaylistCompare(first: Input, second: Input, repeats: Boolean) {
    data class Input(val name: String, val tracks: List<Track>, val limited: Boolean) {
        fun admitted(): List<Track> = if (limited) tracks.take(FREE_ROWS) else tracks
    }

    enum class Group(val title: String) {
        Common("Общие треки"), First("Только в первом"), Second("Только во втором"), Both("Оба целиком"),
    }

    val excluded: Int
    private val rows = Group.entries.associateWith { mutableListOf<Track>() }
    operator fun get(group: Group): List<Track> = rows.getValue(group)

    init {
        val a = first.admitted()
        val b = second.admitted()
        excluded = first.tracks.size + second.tracks.size - a.size - b.size
        val left = a.mapTo(HashSet()) { it.ref }
        val right = b.mapTo(HashSet()) { it.ref }
        val seen = HashSet<String>()
        for (track in a) {
            if (!repeats && !seen.add(track.ref)) continue
            rows.getValue(Group.Both).add(track)
            rows.getValue(if (track.ref in right) Group.Common else Group.First).add(track)
        }
        for (track in b) {
            if (!repeats && !seen.add(track.ref)) continue
            rows.getValue(Group.Both).add(track)
            if (track.ref !in left) rows.getValue(Group.Second).add(track)
        }
    }

    companion object {
        const val FREE_ROWS = 500
    }
}

package com.folzy.sonar.core.importer

import com.folzy.sonar.core.model.Track

/** Один и тот же отбор используется в отчёте, в экранном предпросмотре и при создании плейлиста. */
internal data class ImportRows(val tracks: List<Track>, val repeats: Map<Int, Int>)

internal fun ImportState.rows(): ImportRows {
    val first = HashMap<String, Int>()
    val tracks = ArrayList<Track>()
    val repeats = HashMap<Int, Int>()
    for (index in this.tracks.indices) {
        val track = selectedStep(index)?.track ?: continue
        val previous = first.putIfAbsent(track.ref, index)
        if (previous == null) tracks.add(track) else repeats[index] = previous
    }
    return ImportRows(tracks, repeats)
}

/** В файл попадают только номера, статус автомата и флаг ручной замены. */
internal fun ImportState.reportCsv(): String {
    val repeats = rows().repeats
    return buildString {
        append("row,automatic,manual,repeat_of\r\n")
        for (index in tracks.indices) {
            val status = when (steps.getOrNull(index)?.status) {
                ImportStatus.Kept -> "kept"
                ImportStatus.Found -> "found"
                ImportStatus.Missing -> "missing"
                null -> "unchecked"
            }
            append(index + 1).append(',').append(status).append(',')
            append(if (index in choices) 1 else 0).append(',')
            repeats[index]?.let { append(it + 1) }
            append("\r\n")
        }
    }
}

/** Границы хранятся от нуля, end — за последней видимой строкой. */
internal data class ImportPage(val start: Int, val end: Int, val total: Int) {
    companion object {
        const val SIZE = 50

        fun at(total: Int, offset: Int): ImportPage {
            val count = total.coerceAtLeast(0)
            val start = (offset.coerceIn(0, maxOf(0, count - 1)) / SIZE) * SIZE
            return ImportPage(start, start + minOf(SIZE, count - start), count)
        }
    }
}

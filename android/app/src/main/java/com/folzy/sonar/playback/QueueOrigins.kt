package com.folzy.sonar.playback

import com.folzy.sonar.core.model.RefKind
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import kotlinx.serialization.Serializable

/** Номер до перемешивания и обрезки окна снимка. Никогда не записываем URL. */
@Serializable
data class AlbumOrigin(val album: String, val row: Int, val total: Int, val ref: String) {
    fun matches(track: Track): Boolean {
        if (row !in 0 until total || ref != track.ref || !identifier.matches(album) || !identifier.matches(ref)) return false
        val source = ServiceRegistry.parse(album) ?: return false
        val song = ServiceRegistry.parse(ref) ?: return false
        return source.kind == RefKind.Album && song.kind == RefKind.Track && source.info == song.info && source.info.implemented
    }

    companion object {
        private val identifier = Regex("[a-z]+:[A-Za-z0-9_-]{1,256}")
        internal fun origins(album: String, tracks: List<Track>, rows: List<Int>): QueueOrigins {
            val entries = rows.mapIndexedNotNull { i, row ->
                val track = tracks.getOrNull(row) ?: return@mapIndexedNotNull null
                val origin = AlbumOrigin(album, row, tracks.size, track.ref)
                if (origin.matches(track)) i to origin else null
            }
            return QueueOrigins(albums = entries.toMap())
        }
    }
}

/** Источник конкретного вхождения в items. Один ref может быть в обоих наборах на разных позициях. */
data class QueueOrigins(
    val manual: Set<Int> = emptySet(),
    val automatic: Set<Int> = emptySet(),
    val playlists: Map<Int, PlaylistOrigin> = emptyMap(),
    val tail: PlaylistTail? = null,
    val albums: Map<Int, AlbumOrigin> = emptyMap(),
    val pinned: Set<Int> = emptySet(),
    /** Эфемерные вхождения запуска сборщика. Другая очередь с тем же заголовком не продолжает карту. */
    val setRows: Map<Int, com.folzy.sonar.playback.blend.SetOccurrence> = emptyMap(),
    /** Подмножество automatic только от обычного автопродолжения. Волна и темп сюда не попадают. */
    val similar: Set<Int> = emptySet(),
) {
    fun remap(index: (Int) -> Int?): QueueOrigins {
        if (manual.isEmpty() && automatic.isEmpty() && playlists.isEmpty() && albums.isEmpty() && pinned.isEmpty() && setRows.isEmpty()) return this
        return copy(
            manual = manual.mapNotNullTo(hashSetOf(), index),
            setRows = setRows.mapNotNull { (i, origin) -> index(i)?.let { it to origin } }.toMap(),
            pinned = pinned.mapNotNullTo(hashSetOf(), index),
            automatic = automatic.mapNotNullTo(hashSetOf(), index),
            similar = similar.mapNotNullTo(hashSetOf(), index),
            albums = albums.mapNotNull { (i, origin) -> index(i)?.let { it to origin } }.toMap(),
            playlists = playlists.mapNotNull { (i, origin) -> index(i)?.let { it to origin } }.toMap(),
        )
    }

    /** Для экрана нужны позиции в порядке игры, а не номера в исходном списке. */
    fun inOrder(order: List<Int>): QueueOrigins {
        if (manual.isEmpty() && automatic.isEmpty() && playlists.isEmpty() && albums.isEmpty() && pinned.isEmpty() && setRows.isEmpty()) return this
        val positions = HashMap<Int, Int>(order.size)
        order.forEachIndexed { pos, item -> positions[item] = pos }
        return remap(positions::get)
    }

    /** При перестроении рекомендаций прошлое и ручные вставки остаются на месте. */
    fun waveTail(order: List<Int>, pos: Int, keep: Int): List<Int> =
        order.drop(maxOf(pos + 1, keep, 0)).filterNot { it in manual || it in pinned }
}

package com.folzy.sonar.features.library

import com.folzy.sonar.core.share.SharedList
import com.folzy.sonar.core.share.SharedSnapshot
import com.folzy.sonar.core.storage.PlaylistStore

/** Чем кончилось «В мои плейлисты» на экране плейлиста по ссылке. */
sealed interface SharedSaved {
    /** Создан свой плейлист [id] с именем [name]. */
    data class Created(val id: String, val name: String) : SharedSaved

    /** Эту ссылку уже сохраняли: [id] — прежняя копия. */
    data class Already(val id: String, val name: String) : SharedSaved
}

/**
 * «В мои плейлисты» для плейлиста по ссылке — порт `SaveToMine.save` iPhone: копия «<название> (копия)» (занято — с номером)
 * с источником `sonar:p/<код>`; эту ссылку уже сохраняли — новую копию молча не плодим ([SharedSaved.Already]), вторая — только
 * по явному «Ещё копия» ([extraCopy], без источника).
 */
object SharedListSave {
    /** Первая копия или «уже есть». `null` — нечего сохранять (пусто) или имя не легло в хранилище. */
    fun save(store: PlaylistStore, snapshot: SharedSnapshot, code: String, copyWord: String): SharedSaved? {
        if (snapshot.tracks.isEmpty()) return null
        store.playlistBySource(SharedList.source(code))?.let { return SharedSaved.Already(it.id, it.name) }
        return create(store, snapshot, copyWord, SharedList.source(code))
    }

    /** «Ещё копия»: простой плейлист без источника — он не заслоняет первую копию. */
    fun extraCopy(store: PlaylistStore, snapshot: SharedSnapshot, copyWord: String): SharedSaved.Created? =
        if (snapshot.tracks.isEmpty()) null else create(store, snapshot, copyWord, sourceRef = null)

    private fun create(store: PlaylistStore, snapshot: SharedSnapshot, copyWord: String, sourceRef: String?): SharedSaved.Created? {
        val name = PlaylistCopy.copyName(snapshot.name, store.playlists.value.map { it.name }, copyWord)
        val id = store.create(name, SharedList.tracks(snapshot), sourceRef) ?: return null
        return SharedSaved.Created(id, store.playlist(id)?.name ?: name)
    }
}

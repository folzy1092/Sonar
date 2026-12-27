package com.folzy.sonar.playback

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineFilter
import com.folzy.sonar.core.storage.PlaylistSelection
import com.folzy.sonar.ui.format.tracksCount

// Дерево, которое Sonar показывает в машине (Android Auto): корень → «Sonar Mix», «Любимые», «Плейлисты», «Недавнее»; внутри —
// треки страницами. Чистая логика без Android: откуда брать списки — `AutoSource`, как это ложится в Media3 и в очередь — `AutoLibrary.kt`.
// На iPhone аналога нет (CarPlay Apple не даёт без разрешения) — зеркал нет.

/** Свой плейлист для дерева: только то, что нужно показать и сыграть. */
internal data class AutoPlaylist(
    val id: String, val name: String, val tracks: List<Track>, val coverUrl: String? = null,
    val selection: PlaylistSelection? = null,
) {
    fun visible(filter: OfflineFilter) = tracks.indices.filter { i ->
        selection?.access?.allowsIndex(i) != false && filter.isAvailable(tracks[i].ref)
    }
}

/** Откуда дерево берёт данные (приложение — `AppAutoSource`, тест — свой). */
internal interface AutoSource {
    val liked: List<Track>
    val playlists: List<AutoPlaylist>
    val recent: List<Track>
    fun current(selection: PlaylistSelection): Boolean = false

    /** Недоступные без сети треки не показываем и не играем в офлайне (`OfflineFilter.all` — ничего не прячет). */
    val filter: OfflineFilter

    /** Офлайн-режим включён: «Sonar Mix» нужна сеть — не показываем; обложек из сети нет. */
    val offline: Boolean
}

/** Один пункт дерева: папка, трек или «Sonar Mix» (играется целиком). */
internal data class AutoNode(
    val id: String,
    val title: String,
    val kind: Kind,
    val subtitle: String? = null,
    val artworkUri: String? = null,
    val durationMs: Long? = null,
) {
    enum class Kind { Folder, Track, Wave }

    val isPlayable: Boolean get() = kind != Kind.Folder
}

/** Что играть, когда в машине выбрали пункт. */
internal sealed interface AutoPlay {
    /** «Sonar Mix»: волна по лайкам в сохранённом режиме. */
    data object Wave : AutoPlay

    /** Очередь из раздела с выбранного трека: [context] — подпись «откуда» в плеере. */
    data class Queue(
        val tracks: List<Track>, val index: Int, val context: String, val valid: (() -> Boolean)? = null,
        val sources: QueueOrigins = QueueOrigins(),
    ) : AutoPlay
}

internal class AutoBrowseTree(private val source: AutoSource) {
    /** Корень. */
    val root: AutoNode = AutoNode(ROOT, "Sonar", AutoNode.Kind.Folder)

    /** Пункт по id; неизвестный (или трек, которого уже нет в разделе) — null. */
    fun node(id: String): AutoNode? {
        if (id == ROOT) return root
        if (id == MIX) return mixNode().takeUnless { source.offline }
        splitTrackId(id)?.let { (folder, key) ->
            val rows = rowsOf(folder) ?: return null
            val index = rows.keys.indexOf(key)
            return rows.tracks.getOrNull(index)?.let { trackNode(folder, key, it) }
        }
        return folderNode(id)
    }

    /**
     * Дети [parentId]: [page] с нуля, по [pageSize] штук. Корень и «Плейлисты» — пункты, остальное — треки. Неизвестный
     * родитель, трек вместо папки, страница за концом — пусто.
     */
    fun children(parentId: String, page: Int, pageSize: Int): List<AutoNode> {
        if (page < 0 || pageSize <= 0) return emptyList()
        val all = allChildren(parentId)
        val from = page.toLong() * pageSize
        if (from >= all.size) return emptyList()
        return all.subList(from.toInt(), minOf(all.size.toLong(), from + pageSize).toInt())
    }

    /** Что играть для [id]: «Sonar Mix» — волна, трек — очередь из его раздела с него. Папка и неизвестное — null. */
    fun playRequest(id: String): AutoPlay? {
        if (id == MIX) return AutoPlay.Wave.takeUnless { source.offline }
        val (folder, key) = splitTrackId(id) ?: return null
        val rows = rowsOf(folder) ?: return null
        val index = rows.keys.indexOf(key)
        if (index < 0) return null
        val valid = rows.selection?.let { selection ->
            { source.current(selection) && (!selection.offline || rows.tracks.all { source.filter.isAvailable(it.ref) }) }
        }
        val origins = rows.selection?.let { it.queueOrigins(rows.indices, it.visible(source.filter.isAvailable)) }
        return AutoPlay.Queue(rows.tracks, index, rows.selection?.list?.name ?: folderTitle(folder), valid, origins ?: QueueOrigins())
    }

    private fun allChildren(parentId: String): List<AutoNode> = when (parentId) {
        ROOT -> rootChildren()
        PLAYLISTS -> shownPlaylists().map(::playlistNode)
        else -> rowsOf(parentId)?.let { rows ->
            rows.tracks.mapIndexed { i, track -> trackNode(parentId, rows.keys[i], track) }
        }.orEmpty()
    }

    // Пустые разделы в корне не показываем: в машине пустая папка — тупик. «Sonar Mix» собирается из вкуса, а не из списка; офлайн его нет.
    private fun rootChildren(): List<AutoNode> = buildList {
        if (!source.offline) add(mixNode())
        for (id in listOf(LIKED, PLAYLISTS, RECENT)) {
            val node = folderNode(id)
            if (node != null && hasContent(id)) add(node)
        }
    }

    private fun hasContent(id: String): Boolean =
        if (id == PLAYLISTS) shownPlaylists().isNotEmpty() else rowsOf(id)?.tracks?.isNotEmpty() == true

    private fun mixNode() = AutoNode(MIX, t("Sonar Mix"), AutoNode.Kind.Wave)

    private fun folderNode(id: String): AutoNode? = when {
        id == LIKED || id == PLAYLISTS || id == RECENT -> AutoNode(id, folderTitle(id), AutoNode.Kind.Folder)
        id.startsWith(PLAYLIST_PREFIX) -> shownPlaylists().firstOrNull { it.id == id.removePrefix(PLAYLIST_PREFIX) }?.let(::playlistNode)
        else -> null
    }

    private fun playlistNode(list: AutoPlaylist): AutoNode = AutoNode(
        id = PLAYLIST_PREFIX + list.id,
        title = list.name,
        kind = AutoNode.Kind.Folder,
        subtitle = tracksCount(list.visible(source.filter).size),
        artworkUri = remoteCover(list.coverUrl),
    )

    private fun trackNode(folder: String, key: String, track: Track): AutoNode = AutoNode(
        id = "$folder$SEPARATOR$key",
        title = track.title,
        kind = AutoNode.Kind.Track,
        subtitle = track.artist,
        artworkUri = remoteCover(track.coverUrl),
        durationMs = track.durationMs.takeIf { it > 0 }?.toLong(),
    )

    // Процесс машины не прочитает file:// из нашего хранилища, а в офлайне сеть обложку не отдаст: только http(s) и только онлайн
    private fun remoteCover(url: String?): String? =
        url?.takeIf { !source.offline && (it.startsWith("https://") || it.startsWith("http://")) }

    private data class Rows(val tracks: List<Track>, val keys: List<String>, val selection: PlaylistSelection?, val indices: List<Int> = emptyList())

    /** Личные плейлисты открываем по ID вхождения, а не первой записи с тем же ref.
     * Отбор по сохранённому порядку идёт до офлайна и разбивки на страницы. */
    private fun rowsOf(folder: String): Rows? {
        if (folder.startsWith(PLAYLIST_PREFIX)) {
            val list = source.playlists.firstOrNull { it.id == folder.removePrefix(PLAYLIST_PREFIX) } ?: return null
            val visible = list.visible(source.filter)
            val selection = list.selection
            val keys = visible.map { index ->
                if (selection == null) list.tracks[index].ref
                else "@${selection.owner}:${selection.access.ids[index]}"
            }
            return Rows(visible.map(list.tracks::get), keys, selection, visible)
        }
        val tracks = source.filter.tracks(when (folder) {
            LIKED -> source.liked
            RECENT -> source.recent
            else -> return null
        })
        return Rows(tracks, tracks.map { it.ref }, null)
    }

    // В офлайне плейлист без доступных треков — тупик, как и пустой раздел.
    private fun shownPlaylists(): List<AutoPlaylist> = source.playlists.filter { it.visible(source.filter).isNotEmpty() }

    private fun folderTitle(folder: String): String = when {
        folder == LIKED -> t("Любимые")
        folder == RECENT -> t("Недавнее")
        folder == PLAYLISTS -> t("Плейлисты")
        else -> source.playlists.firstOrNull { it.id == folder.removePrefix(PLAYLIST_PREFIX) }?.name.orEmpty()
    }

    /** `liked/sc:1` → («liked», «sc:1»); ref режем по первому `/`, в самом ref он может встретиться. */
    private fun splitTrackId(id: String): Pair<String, String>? {
        val at = id.indexOf(SEPARATOR)
        if (at <= 0 || at == id.length - 1) return null
        return id.substring(0, at) to id.substring(at + 1)
    }

    companion object {
        const val ROOT = "root"
        const val MIX = "mix"
        const val LIKED = "liked"
        const val PLAYLISTS = "playlists"
        const val RECENT = "recent"
        const val PLAYLIST_PREFIX = "pl:"
        private const val SEPARATOR = '/'
    }
}

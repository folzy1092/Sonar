package com.folzy.sonar.core.offline

import com.folzy.sonar.core.model.Track
import java.text.Collator
import java.util.Locale

// Порт `ios/Sonar/Core/Offline/OfflineGroups.swift` — альбомы и исполнители в офлайне (`docs/OFFLINE.md` §6.3): не
// каталог сервисов, а группы из того, что играет без сети. Порт ПК `windows/src/lib/offline-groups.ts` — **менять во
// всех местах: ПК, iOS, Android** (ключи, порядок, адрес группы, тесты). Ключ — по именам в нижнем регистре: один и тот
// же альбом из SoundCloud и Яндекса — одна группа.

enum class OfflineGroupKind(val raw: String) {
    Album("album"),
    Artist("artist"),
}

data class OfflineGroup(
    val kind: OfflineGroupKind,
    val key: String,
    val title: String,
    /** Альбом — исполнитель; исполнитель — пусто. */
    val subtitle: String,
    val cover: String?,
    val tracks: List<Track>,
) {
    val id: String get() = OfflineGroups.id(kind, key)
}

object OfflineGroups {
    private const val ID_PREFIX = "offline:"

    private data class Key(val key: String, val title: String, val subtitle: String, val cover: String?)

    private fun norm(s: String): String = s.trim().lowercase()

    /** Главный исполнитель трека: первый из `artists`, иначе строка `artist`. */
    private fun mainArtist(t: Track): String = (t.artists.firstOrNull()?.name ?: t.artist).trim()

    /** Исполнители трека по имени (без пустых и повторов). */
    private fun trackArtists(t: Track): List<Pair<String, String?>> {
        val list = if (t.artists.isEmpty()) listOf(t.artist.trim() to null)
        else t.artists.map { it.name.trim() to it.avatarUrl }
        val seen = HashSet<String>()
        return list.filter { it.first.isNotEmpty() && seen.add(norm(it.first)) }
    }

    /** Больше треков — выше; поровну — по названию (русская сортировка), дальше — порядок появления. */
    private fun collect(kind: OfflineGroupKind, tracks: List<Track>, keysOf: (Track) -> List<Key>): List<OfflineGroup> {
        val groups = LinkedHashMap<String, OfflineGroup>()
        for (track in tracks) {
            for (g in keysOf(track)) {
                val prev = groups[g.key]
                groups[g.key] = if (prev != null) {
                    prev.copy(cover = prev.cover ?: g.cover, tracks = prev.tracks + track)
                } else {
                    OfflineGroup(kind, g.key, g.title, g.subtitle, g.cover, listOf(track))
                }
            }
        }
        val collator = Collator.getInstance(Locale.forLanguageTag("ru"))
        return groups.values.withIndex()
            .sortedWith { a, b ->
                val bySize = b.value.tracks.size.compareTo(a.value.tracks.size)
                if (bySize != 0) return@sortedWith bySize
                val byTitle = collator.compare(a.value.title, b.value.title)
                if (byTitle != 0) byTitle else a.index.compareTo(b.index)
            }
            .map { it.value }
    }

    /** Альбомы, у которых есть хоть один доступный трек. Трек без альбома ни в какой не попадает. */
    fun albums(tracks: List<Track>): List<OfflineGroup> = collect(OfflineGroupKind.Album, tracks) { t ->
        val title = t.album?.title.orEmpty().trim()
        if (title.isEmpty()) return@collect emptyList()
        val artist = mainArtist(t)
        listOf(Key("${norm(artist)}|${norm(title)}", title, artist, t.coverUrl))
    }

    /** Исполнители доступных треков (у фита — у каждого свой). Картинка — аватар, иначе обложка трека. */
    fun artists(tracks: List<Track>): List<OfflineGroup> = collect(OfflineGroupKind.Artist, tracks) { t ->
        trackArtists(t).map { (name, avatar) -> Key(norm(name), name, "", avatar ?: t.coverUrl) }
    }

    /** Адрес группы: `offline:album:<ключ>`. */
    fun id(kind: OfflineGroupKind, key: String): String = "$ID_PREFIX${kind.raw}:$key"

    /** Обратно из адреса; чужой адрес — null. */
    fun parse(id: String): Pair<OfflineGroupKind, String>? {
        if (!id.startsWith(ID_PREFIX)) return null
        val rest = id.substring(ID_PREFIX.length)
        val colon = rest.indexOf(':')
        if (colon < 0) return null
        val kind = OfflineGroupKind.entries.firstOrNull { it.raw == rest.substring(0, colon) } ?: return null
        return kind to rest.substring(colon + 1)
    }

    /** Группа по адресу среди доступных треков; её больше нет (трек вытеснен из кэша) — null. */
    fun find(tracks: List<Track>, id: String): OfflineGroup? {
        val (kind, key) = parse(id) ?: return null
        val groups = if (kind == OfflineGroupKind.Album) albums(tracks) else artists(tracks)
        return groups.firstOrNull { it.key == key }
    }
}

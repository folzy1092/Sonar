package com.folzy.sonar.core.smart

import com.folzy.sonar.core.history.PlayLog
import com.folzy.sonar.core.history.PlaySignal
import com.folzy.sonar.core.history.SnapshotFile
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.LibraryStore
import com.folzy.sonar.core.storage.PlaylistMath
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.core.storage.SonarPlaylist
import java.io.File
import java.util.UUID
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonElement

// Умные плейлисты на телефоне — порт `ios/Sonar/Core/Smart/SmartPlaylistStore.swift` (iPhone); на ПК — таблица
// `smart_playlists` (docs/DB.md). **Менять во всех местах: ПК, iPhone, Android.** Файл `smart.json` в `filesDir`, поля —
// как у `smart_playlists`. В синк не ходят: на iPhone тоже (DB.md «Синк — позже»).

/**
 * Умный плейлист — название и правила. Треков в нём нет: они считаются заново при каждом открытии ([SmartRunner]).
 * Правила лежат сырым JSON, чтобы правила из более новой версии Sonar не терялись при сохранении.
 */
@Serializable
data class SmartPlaylistDef(
    val id: String,
    val name: String,
    val rules: JsonElement,
    /** Миллисекунды с 1970. */
    @SerialName("created_at") val createdAt: Long,
    @SerialName("updated_at") val updatedAt: Long,
) {
    /** Правила, если эта версия Sonar их понимает. */
    val parsed: SmartRules?
        get() = SmartRulesJson.decode(rules)?.takeIf { SmartEngine.problem(it) == null }
}

/** Итог пересчёта умного плейлиста. */
sealed interface SmartOutcome {
    data class Tracks(val list: List<Track>) : SmartOutcome

    /** Правила не читаются (новая версия, битый JSON). */
    data object Invalid : SmartOutcome

    /** Источник — свой плейлист, которого больше нет. */
    data object SourceMissing : SmartOutcome

    val tracks: List<Track> get() = (this as? Tracks)?.list ?: emptyList()
}

/** Кандидаты из источника правил — без хранилищ, их гоняют тесты. */
object SmartSources {
    /**
     * Любимые: в их порядке, «добавлен» — когда лайкнут (0 — неизвестно). Свой плейлист: в его порядке, «добавлен» — создание
     * плейлиста (дат по трекам нет). Всё прослушанное: последние сверху, «добавлен» — первое прослушивание. `null` — плейлиста нет.
     * [moods] — свои теги настроения (`LibraryStore.moods`) для условия «Настроение трека».
     */
    fun candidates(
        source: SmartSource,
        liked: List<Track>,
        likedAt: Map<String, Long>,
        playlists: List<SonarPlaylist>,
        played: Map<String, Track>,
        history: SmartHistory,
        moods: Map<String, List<String>> = emptyMap(),
    ): List<SmartCandidate>? {
        val list = raw(source, liked, likedAt, playlists, played, history) ?: return null
        if (moods.isEmpty()) return list
        return list.map { it.copy(moods = moods[it.track.ref] ?: emptyList()) }
    }

    private fun raw(
        source: SmartSource,
        liked: List<Track>,
        likedAt: Map<String, Long>,
        playlists: List<SonarPlaylist>,
        played: Map<String, Track>,
        history: SmartHistory,
    ): List<SmartCandidate>? = when (source) {
        SmartSource.Liked -> liked.map { SmartCandidate(it, likedAt[it.ref] ?: 0) }
        is SmartSource.Playlist -> playlists.firstOrNull { it.id == source.id }?.let { playlist ->
            playlist.tracks.map { SmartCandidate(it, playlist.createdAt) }
        }
        SmartSource.Played -> history.refs
            .sortedWith(compareByDescending<PlayedRef> { it.last }.thenBy { it.ref })
            .mapNotNull { row -> played[row.ref]?.let { SmartCandidate(it, row.first) } }
    }

    fun run(
        def: SmartPlaylistDef,
        liked: List<Track>,
        likedAt: Map<String, Long>,
        playlists: List<SonarPlaylist>,
        played: Map<String, Track>,
        history: SmartHistory,
        now: Long,
        moods: Map<String, List<String>> = emptyMap(),
    ): SmartOutcome {
        val rules = def.parsed ?: return SmartOutcome.Invalid
        val list = candidates(rules.source, liked, likedAt, playlists, played, history, moods) ?: return SmartOutcome.SourceMissing
        return SmartOutcome.Tracks(SmartEngine.evaluate(rules, list, history, now))
    }
}

/** Пересчёт над данными телефона: Любимые ([LibraryStore]), свои плейлисты ([PlaylistStore]) и журнал прослушиваний ([PlayLog]). */
object SmartRunner {
    fun history(log: PlayLog, signals: List<PlaySignal>): SmartHistory = SmartHistory(
        log.rows.map { it.ref to it.at },
        signals.asSequence().filter { it.kind == PlaySignal.Kind.Skip }.mapTo(HashSet()) { it.ref },
    )

    fun run(
        def: SmartPlaylistDef,
        library: LibraryStore,
        playlists: PlaylistStore,
        log: PlayLog,
        signals: List<PlaySignal>,
        now: Long = System.currentTimeMillis(),
    ): SmartOutcome = SmartSources.run(
        def = def,
        liked = library.liked.value,
        likedAt = library.likedAt.value,
        playlists = playlists.playlists.value,
        played = log.tracks,
        history = history(log, signals),
        now = now,
        moods = library.moods.value,
    )
}

/** Умные плейлисты: `smart.json` в `filesDir`, новые сверху. Читает и пишет на фоновом потоке [writer]; до конца чтения список пуст. */
class SmartPlaylistStore(
    file: File,
    writer: Executor = SnapshotFile.defaultWriter,
    /** Часы — тесты подставляют свои. */
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val storage = SnapshotFile(file, ListSerializer(SmartPlaylistDef.serializer()), writer)
    private val lock = Any()
    private val listsFlow = MutableStateFlow<List<SmartPlaylistDef>>(emptyList())

    private val readyFlow = MutableStateFlow(false)

    /** Файл прочитан: до этого [lists] пуст, но это не «плейлистов нет» (экран не должен закрываться, как у удалённого). */
    val ready: StateFlow<Boolean> = readyFlow.asStateFlow()

    init {
        // чтение — на фоновом потоке записи, конструктор диск не трогает; правка до конца чтения дочитывает файл сама ([commit])
        writer.execute { synchronized(lock) { loadLocked() } }
    }

    private fun loadLocked() {
        if (readyFlow.value) return
        listsFlow.value = storage.read() ?: emptyList()
        readyFlow.value = true
    }

    /** Новые сверху. */
    val lists: StateFlow<List<SmartPlaylistDef>> = listsFlow.asStateFlow()

    fun list(id: String): SmartPlaylistDef? = listsFlow.value.firstOrNull { it.id == id }

    /** Новый умный плейлист; пустое название или неверные правила — `null`. Возвращает id (`sm_…`, как на ПК). */
    fun create(name: String, rules: SmartRules): String? {
        val clean = PlaylistMath.cleanName(name) ?: return null
        if (SmartEngine.problem(rules) != null) return null
        val stamp = now()
        val id = "sm_" + UUID.randomUUID().toString().replace("-", "").take(ID_LENGTH).lowercase()
        val def = SmartPlaylistDef(id, clean, SmartRulesJson.encode(rules), stamp, stamp)
        commit { listOf(def) + it }
        return id
    }

    /** Новое название и правила; неверные — `false`, ничего не меняется. */
    fun update(id: String, name: String, rules: SmartRules): Boolean {
        val clean = PlaylistMath.cleanName(name) ?: return false
        if (SmartEngine.problem(rules) != null) return false
        var found = false
        commit { list ->
            list.map { def ->
                if (def.id != id) {
                    def
                } else {
                    found = true
                    def.copy(name = clean, rules = SmartRulesJson.encode(rules), updatedAt = now())
                }
            }
        }
        return found
    }

    fun delete(id: String) {
        commit { list -> list.filter { it.id != id } }
    }

    private fun commit(change: (List<SmartPlaylistDef>) -> List<SmartPlaylistDef>) {
        synchronized(lock) {
            loadLocked()
            val before = listsFlow.value
            val after = change(before)
            if (after == before) return
            listsFlow.value = after
            storage.write(after)
        }
    }

    companion object {
        const val FILE_NAME = "smart.json"
        private const val ID_LENGTH = 16
    }
}

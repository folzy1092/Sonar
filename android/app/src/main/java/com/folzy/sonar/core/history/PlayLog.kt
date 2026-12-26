package com.folzy.sonar.core.history

import com.folzy.sonar.core.model.Track
import java.io.File
import java.util.concurrent.Executor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Порт `ios/Sonar/Core/Stats/PlayLog.swift` — журнал прослушиваний для «Статистики» (аналог `plays` в Windows-клиенте и
// DB.md). **Менять в обоих местах: iOS и Android.** Ключи строки (`r`, `a`, `t`, `m`), лимит 50 000 и правило «итог —
// у последней записи трека, если она свежее 6 часов» — как на iPhone. Время — миллисекунды Unix, как в `plays.json`
// iPhone. Переноса старой истории (`backfill`) нет: на Android её не было. Выгрузка журнала на сервер (`PlayUpload`)
// не перенесена.

/** Интервал слышимого звука по часам устройства, правая граница не входит. */
@Serializable
data class PlaySpan(@SerialName("s") val start: Long, @SerialName("e") val end: Long)

/** Одно засчитанное прослушивание — как строка `plays` в docs/DB.md (ref, артист, когда, сколько слушал). */
@Serializable
data class PlayRow(
    @SerialName("r") val ref: String,
    /** Главный артист (как показан), группировка — без учёта регистра. */
    @SerialName("a") val artist: String,
    /** Миллисекунды Unix. */
    @SerialName("t") val at: Long,
    /**
     * Реально прослушано, мс (перемотка не считается). Сначала — порог засчитывания, при смене трека — итог
     * ([PlayLog.ended]).
     */
    @SerialName("m") val ms: Int,
    /** Для старых записей известна только длительность. */
    @SerialName("w") val spans: List<PlaySpan> = emptyList(),
)

/**
 * Журнал прослушиваний. Строки — компактно, треки — отдельно по ref (обложка, название, артисты с аватарами), чтобы
 * топ можно было показать. Пишет [PlayHistory]: `record` → [started], `ended` → [ended]. JSON в `filesDir/plays.json`;
 * можно звать с любого потока.
 */
class PlayLog(
    file: File,
    writer: Executor = SnapshotFile.defaultWriter,
    /** Предел строк — тесты ставят свой, чтобы не писать 50 тысяч. */
    private val rowLimit: Int = ROW_LIMIT,
    private val owner: () -> String? = { null },
) {
    @Serializable
    private data class Profile(val rows: List<PlayRow> = emptyList(), val tracks: Map<String, Track> = emptyMap())

    // Старые записи без владельца остаются в локальном журнале устройства.
    @Serializable
    private data class Snapshot(
        val rows: List<PlayRow> = emptyList(), val tracks: Map<String, Track> = emptyMap(),
        val profiles: Map<String, Profile> = emptyMap(),
    )

    private var activeOwner: String? = null
    private var local = Profile()
    private val profiles = mutableMapOf<String, Profile>()

    private val storage = SnapshotFile(file, Snapshot.serializer(), writer)
    private val lock = Any()
    private val rowList = ArrayList<PlayRow>()
    private val trackMap = HashMap<String, Track>()
    private val revisionFlow = MutableStateFlow(0)

    /** Меняется на каждую запись — экран статистики пересчитывает. */
    val revision: StateFlow<Int> = revisionFlow.asStateFlow()

    /** Строки по времени, старые первыми (снимок). */
    val rows: List<PlayRow> get() = synchronized(lock) { selectOwner(); rowList.toList() }

    /** Треки журнала по ref (снимок). */
    val tracks: Map<String, Track> get() = synchronized(lock) { selectOwner(); trackMap.toMap() }

    internal fun snapshot(): Pair<List<PlayRow>, Map<String, Track>> = synchronized(lock) {
        selectOwner()
        rowList.toList() to trackMap.toMap()
    }

    /** Размер файла журнала — для «Хранилища». */
    val fileBytes: Long get() = storage.bytes

    init {
        storage.read()?.let {
            rowList.addAll(it.rows)
            trackMap.putAll(it.tracks)
            profiles.putAll(it.profiles)
        }
    }

    private fun selectOwner() {
        val next = owner()
        if (activeOwner == next) return
        storeProfile()
        activeOwner = next
        val selected = if (next == null) local else profiles[next] ?: Profile()
        rowList.clear()
        rowList.addAll(selected.rows)
        trackMap.clear()
        trackMap.putAll(selected.tracks)
    }

    private fun storeProfile() {
        val id = activeOwner
        val data = Profile(rowList.toList(), trackMap.toMap())
        if (id == null) local = data else profiles[id] = data
    }

    /** Прослушивание засчитано (порог min(30 с, половины трека)). [at] — миллисекунды Unix. */
    fun started(track: Track, at: Long, listenedMs: Int, spans: List<PlaySpan> = emptyList()) {
        synchronized(lock) {
            selectOwner()
            rowList.add(PlayRow(track.ref, mainArtist(track), at, maxOf(0, listenedMs), spans.toList()))
            trackMap[track.ref] = track
            if (rowList.size > rowLimit) trimLocked()
            changedLocked()
        }
    }

    /** Трек сменился: итоговое время у последней записи этого трека (если она засчитана недавно). [now] — мс Unix. */
    fun ended(track: Track, listenedMs: Int, now: Long, spans: List<PlaySpan> = emptyList()) {
        synchronized(lock) {
            selectOwner()
            val i = rowList.indexOfLast { it.ref == track.ref }
            if (i < 0) return
            val row = rowList[i]
            if (now - row.at >= FRESH_MS || listenedMs <= row.ms) return
            rowList[i] = row.copy(ms = listenedMs, spans = spans.ifEmpty { row.spans }.toList())
            changedLocked()
        }
    }

    fun clear() {
        synchronized(lock) {
            selectOwner()
            rowList.clear()
            trackMap.clear()
            changedLocked()
        }
    }

    private fun trimLocked() {
        rowList.subList(0, rowList.size - rowLimit).clear()
        val alive = rowList.mapTo(HashSet()) { it.ref }
        trackMap.keys.retainAll(alive)
    }

    private fun changedLocked() {
        revisionFlow.value += 1
        storeProfile()
        storage.write(Snapshot(local.rows, local.tracks, profiles.toMap()))
    }

    companion object {
        /** Строк не больше — старые уходят (≈ 3–4 МБ JSON). */
        const val ROW_LIMIT = 50_000
        const val FILE_NAME = "plays.json"
        private const val FRESH_MS = 6 * 3_600_000L

        /** Главный артист трека, как показан (`Track.mainArtistName`). */
        fun mainArtist(track: Track): String = track.mainArtistName
    }
}

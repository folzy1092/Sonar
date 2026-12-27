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
    /** Сигнал и исход соединены даже когда один ref был засчитан дважды за одну мс. */
    @SerialName("i") val occurrence: Long? = null,
    @SerialName("d") val correctionMs: Int? = null,
    @SerialName("x") val excluded: Boolean = false,
    @kotlinx.serialization.Transient val originalMs: Int? = null,
    @kotlinx.serialization.Transient private val originalSpans: List<PlaySpan>? = null,
) {
    /** Правим снимок для потребителя. Не склеиваем паузы и не переносим вторую деку. */
    internal fun effective(): PlayRow {
        var left = correctionMs ?: return this
        val revised = buildList {
            for (span in spans) {
                if (left <= 0) break
                val take = minOf(left.toLong(), span.end - span.start)
                if (take <= 0L) continue
                add(PlaySpan(span.start, span.start + take))
                left -= take.toInt()
            }
            if (left > 0 && isNotEmpty()) {
                val last = removeAt(lastIndex)
                add(last.copy(end = last.end + left))
            }
        }
        return copy(ms = correctionMs, spans = revised, originalMs = ms, originalSpans = spans)
    }

    internal fun maximumMs(now: Long): Int {
        val source = originalSpans ?: spans
        val available = if (source.isEmpty()) now - at
            else source.sumOf { it.end - it.start } + (now - source.last().end)
        return available.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
    }

    internal fun canSet(duration: Int, now: Long): Boolean =
        duration > 0 && (duration == (originalMs ?: ms) || duration <= maximumMs(now))
}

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
    private data class Profile(
        val rows: List<PlayRow> = emptyList(), val tracks: Map<String, Track> = emptyMap(),
        val edits: String? = null,
    )

    // Старые записи без владельца остаются в локальном журнале устройства.
    @Serializable
    private data class Snapshot(
        val rows: List<PlayRow> = emptyList(), val tracks: Map<String, Track> = emptyMap(),
        val profiles: Map<String, Profile> = emptyMap(), val edits: String? = null,
    )

    private var activeOwner: String? = null
    private val edits = MutableStateFlow<String?>(null)
    internal val editVersion = edits.asStateFlow()
    private var local = Profile()
    private val profiles = mutableMapOf<String, Profile>()

    private val storage = SnapshotFile(file, Snapshot.serializer(), writer)
    private val lock = Any()
    private val rowList = ArrayList<PlayRow>()
    private val trackMap = HashMap<String, Track>()
    private var excludedRows: List<PlayRow>? = null
    private val revisionFlow = MutableStateFlow(0)

    /** Меняется на каждую запись — экран статистики пересчитывает. */
    val revision: StateFlow<Int> = revisionFlow.asStateFlow()

    /** Строки по времени, старые первыми (снимок). */
    val rows: List<PlayRow> get() = synchronized(lock) { selectOwner(); rowList.map(PlayRow::effective) }

    /** Треки журнала по ref (снимок). */
    val tracks: Map<String, Track> get() = synchronized(lock) { selectOwner(); trackMap.toMap() }

    internal fun snapshot(): Pair<List<PlayRow>, Map<String, Track>> = synchronized(lock) {
        selectOwner()
        rowList.map(PlayRow::effective) to trackMap.toMap()
    }

    /** Размер файла журнала — для «Хранилища». */
    val fileBytes: Long get() = storage.bytes

    init {
        storage.read()?.let {
            rowList.addAll(it.rows)
            trackMap.putAll(it.tracks)
            profiles.putAll(it.profiles)
            edits.value = it.edits
        }
    }

    internal fun profile(): String? = owner()

    internal data class Source(val profile: String?, val edits: String?, val generation: Long)
    internal fun source(generation: Long): Source = synchronized(lock) {
        selectOwner()
        Source(activeOwner, edits.value, generation)
    }

    private fun selectOwner() {
        val next = owner()
        if (activeOwner == next) return
        storeProfile()
        excludedRows = null
        activeOwner = next
        val selected = if (next == null) local else profiles[next] ?: Profile()
        rowList.clear()
        rowList.addAll(selected.rows)
        edits.value = selected.edits
        trackMap.clear()
        trackMap.putAll(selected.tracks)
    }

    private fun storeProfile() {
        val id = activeOwner
        val data = Profile(rowList.toList(), trackMap.toMap(), edits.value)
        if (id == null) local = data else profiles[id] = data
    }

    /** Прослушивание засчитано (порог min(30 с, половины трека)). [at] — миллисекунды Unix. */
    fun started(track: Track, at: Long, listenedMs: Int, spans: List<PlaySpan> = emptyList(), occurrence: Long? = null, expectedProfile: String? = owner()) {
        synchronized(lock) {
            selectOwner()
            if (activeOwner != expectedProfile) return
            rowList.add(PlayRow(track.ref, mainArtist(track), at, maxOf(0, listenedMs), spans.toList(), occurrence))
            trackMap[track.ref] = track
            if (rowList.size > rowLimit) trimLocked()
            changedLocked()
        }
    }

    /** Трек сменился: итоговое время у последней записи этого трека (если она засчитана недавно). [now] — мс Unix. */
    fun ended(track: Track, listenedMs: Int, now: Long, spans: List<PlaySpan> = emptyList(), expectedProfile: String? = owner(), occurrence: Long? = null) {
        synchronized(lock) {
            selectOwner()
            if (activeOwner != expectedProfile) return
            val i = rowList.indexOfLast { it.ref == track.ref && (occurrence == null || it.occurrence == occurrence) }
            if (i < 0) return
            val row = rowList[i]
            if (now - row.at >= FRESH_MS || listenedMs <= row.ms) return
            rowList[i] = row.copy(ms = listenedMs, spans = spans.ifEmpty { row.spans }.toList())
            changedLocked()
        }
    }

    /** Индекс только из той же версии снимка. Полное совпадение ref и времени не отождествляет два повтора. */
    internal fun adjust(index: Int, revision: Int, expected: PlayRow, duration: Int, exclude: Boolean, now: Long): Boolean =
        synchronized(lock) {
            if (owner() != activeOwner || revisionFlow.value != revision) return false
            val row = rowList.getOrNull(index) ?: return false
            if (row.effective() != expected || !row.canSet(duration, now)) return false
            val next = row.copy(correctionMs = duration.takeUnless { it == row.ms }, excluded = exclude)
            if (row != next) {
                rowList[index] = next
                edits.value = java.util.UUID.randomUUID().toString()
                changedLocked()
            }
            true
        }

    internal fun exclusions(): List<PlayRow> = synchronized(lock) {
        selectOwner()
        excludedRows ?: rowList.filter { it.excluded }.also { excludedRows = it }
    }

    fun clear(expectedProfile: String? = owner()) {
        synchronized(lock) {
            selectOwner()
            if (activeOwner != expectedProfile) return
            rowList.clear()
            trackMap.clear()
            edits.value = java.util.UUID.randomUUID().toString()
            changedLocked()
        }
    }

    private fun trimLocked() {
        rowList.subList(0, rowList.size - rowLimit).clear()
        val alive = rowList.mapTo(HashSet()) { it.ref }
        trackMap.keys.retainAll(alive)
    }

    private fun changedLocked() {
        excludedRows = null
        revisionFlow.value += 1
        storeProfile()
        storage.write(Snapshot(local.rows, local.tracks, profiles.toMap(), local.edits))
    }

    companion object {
        /** Строк не больше — старые уходят (≈ 3–4 МБ JSON). */
        const val ROW_LIMIT = 50_000
        const val FILE_NAME = "plays.json"
        private const val FRESH_MS = 6 * 3_600_000L

        /** До разделения по серверам подтверждённый вход поддерживался только на штатном сервере.
         * Безымянные данные старого формата остаются на диске, но не выдаются новому гостю. */
        internal fun profileKey(base: String?, userId: String?): String {
            val server = base.orEmpty().trimEnd('/')
            if (server == com.folzy.sonar.core.account.ServerAddress.DEFAULT && !userId.isNullOrBlank()) return userId
            val principal = userId?.takeIf { it.isNotBlank() }?.let { "u:$it" } ?: "guest"
            return "history:v2:${server.length}:$server:$principal"
        }

        /** Главный артист трека, как показан (`Track.mainArtistName`). */
        fun mainArtist(track: Track): String = track.mainArtistName
    }
}

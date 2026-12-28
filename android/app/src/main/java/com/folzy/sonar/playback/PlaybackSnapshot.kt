package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineQueue
import com.folzy.sonar.core.rooms.RoomRules
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

// Локальный снимок очереди для восстановления после аварии (docs/RELIABILITY_7.md п.7): чистая логика без плеера и Android —
// модель v2, строгий разбор, обрезка длинной очереди, выбор ячейки, ближайший доступный трек. Файлы — `PlaybackSnapshotStore`,
// подключение к сервису — `ServiceSnapshot`. Порт `windows/src/player/snapshot.ts` и `windows/src-tauri/src/store/snapshot.rs`;
// на iPhone — `ios/Sonar/Playback/PlaybackSnapshot.swift`. **Менять во всех местах: Windows, iOS, Android.**

/**
 * Тело снимка v2. [tracks] — в порядке списка (с повторами одного трека, если их добавляли дважды), [order] — порядок игры:
 * индексы в [tracks]; шаффл восстанавливается тем же. [pos] — позиция текущего в [order]. Адреса потока (`url`) и токены в
 * снимок не идут.
 */
@Serializable
data class PlaybackSnapshot(
    val v: Int = VERSION,
    val account: String,
    val seq: Long,
    @SerialName("saved_at") val savedAt: Long,
    val tracks: List<Track>,
    val order: List<Int>,
    val pos: Int,
    @SerialName("position_ms") val positionMs: Long,
    val shuffle: Boolean,
    val repeat: RepeatMode,
    val context: String? = null,
    @SerialName("context_title") val contextTitle: String? = null,
    @SerialName("manual_indices") val manualIndices: Set<Int> = emptySet(),
    @SerialName("auto_indices") val autoIndices: Set<Int> = emptySet(),
    @SerialName("playlist_origins") val playlistOrigins: Map<Int, PlaylistOrigin> = emptyMap(),
    @SerialName("playlist_tail") val playlistTail: PlaylistTail? = null,
    @SerialName("album_origins") val albumOrigins: Map<Int, AlbumOrigin> = emptyMap(),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    @SerialName("pinned_indices") val pinnedIndices: List<Int> = emptyList(),
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    @SerialName("similar_indices") val similarIndices: Set<Int> = emptySet(),
) {
    val origins: QueueOrigins get() = QueueOrigins(manualIndices, autoIndices, playlistOrigins, playlistTail, albumOrigins, pinnedIndices.toSet(), similar = similarIndices)

    companion object {
        const val VERSION = 2

        /** Больше треков не храним: окно вокруг текущего. */
        const val MAX_TRACKS = 2000

        /** Из них прошлых — не больше (как на iPhone). */
        const val PAST_KEEP = 50

        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /** Параметры адреса вроде токена или подписи — в снимок не идут. */
        private val SECRET_PARAM = Regex("token|sig|key|auth|secret|session|password|jwt", RegexOption.IGNORE_CASE)

        /** Адрес картинки без секретных параметров запроса; пустой — null. */
        internal fun stripSecrets(url: String?): String? {
            if (url.isNullOrEmpty()) return null
            val q = url.indexOf('?')
            if (q < 0) return url
            val rest = url.substring(q + 1)
            val hash = rest.indexOf('#')
            val query = if (hash >= 0) rest.substring(0, hash) else rest
            val fragment = if (hash >= 0) rest.substring(hash) else ""
            val kept = query.split('&').filter { it.isNotEmpty() && !SECRET_PARAM.containsMatchIn(it.substringBefore('=')) }
            return url.substring(0, q) + (if (kept.isEmpty()) "" else "?" + kept.joinToString("&")) + fragment
        }

        /** Трек для снимка: без временного адреса потока и секретов в адресах картинок. */
        internal fun sanitize(track: Track): Track = track.copy(
            url = null,
            coverUrl = stripSecrets(track.coverUrl),
            artists = track.artists.map { it.copy(avatarUrl = stripSecrets(it.avatarUrl)) },
        )

        /**
         * Состояние плеера → тело снимка. [tracks] и [order] — как в сервисе (`order` может не трогать часть `tracks`: убрали из
         * «Далее»). Окно — не больше [MAX_TRACKS], прошлых не больше [PAST_KEEP]. Пустая очередь, позиция или индекс мимо — null.
         */
        fun build(
            account: String,
            seq: Long,
            savedAt: Long,
            tracks: List<Track>,
            order: List<Int>,
            pos: Int,
            positionMs: Long,
            shuffle: Boolean,
            repeat: RepeatMode,
            context: String?,
            contextTitle: String? = null,
            origins: QueueOrigins = QueueOrigins(),
        ): PlaybackSnapshot? {
            if (order.isEmpty() || pos !in order.indices) return null
            if (order.any { it !in tracks.indices }) return null
            // позиция не дальше конца трека: живая секунда может чуть обогнать длительность из каталога
            val duration = tracks[order[pos]].durationMs.toLong()
            val clamped = if (duration > 0) positionMs.coerceIn(0, duration) else positionMs.coerceAtLeast(0)
            val start = if (order.size <= MAX_TRACKS) 0 else maxOf(0, minOf(pos - PAST_KEEP, order.size - MAX_TRACKS))
            val kept = order.subList(start, minOf(order.size, start + MAX_TRACKS))
            // старые индексы → новые: треки остаются в порядке списка, выброшенные и убранные из очереди выпадают
            val keptSet = kept.toSet()
            val remap = HashMap<Int, Int>()
            val list = ArrayList<Track>()
            tracks.forEachIndexed { index, track ->
                if (index !in keptSet) return@forEachIndexed
                remap[index] = list.size
                list.add(sanitize(track))
            }
            val sources = origins.remap(remap::get)
            return PlaybackSnapshot(
                account = account,
                seq = seq,
                savedAt = savedAt,
                tracks = list,
                order = kept.map { remap.getValue(it) },
                pos = pos - start,
                positionMs = clamped,
                shuffle = shuffle,
                repeat = repeat,
                context = context,
                contextTitle = contextTitle,
                manualIndices = sources.manual,
                pinnedIndices = kept.drop(pos - start + 1).filter { it in origins.pinned }.map { remap.getValue(it) },
                autoIndices = sources.automatic,
                similarIndices = sources.similar,
                playlistOrigins = sources.playlists,
                albumOrigins = sources.albums.filter { (i, row) -> row.matches(list[i]) },
                playlistTail = sources.tail,
            )
        }

        fun encode(snapshot: PlaybackSnapshot): String = json.encodeToString(serializer(), snapshot)

        /** Строка из хранилища → проверенное тело. Не тот формат, чужой аккаунт, выход за границы, битый JSON — null. */
        fun parse(raw: String?, account: String): PlaybackSnapshot? {
            if (raw.isNullOrEmpty()) return null
            val data = try {
                json.decodeFromString(serializer(), raw)
            } catch (_: SerializationException) {
                return null
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (data.v != VERSION || data.account != account) return null
            if (data.seq < 0 || data.savedAt < 0) return null
            if (data.tracks.isEmpty() || data.tracks.size > MAX_TRACKS) return null
            if (data.order.isEmpty() || data.order.size > MAX_TRACKS) return null
            if (data.tracks.any { it.ref.isBlank() || it.durationMs < 0 }) return null
            if (data.order.any { it !in data.tracks.indices } || data.order.toSet().size != data.order.size) return null
            if (data.pos !in data.order.indices) return null
            if (data.playlistOrigins.any { (i, row) ->
                    i !in data.tracks.indices || row.itemId.isBlank() || row.playlistId.isBlank() || row.queueId.isBlank()
                } || data.playlistOrigins.values.map { it.queueId }.toSet().size != data.playlistOrigins.size) return null
            if (data.playlistTail != null && data.playlistTail.playlistId.isBlank()) return null
            val current = data.tracks[data.order[data.pos]]
            if (data.positionMs < 0 || (current.durationMs > 0 && data.positionMs > current.durationMs)) return null
            // Старые снимки не содержат источников. Не угадываем их по ref или названию списка.
            val upcoming = data.order.drop(data.pos + 1).toSet()
            val pins = data.pinnedIndices
            val manual = data.manualIndices.filterTo(hashSetOf()) { it in data.tracks.indices }
            return data.copy(
                tracks = data.tracks.map(::sanitize),
                manualIndices = manual,
                pinnedIndices = pins.takeIf { it.toSet().size == it.size && upcoming.containsAll(it) }.orEmpty(),
                albumOrigins = data.albumOrigins.filter { (i, row) ->
                    i !in data.playlistOrigins && data.tracks.getOrNull(i)?.let(row::matches) == true
                },
                similarIndices = data.similarIndices.filterTo(hashSetOf()) {
                    it in data.tracks.indices && it in data.autoIndices && it !in manual &&
                        it !in data.playlistOrigins && it !in data.albumOrigins
                },
                autoIndices = data.autoIndices.filterTo(hashSetOf()) { it in data.tracks.indices && it !in manual },
            )
        }

        /**
         * Какой снимок поднимать. Первая попытка — свежий (`cur`), он битый — предыдущий (`prev`); прошлая попытка не дошла до
         * конца ([SnapshotLoad.attempts] 1) — предыдущий; второй сбой подряд — никакой и очистка.
         */
        fun pick(load: SnapshotLoad?, account: String): Picked {
            if (load == null) return Picked(null, clear = false)
            if (load.attempts >= MAX_RESTORE_ATTEMPTS) return Picked(null, clear = true)
            val prev = { parse(load.prev, account) }
            if (load.attempts == 1) return Picked(prev(), clear = false)
            return Picked(parse(load.cur, account) ?: prev(), clear = false)
        }

        /** Столько незавершённых восстановлений подряд — и очередь не поднимаем, чистим снимки. */
        const val MAX_RESTORE_ATTEMPTS = 2
    }
}

/** Ответ `PlaybackSnapshotStore.load`: ячейки с битой суммой уже `null`, `attempts` — значение до увеличения. */
data class SnapshotLoad(val cur: String?, val prev: String?, val curSeq: Long?, val attempts: Int)

/** Выбор ячейки: [clear] — восстановление уже падало дважды, снимки аккаунта чистим и стартуем без восстановления. */
data class Picked(val snapshot: PlaybackSnapshot?, val clear: Boolean)

/** Ближайшая доступная позиция: сама, потом вперёд, потом назад. Никого нет — null. Ничего не удаляет. */
fun <T> nearestAvailable(list: List<T>, pos: Int, isAvailable: (T) -> Boolean): Int? {
    if (pos in list.indices && isAvailable(list[pos])) return pos
    for (i in maxOf(pos + 1, 0) until list.size) if (isAvailable(list[i])) return i
    for (i in minOf(pos, list.size) - 1 downTo 0) if (isAvailable(list[i])) return i
    return null
}

/** Очередь, которую сервис поднимает из снимка (на паузе, [positionMs] — секунда текущего трека). */
data class RestoredQueue(
    val tracks: List<Track>,
    val order: List<Int>,
    val pos: Int,
    val positionMs: Long,
    val shuffle: Boolean,
    val repeat: RepeatMode,
    val context: String?,
    val origins: QueueOrigins = QueueOrigins(),
    val visibilityMark: Long? = privateListening.mark(),
)

object QueueRestore {
    /**
     * Что вернуть по настройке `general.restore`: [RestoreMode.NONE] — ничего, [RestoreMode.TRACK] — только текущий трек с той же
     * секунды (шаффл и повтор остаются), [RestoreMode.QUEUE] — всё. Недоступный трек заменяет ближайший доступный (вперёд, затем назад) — секунда тогда с
     * нуля, остальная очередь остаётся. Доступных нет — в сети остаёмся на исходном треке, в офлайне — null. [pruneUnavailable] (офлайн) — недоступное из очереди уходит, как при
     * включении офлайна (`OfflinePrunePlan`).
     */
    fun plan(
        snapshot: PlaybackSnapshot,
        mode: RestoreMode,
        pruneUnavailable: Boolean = false,
        isAvailable: (Track) -> Boolean,
    ): RestoredQueue? {
        if (mode == RestoreMode.NONE) return null
        if (snapshot.pos !in snapshot.order.indices || snapshot.order.any { it !in snapshot.tracks.indices }) return null
        val local = if (pruneUnavailable && mode == RestoreMode.QUEUE)
            BooleanArray(snapshot.tracks.size) { isAvailable(snapshot.tracks[it]) } else null
        // в сети доступных нет — остаёмся на исходном треке (ничего не удаляем); в офлайне играть нечего — null
        val target = nearestAvailable(snapshot.order, snapshot.pos) { local?.get(it) ?: isAvailable(snapshot.tracks[it]) } ?: (if (pruneUnavailable) return null else snapshot.pos)
        val positionMs = if (target == snapshot.pos) snapshot.positionMs else 0L
        // комнаты в снимке не бывает (живёт, пока мы в ней): контекст срезаем
        val context = snapshot.context?.let(RoomRules::restoredContext)?.takeIf { it.isNotEmpty() }
        if (mode == RestoreMode.TRACK) {
            val origins = snapshot.origins.remap { if (it == snapshot.order[target]) 0 else null }.copy(tail = null)
            return RestoredQueue(listOf(snapshot.tracks[snapshot.order[target]]), listOf(0), 0, positionMs, snapshot.shuffle, snapshot.repeat, context, origins)
        }
        var order = snapshot.order
        var pos = target
        if (local != null) {
            val pruned = OfflineQueue.prune(order, pos) { local[it] }
            order = pruned.order
            pos = pruned.pos
        }
        return RestoredQueue(snapshot.tracks, order, pos, positionMs, snapshot.shuffle, snapshot.repeat, context, snapshot.origins)
    }
}

/**
 * Когда писать снимок и какой у него номер. Любая смена очереди, трека, шаффла, повтора или паузы — сразу; пока играет —
 * позиция раз в [intervalMs]. Номер растёт всегда, даже если часы откатились: хранилище отбрасывает запоздалые записи по нему.
 * Потокобезопасно (номер берёт главный поток, [seed] зовёт поток записи).
 */
internal class SnapshotPacer(private val intervalMs: Long = INTERVAL_MS) {
    /** Что в снимке кроме позиции. Списки сравниваются по ссылке: сервис каждый раз собирает новые. */
    class Key(
        private val tracks: List<Track>,
        private val order: List<Int>,
        private val pos: Int,
        private val shuffle: Boolean,
        private val repeat: RepeatMode,
        private val context: String?,
        private val playing: Boolean,
    ) {
        override fun equals(other: Any?): Boolean =
            other is Key && tracks === other.tracks && order === other.order && pos == other.pos && shuffle == other.shuffle &&
                repeat == other.repeat && context == other.context && playing == other.playing

        override fun hashCode(): Int = System.identityHashCode(tracks) xor System.identityHashCode(order) xor pos
    }

    private val lock = Any()
    private var lastKey: Key? = null
    private var lastAtMs = 0L
    private var lastSeq = 0L

    /** Пора писать: [force] (перемотка, уход в фон), изменилась очередь или прошёл интервал при игре. Решение запоминается. */
    fun due(key: Key, playing: Boolean, nowMs: Long, force: Boolean = false): Boolean = synchronized(lock) {
        val changed = key != lastKey
        val beat = playing && nowMs - lastAtMs >= intervalMs
        if (!force && !changed && !beat) return false
        lastKey = key
        lastAtMs = nowMs
        true
    }

    /** Состояние уже записано (подняли из снимка): первую запись не повторяем. */
    fun adopt(key: Key, nowMs: Long) = synchronized(lock) {
        lastKey = key
        lastAtMs = nowMs
    }

    fun nextSeq(nowMs: Long): Long = synchronized(lock) {
        lastSeq = maxOf(lastSeq + 1, nowMs)
        lastSeq
    }

    /** Номер, который уже лежит в хранилище: следующий будет больше. */
    fun seed(seq: Long) = synchronized(lock) { lastSeq = maxOf(lastSeq, seq) }

    /** Выход из аккаунта: прежнее состояние забыто, номер остаётся растущим. */
    fun forget() = synchronized(lock) {
        lastKey = null
        lastAtMs = 0
    }

    companion object {
        /** Как часто обновляем позицию во время воспроизведения, мс. */
        const val INTERVAL_MS = 10_000L
    }
}

package com.folzy.sonar.core.storage

import com.folzy.sonar.core.downloads.DownloadStore
import com.folzy.sonar.core.downloads.LikedAutoDownload
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable

/** Кэшируем только прочитанный целиком и разрешённый источником ответ. Дополнительных запросов нет. */
internal object TrackCachePolicy {
    const val ENABLED = "storage.cache_tracks"
    const val LIMIT = "storage.cache_limit_mb"
    const val DEFAULT_MB = 2048
    val limits = listOf(512, 1024, DEFAULT_MB, 5120, 10240)
    fun bytes(mb: Int) = (mb.takeIf { it in limits } ?: DEFAULT_MB) * 1_048_576L
    fun heard(listenedMs: Int, durationMs: Int) = durationMs > 0 && listenedMs * 10L >= durationMs * 9L

    fun eligible(track: Track) = track.available && track.durationMs > 0 && LikedAutoDownload.canDownload(track.ref) &&
        (track.ref.startsWith("sc:") || track.ref.startsWith("ym:")) && track.ref.length > 3

    /** Только открытая для кэширования полная запись с явным временем жизни. */
    fun expires(headers: Map<String, List<String>>, length: Long, now: Long): Long? {
        fun header(name: String) = headers.entries.filter { it.key.equals(name, true) }
            .flatMap { it.value }.takeIf { it.isNotEmpty() }?.joinToString(",")
        if (length !in 1L..(128L shl 20) || header("Content-Length")?.toLongOrNull() != length) return null
        if (header("Content-Range")?.let { it != "bytes 0-${length - 1}/$length" } == true) return null
        if (header("Content-Encoding")?.lowercase()?.let { it != "identity" } == true ||
            header("Content-Type")?.substringBefore(';')?.trim()?.lowercase() !in setOf("audio/mpeg", "audio/mp3", "audio/flac", "audio/x-flac")) return null
        val control = header("Cache-Control")?.lowercase()?.split(',')?.map { it.trim() } ?: return null
        if ("public" !in control || control.any { it.substringBefore('=').trim() in
                setOf("private", "no-cache", "no-store", "must-revalidate") } ||
            header("Vary")?.let { !it.equals("Accept-Encoding", true) } == true ||
            header("Pragma")?.contains("no-cache", true) == true) return null
        val lifetime = control.singleOrNull { it.startsWith("max-age=") }?.substringAfter('=')?.toLongOrNull() ?: return null
        val reported = (header("Age") ?: "0").toLongOrNull() ?: return null
        val issued = header("Date")?.let { date ->
            runCatching { java.time.ZonedDateTime.parse(date, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                .toInstant().toEpochMilli() }.getOrNull() ?: return null
        } ?: now
        val age = maxOf(reported, Math.floorDiv(now - issued, 1000L))
        if (reported < 0 || lifetime <= age) return null
        return now + minOf(lifetime - age, 86_400L * 30) * 1000L
    }
}

/**
 * Собственная папка в cacheDir. В индекс не попадают адрес источника, заголовки и данные доступа.
 * Запись идёт на загрузчике Media3, индекс, проверка и вытеснение — на IO. Основной поток читает снимок.
 */
internal class TrackCache(
    private val directory: File,
    private val scope: CoroutineScope,
    private val session: () -> String,
    private val enabled: () -> Boolean,
    private val limit: () -> Long,
    private val excluded: (String) -> Boolean,
    private val busy: () -> Set<String>,
    private val clock: () -> Long = System::currentTimeMillis,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    @Serializable
    private data class Entry(
        val track: Track, val session: String, val key: String, val extension: String, val bytes: Long, val expires: Long,
    )
    private class Pending(val track: Track, val session: String, val sequence: Long) {
        var reserved = 0L
        var complete: Entry? = null
        var heard = false
        var started = false
    }
    data class Snapshot(val count: Int, val bytes: Long, val available: Long, val candidates: Set<String>, val session: String)

    private val sequence = AtomicLong()
    private val lock = Any()
    private val pending = ConcurrentHashMap<String, Pending>()
    private val mutableVersion = MutableStateFlow(0L)
    val version = mutableVersion.asStateFlow()
    @Volatile private var entries = emptyMap<String, Entry>()
    @Volatile private var loaded = false
    private fun audio(entry: Entry) = File(directory, entry.key + "." + entry.extension)
    private fun meta(key: String) = File(directory, "$key.json")
    private fun part(key: String) = File(directory, "$key.part")
    private fun active(entry: Entry) = entry.session == session() && entry.expires > clock() && !excluded(entry.track.ref)
    private fun usable(entry: Entry) = active(entry) && audio(entry).let {
        !Files.isSymbolicLink(it.toPath()) && it.isFile && it.length() == entry.bytes
    }
    private fun publish(next: Map<String, Entry>) {
        entries = next
        mutableVersion.value++
    }

    fun load() = synchronized(lock) {
        if (loaded || Files.isSymbolicLink(directory.toPath())) return@synchronized
        val files = directory.listFiles().orEmpty()
        val index = mutableMapOf<String, Entry>()
        for (file in files) {
            if (file.extension != "json" || !file.isFile || Files.isSymbolicLink(file.toPath()) || file.length() > 65536) continue
            val entry = runCatching { SonarJson.decodeFromString(Entry.serializer(), file.readText()) }.getOrNull() ?: continue
            if (entry.key != file.nameWithoutExtension || entry.extension !in setOf("mp3", "flac") || entry.bytes <= 0 ||
                !TrackCachePolicy.eligible(entry.track) || !usable(entry)) continue
            index[entry.track.ref] = entry
        }
        val keep = index.values.flatMap { listOf(meta(it.key), audio(it)) }.toSet()
        for (file in files) if (file !in keep && file.extension in setOf("json", "part", "mp3", "flac")) file.delete()
        publish(index)
        loaded = true
        trimLocked()
    }

    val totalBytes: Long get() = entries.values.sumOf { it.bytes }
    fun has(ref: String) = entries[ref]?.let(::active) == true
    fun tracks() = entries.values.filter(::active).map { it.track }

    /** Только реальное открытие обновляет время LRU. Для меню и подсчёта места touch = false. */
    fun file(ref: String, touch: Boolean = false): File? {
        val entry = entries[ref] ?: return null
        if (!usable(entry)) {
            maintain()
            return null
        }
        return audio(entry).also { if (touch) it.setLastModified(clock()) }
    }

    fun register(track: Track): String? {
        if (!loaded || !enabled() || !TrackCachePolicy.eligible(track) || has(track.ref) || excluded(track.ref)) return null
        val key = UUID.randomUUID().toString()
        val safe = Track(track.ref, track.title, track.artist, durationMs = track.durationMs, explicit = track.explicit)
        pending[key] = Pending(safe, session(), sequence.incrementAndGet())
        // Подготовленный дек может ни разу не заиграть и не прислать исход прослушивания.
        if (pending.size > 4) scope.launch(io) {
            synchronized(lock) {
                pending.entries.sortedByDescending { it.value.sequence }.drop(4).forEach { discard(it.key) }
            }
        }
        return key
    }

    private fun allowed(item: Pending) = enabled() && session() == item.session && !excluded(item.track.ref)

    /** Новый запрос диапазона или повторное открытие не дописывает байты в файл предыдущей попытки. */
    fun open(key: String, length: Long, headers: Map<String, List<String>>): Capture? = synchronized(lock) {
        val item = pending[key] ?: return null
        if (item.started) return null
        item.started = true
        val expires = TrackCachePolicy.expires(headers, length, clock())
        if (expires == null || !allowed(item) || length + pending.values.sumOf { it.reserved } > limit() || Files.isSymbolicLink(directory.toPath())) {
            discard(key)
            return null
        }
        try {
            item.reserved = length
            directory.mkdirs()
            val stream = Files.newOutputStream(part(key).toPath(), java.nio.file.StandardOpenOption.CREATE_NEW).buffered()
            val mime = headers.entries.first { it.key.equals("Content-Type", true) }.value.first().substringBefore(';').trim()
            Capture(key, length, expires, stream, if (mime.endsWith("flac", true)) "flac" else "mp3")
        } catch (_: Exception) {
            discard(key)
            null
        }
    }

    inner class Capture internal constructor(
        private val key: String, private val length: Long, private val expires: Long, private val output: OutputStream,
        private val extension: String,
    ) {
        private var written = 0L
        private var closed = false
        fun write(bytes: ByteArray, offset: Int, size: Int) {
            if (closed) return
            try {
                if (size <= 0 || written + size > length || pending[key]?.let(::allowed) != true) return close()
                output.write(bytes, offset, size)
                written += size
                if (written == length) close()
            } catch (_: Exception) {
                close()
            }
        }
        fun close() {
            if (closed) return
            closed = true
            try {
                output.close()
                if (written == length) {
                    val ext = DownloadStore.sniffExtension(part(key).inputStream().use { it.readBytesPrefix() })
                    if (ext == extension) synchronized(lock) {
                        val item = pending[key] ?: return@synchronized
                        item.complete = Entry(item.track, item.session, key, ext, length, expires)
                        if (item.heard) commit(key, item)
                        return
                    }
                }
            } catch (_: Exception) { /* Нехватка места не прерывает декодер. */ }
            discard(key)
        }
        private fun java.io.InputStream.readBytesPrefix(): ByteArray {
            val head = ByteArray(12)
            return head.copyOf(read(head).coerceAtLeast(0))
        }
    }

    fun heard(key: String, ref: String?, listenedMs: Int) {
        scope.launch(io) {
            synchronized(lock) {
                val item = pending[key] ?: return@synchronized
                if (item.track.ref != ref || !TrackCachePolicy.heard(listenedMs, item.track.durationMs)) discard(key)
                else {
                    item.heard = true
                    if (item.complete != null) commit(key, item)
                }
            }
        }
    }

    private fun commit(key: String, item: Pending) {
        val entry = item.complete ?: return
        val source = part(key)
        val target = audio(entry)
        try {
            if (!allowed(item) || has(entry.track.ref) || entry.expires <= clock() || source.length() != entry.bytes ||
                entry.bytes > limit()) return
            if (!source.renameTo(target)) return
            target.setLastModified(clock())
            meta(key).writeText(SonarJson.encodeToString(Entry.serializer(), entry))
            publish(entries + (entry.track.ref to entry))
            trimLocked()
        } catch (_: Exception) {
            target.delete()
            meta(key).delete()
        } finally {
            discard(key)
        }
    }

    private fun discard(key: String) {
        pending.remove(key)
        part(key).delete()
    }

    fun maintainIfNeeded() {
        if (totalBytes > limit() || entries.values.any { it.expires <= clock() }) maintain()
    }

    fun maintain() {
        scope.launch(io) {
            load()
            synchronized(lock) {
                pending.forEach { (id, item) -> if (!allowed(item)) discard(id) }
                trimLocked()
            }
        }
    }

    /** Воспроизводимый и подготовленные треки в расчёт очистки не входят. */
    fun snapshot(): Snapshot = synchronized(lock) {
        val keep = busy()
        val ready = entries.values.filter { it.track.ref !in keep }
        Snapshot(entries.size, entries.values.sumOf { it.bytes }, ready.sumOf { it.bytes },
            ready.mapTo(mutableSetOf()) { it.key }, session())
    }

    fun clear(approved: Snapshot): Long? = synchronized(lock) {
        if (snapshot() != approved) return null
        pending.keys.toList().forEach(::discard)
        removeLocked(entries.values.filter { it.key in approved.candidates }, approved.session)
    }

    private fun trimLocked() {
        val keep = busy()
        val (expired, current) = entries.values.partition { !usable(it) }
        var bytes = current.sumOf { it.bytes }
        val victims = current.filter { it.track.ref !in keep }.sortedBy { audio(it).lastModified() }
            .takeWhile { if (bytes <= limit()) false else { bytes -= it.bytes; true } }
        removeLocked(expired + victims, session())
    }

    private fun removeLocked(victims: List<Entry>, owner: String): Long {
        var removed = 0L
        val next = entries.toMutableMap()
        for (entry in victims) {
            if (owner != session()) break
            if (entry.session == owner && entry.track.ref in busy()) continue
            val file = audio(entry)
            if (file.exists()) {
                if (!file.delete()) continue
                removed += entry.bytes
            }
            meta(entry.key).delete()
            next.remove(entry.track.ref)
        }
        if (next.size != entries.size) publish(next)
        return removed
    }
}

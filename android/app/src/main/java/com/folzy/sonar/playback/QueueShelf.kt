package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

internal fun QueueOrigins.visibleInShelf(hidden: Set<String>): Boolean =
    tail?.playlistId !in hidden && playlists.values.none { it.playlistId in hidden }

/** Именованная очередь не участвует в ротации снимков после сбоя. */
@Serializable
internal data class QueueLabel(
    val id: String, val name: String, val count: Int, val title: String, val ms: Long, val shuffle: Boolean, val saved: Long,
) {
    fun valid() = name.isNotBlank() && name.codePointCount(0, name.length) <= 80 &&
        count in 1..PlaybackSnapshot.MAX_TRACKS && ms >= 0 && saved > 0 &&
        runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
}

internal data class QueueCapture(
    val tracks: List<Track>, val order: List<Int>, val position: Int, val time: Long, val shuffle: Boolean,
    val repeat: RepeatMode, val context: String?, val origins: QueueOrigins,
)

internal class QueueShelf(directory: File, server: String?, user: String?) {
    private val scope = eqLocalId(server.orEmpty() + "\u0000" + (user?.let { "u:$it" } ?: "guest"))
    private val folder = File(directory, "queues-v1/$scope")

    private fun readHeader(file: File): QueueLabel? = runCatching {
        require(file.length() <= PlaybackSnapshotStore.MAX_BODY_BYTES + HEADER)
        val text = file.inputStream().use { stream ->
            val bytes = ByteArray(HEADER)
            val count = stream.read(bytes)
            val end = bytes.indexOf(10.toByte())
            require(end in 1 until count)
            String(bytes, 0, end, Charsets.UTF_8)
        }
        Json.decodeFromString(QueueLabel.serializer(), text).takeIf { it.valid() && file.name == it.id + ".queue" }
    }.getOrNull()

    fun labels(): List<QueueLabel> = synchronized(lock) {
        folder.listFiles().orEmpty().asSequence().filter { it.extension == "queue" }.mapNotNull(::readHeader)
            .sortedByDescending { it.saved }.toList()
    }

    fun save(name: String, queue: QueueCapture, current: () -> Boolean = { true }): QueueLabel = synchronized(lock) {
        val now = System.currentTimeMillis()
        val clean = name.trim()
        require(queue.order.size <= PlaybackSnapshot.MAX_TRACKS)
        val snapshot = requireNotNull(PlaybackSnapshot.build(scope, 0, now, queue.tracks, queue.order,
            queue.position, queue.time, queue.shuffle, queue.repeat, queue.context, origins = queue.origins))
        val currentTrack = snapshot.tracks[snapshot.order[snapshot.pos]]
        val label = QueueLabel(UUID.randomUUID().toString(), clean, snapshot.order.size, currentTrack.title.take(240),
            snapshot.positionMs, snapshot.shuffle, now)
        require(label.valid() && labels().none { it.name.equals(clean, ignoreCase = true) })
        val header = Json.encodeToString(QueueLabel.serializer(), label)
        val body = PlaybackSnapshot.encode(snapshot)
        require(header.toByteArray().size < HEADER && body.toByteArray().size <= PlaybackSnapshotStore.MAX_BODY_BYTES)
        require(PlaybackSnapshot.parse(body, scope) != null && current())
        require(folder.isDirectory || folder.mkdirs())
        val file = File(folder, label.id + ".queue")
        val staging = File.createTempFile("new", ".tmp", folder)
        try {
            staging.writeText(header + "\n" + body)
            require(current())
            Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } finally {
            staging.delete()
        }
        label
    }

    private fun checked(label: QueueLabel): File {
        require(label.valid())
        return File(folder, label.id + ".queue").also { require(readHeader(it) == label) }
    }

    fun open(label: QueueLabel): PlaybackSnapshot = synchronized(lock) {
        val body = checked(label).readText().substringAfter('\n')
        require(body.toByteArray().size <= PlaybackSnapshotStore.MAX_BODY_BYTES)
        val snapshot = requireNotNull(PlaybackSnapshot.parse(body, scope))
        require(snapshot.order.size == label.count && snapshot.shuffle == label.shuffle &&
            snapshot.positionMs == label.ms && snapshot.savedAt == label.saved &&
            snapshot.tracks[snapshot.order[snapshot.pos]].title.take(240) == label.title)
        snapshot
    }

    fun delete(label: QueueLabel, current: () -> Boolean = { true }) = synchronized(lock) {
        val file = checked(label)
        check(current() && file.delete())
    }

    companion object {
        private const val HEADER = 8192
        private val lock = Any()
    }
}


/** Пустая или полностью исчезнувшая подборка не должна затереть текущую.
 * Секунда переходит только к тому же вхождению. */
internal fun PlaybackSnapshot.reopen(offline: Boolean, playable: (Track) -> Boolean): RestoredQueue? {
    if (order.none { playable(tracks[it]) }) return null
    return QueueRestore.plan(this, RestoreMode.QUEUE, pruneUnavailable = offline, isAvailable = playable)
}

package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.blend.SetBuilder
import com.folzy.sonar.core.blend.SetCurve
import com.folzy.sonar.core.model.Track
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Ключ не зависит от названия, порядка и режима отображения. itemId относятся к допущенным исходным местам. */
data class SetList(val kind: String, val id: String = "", val serviceOwner: String? = null, val itemIds: List<String> = emptyList()) {
    internal fun matches(cards: List<SetCard>, tracks: List<Track>): Boolean =
        tracks.size == cards.size && (itemIds.isEmpty() || itemIds.size == tracks.size) && cards.indices.all { slot ->
            val track = tracks[slot]
            val card = cards[slot]
            itemIds.getOrNull(slot) == card.itemId && track.ref == card.ref && track.title == card.title &&
                track.artist == card.artist && track.durationMs == card.durationMs && track.available == card.available
        }

    internal fun cards(tracks: List<Track>): List<SetCard> {
        require(itemIds.isEmpty() || itemIds.size == tracks.size)
        return tracks.mapIndexed { i, row ->
            SetCard(itemIds.getOrNull(i), row.ref, row.title, row.artist, row.durationMs, row.available)
        }
    }
}

@Serializable
data class SetCard(
    val itemId: String?, val ref: String, val title: String, val artist: String, val durationMs: Int, val available: Boolean,
)

@Serializable
internal data class SetReplacement(
    val slot: Int, val ref: String, val durationMs: Int, val stamp: String, val title: String, val artist: String,
)

@Serializable
internal data class SetTransition(
    val from: Int, val to: Int, val kind: String, val outMs: Double? = null,
    val inMs: Double? = null, val overlapMs: Double? = null,
)

@Serializable
internal data class SetVersion(
    val v: Int, val id: String, val createdMs: Long, val source: List<SetCard>, val order: List<Int>, val pins: List<Int>,
    val curve: String, val minutes: Int, val energy: List<Int>?, val replacement: SetReplacement?,
    val transitions: List<SetTransition>, val durationMs: Double?, val beforeRestore: Boolean,
) {
    fun entry() = SetEntry(createdMs, UUID.fromString(id), beforeRestore)

    fun validate() {
        require(v == 1 && UUID.fromString(id).toString() == id && createdMs > 0)
        val size = minOf(source.size, SetBuilder.MAX_TRACKS)
        require(source.isNotEmpty() && source.all { it.ref.isNotBlank() && it.durationMs >= 0 })
        val ids = source.mapNotNull { it.itemId }
        require(ids.isEmpty() || ids.size == source.size && ids.all { it.isNotBlank() } && ids.toSet().size == ids.size)
        require(order.isNotEmpty() && order.all { it in 0 until size } && order.toSet().size == order.size)
        require(pins.toSet().size == pins.size && order.containsAll(pins))
        require(SetCurve.entries.any { it.name.lowercase() == curve } && minutes in BlendSetTime.lengths)
        require(minutes != 0 || order.size == size)
        require(energy == null || energy.size == 3 && energy.all { it in 0..100 })
        require(durationMs == null || durationMs.isFinite() && durationMs > 0)
        replacement?.let { r ->
            require(r.slot in 0 until size && r.ref.isNotBlank() && r.durationMs > 0 && r.stamp.isNotBlank())
            require(source.none { it.ref == r.ref })
        }
        require(transitions.size == order.size - 1)
        transitions.forEachIndexed { index, cut ->
            require(cut.from == order[index] && cut.to == order[index + 1])
            val values = listOf(cut.outMs, cut.inMs, cut.overlapMs)
            if (cut.kind == "unknown") require(values.all { it == null }) else {
                require(cut.kind == "crossfade" || BlendKind.entries.any { it.raw == cut.kind })
                require(values.all { it != null && it.isFinite() && it >= 0.0 })
            }
        }
    }
}

internal fun setStamp(vararg parts: String?): String {
    val text = parts.joinToString("") { it?.let { value -> "${value.length}:$value" } ?: "-:" }
    return MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}

internal data class SetEntry(val createdMs: Long, val id: UUID, val beforeRestore: Boolean) {
    val name get() = "$createdMs-$id-${if (beforeRestore) "b" else "m"}.json"

    companion object {
        fun parse(file: File): SetEntry? {
            if (!file.isFile || file.extension != "json") return null
            val name = file.nameWithoutExtension
            val time = name.substringBefore('-').toLongOrNull() ?: return null
            val uuid = runCatching { UUID.fromString(name.substringAfter('-').substringBeforeLast('-')) }.getOrNull() ?: return null
            return SetEntry(time, uuid, name.endsWith("-b")).takeIf { it.name == file.name }
        }
    }
}

/** Независимые файлы в noBackupFilesDir. Даже при сбое записи остальные версии не перезаписываются. */
internal class SetVersionFiles(root: File, server: String?, owner: String?, list: SetList) {
    private val scope = setStamp(server, owner, list.kind, list.id, list.serviceOwner)
    private val directory = File(root, "set-versions-v1/$scope")

    @Serializable private data class Record(val scope: String, val version: SetVersion)

    fun entries(): List<SetEntry> {
        if (!directory.exists()) return emptyList()
        return checkNotNull(directory.listFiles()).mapNotNull(SetEntry::parse).sortedByDescending { it.createdMs }
    }

    fun read(entry: SetEntry): SetVersion {
        val file = File(directory, entry.name)
        require(file.length() in 1..MAX_BYTES)
        val item = Json.decodeFromString<Record>(file.readText())
        require(item.scope == scope)
        return item.version.also {
            it.validate()
            require(it.id == entry.id.toString() && it.createdMs == entry.createdMs && it.beforeRestore == entry.beforeRestore)
        }
    }

    fun save(version: SetVersion, active: () -> Boolean): SetEntry {
        version.validate()
        val data = Json.encodeToString(Record(scope, version)).toByteArray()
        require(data.size.toLong() in 1..MAX_BYTES)
        val entry = version.entry()
        check(directory.isDirectory || directory.mkdirs())
        val target = File(directory, entry.name)
        val tmp = File.createTempFile(".set-", ".tmp", directory)
        try {
            tmp.outputStream().use { it.write(data); it.fd.sync() }
            check(active() && !target.exists())
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
            return entry
        } finally {
            tmp.delete()
        }
    }

    private companion object { const val MAX_BYTES = 16L * 1024 * 1024 }
}

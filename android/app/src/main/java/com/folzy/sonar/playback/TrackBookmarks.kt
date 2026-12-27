package com.folzy.sonar.playback

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.text.Normalizer
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val recordingRef = Regex("[a-z][a-z0-9]*:[A-Za-z0-9:_-]{1,256}")
private val controls = Regex("[\\x00-\\x1f\\x7f]+")
private val spaces = Regex("[\\s\\p{Z}]+")

internal fun bookmarkLabel(text: String): String {
    val clean = text.replace(controls, " ").trim()
    return clean.substring(0, clean.offsetByCodePoints(0, minOf(80, clean.codePointCount(0, clean.length))))
}

internal fun bookmarkWork(title: String, artist: String): String {
    fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).lowercase().trim().replace(spaces, " ")
    val by = normalized(artist)
    val name = normalized(title)
    return if (by.isBlank() || name.isBlank()) "" else eqLocalId(Json.encodeToString(listOf(by, name)))
}

@Serializable
internal data class Recording(val ref: String, val duration: Long) {
    fun valid() = recordingRef.matches(ref) && duration > 0L
}

internal enum class BookmarkAction { Seek, Ask, Outside, Hidden }

@Serializable
internal data class TrackMoment(
    val id: String, val recording: Recording, val work: String, val at: Long, val label: String,
    val links: List<Recording> = emptyList(),
) {
    fun valid() = UUID.fromString(id).toString() == id && recording.valid() && at in 0L until recording.duration &&
        label == bookmarkLabel(label) && (work.isEmpty() || work.length == 64) &&
        links.all { it.valid() && at < it.duration }

    fun action(version: Recording, currentWork: String): BookmarkAction = when {
        !version.valid() -> BookmarkAction.Hidden
        version == recording || version in links -> BookmarkAction.Seek
        (currentWork.isEmpty() || currentWork != work) && recording.ref != version.ref && links.none { it.ref == version.ref } ->
            BookmarkAction.Hidden
        at >= version.duration -> BookmarkAction.Outside
        else -> BookmarkAction.Ask
    }
}

/** Отдельное локальное хранилище. Снимок очереди, автор, название, ссылки на сайт и обложка сюда не попадают. */
internal class TrackBookmarks(directory: File, server: String?, user: String?) {
    private val owner = eqLocalId(server.orEmpty() + "\u0000" + (user?.let { "u:$it" } ?: "guest"))
    private val file = File(directory, "track-bookmarks-v1/$owner.json")

    fun read(): List<TrackMoment> = synchronized(lock) {
        if (!file.exists()) return@synchronized emptyList()
        Json.decodeFromString<List<TrackMoment>>(file.readText()).also { rows ->
            check(rows.all { it.valid() } && rows.map { it.id }.toSet().size == rows.size)
        }
    }

    fun add(rows: List<TrackMoment>, version: Recording, work: String, at: Long, text: String, live: () -> Boolean): List<TrackMoment> {
        val mark = TrackMoment(UUID.randomUUID().toString(), version, work, at, bookmarkLabel(text))
        require(mark.valid())
        return save(rows, listOf(mark) + rows, live)
    }

    fun bind(rows: List<TrackMoment>, mark: TrackMoment, version: Recording, work: String, live: () -> Boolean): List<TrackMoment> {
        require(mark in rows && mark.action(version, work) == BookmarkAction.Ask)
        return save(rows, rows.map { if (it == mark) it.copy(links = it.links + version) else it }, live)
    }

    fun remove(rows: List<TrackMoment>, mark: TrackMoment, live: () -> Boolean): List<TrackMoment> {
        require(mark in rows)
        return save(rows, rows - mark, live)
    }

    private fun save(before: List<TrackMoment>, next: List<TrackMoment>, live: () -> Boolean): List<TrackMoment> = synchronized(lock) {
        check(live() && read() == before)
        val dir = requireNotNull(file.parentFile)
        check(dir.isDirectory || dir.mkdirs())
        val temp = File.createTempFile("moments-", ".tmp", dir)
        try {
            temp.writeText(Json.encodeToString(next))
            check(live())
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            next
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    private companion object { val lock = Any() }
}

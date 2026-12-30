package com.folzy.sonar.core.importer

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.Track
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

/** Ответы приходят не по порядку. После первого пробела завершёнными считаем только ручные решения. */
internal fun ImportState.completedPrefix(): Int {
    val firstGap = steps.indexOfFirst { it == null }
    return if (firstGap < 0) steps.size else firstGap / ImportPage.SIZE * ImportPage.SIZE
}

internal fun ImportState.atPageBoundary(): ImportState {
    val end = completedPrefix()
    if (end == tracks.size) return this
    return copy(steps = steps.mapIndexed { i, step -> step.takeIf { i < end || i in choices } })
}

private data class SourceRow(
    val ref: String, val title: String, val artist: String, val duration: Int, val explicit: Boolean, val available: Boolean,
)

private fun Track.sourceRow() = SourceRow(ref, title, artist, durationMs, explicit, available)

/** Сначала перечитываем сам источник. Первую изменённую страницу проверяем целиком, хвост строим в новом порядке. */
internal fun ImportState.reconcile(fresh: ImportSource): ImportEvent.Head {
    require(fresh.head.source == head?.source)
    val previous = tracks.map(Track::sourceRow)
    val current = fresh.tracks.map(Track::sourceRow)
    val common = minOf(previous.size, current.size)
    val firstChange = (0 until common).firstOrNull { previous[it] != current[it] } ?: common
    val changed = firstChange != common || previous.size != current.size
    val boundary = if (changed) firstChange / ImportPage.SIZE * ImportPage.SIZE else common
    val keep = minOf(completedPrefix(), boundary)
    val restored = MutableList<ImportStep?>(current.size) { i ->
        if (i >= keep) null else steps[i]?.let {
            if (it.status == ImportStatus.Kept) it.copy(track = fresh.tracks[i]) else it
        }
    }
    val manual = mutableMapOf<Int, Track>()
    if (choices.isNotEmpty()) {
        // Номер вхождения имеет смысл только при том же числе одинаковых записей.
        val oldPositions = previous.indices.groupBy { previous[it] }
        val newPositions = current.indices.groupBy { current[it] }
        for ((key, old) in oldPositions) {
            val positions = newPositions[key] ?: continue
            if (old.size != positions.size) continue
            old.forEachIndexed { occurrence, before ->
                val choice = choices[before] ?: return@forEachIndexed
                val index = positions[occurrence]
                restored[index] = steps[before]?.copy(index = index)
                manual[index] = choice
            }
        }
    }
    val state = ImportState(fresh.head, fresh.tracks, restored, manual)
    return ImportEvent.Head(fresh.head, fresh.tracks, state, changed)
}

@Serializable
private data class ImportDraft(val version: Int = 1, val state: ImportState)

/** Один локальный снимок на профиль. Файл в noBackupFilesDir, без введённой ссылки и данных входа. */
class ImportCheckpoint(directory: File, profile: String) {
    private val file = File(directory, "import-${UUID.nameUUIDFromBytes(profile.toByteArray())}.json")
    private data class Write(val state: ImportState?)
    private val queued = AtomicReference<Write?>(null)
    private var lastHead: ImportHead? = null
    private var lastBoundary = -1

    fun record(progress: ImportProgress) {
        val state = progress.state
        if (progress.saved != null) return clear()
        if (state.head == null || state.head.source.startsWith(ApplePlaylistFile.MARKER + ":")) return
        val boundary = state.completedPrefix()
        if (progress.running && boundary == lastBoundary && lastHead === state.head) return
        lastHead = state.head
        lastBoundary = boundary
        enqueue(state)
    }

    private fun enqueue(state: ImportState?) {
        // Медленный диск не должен удерживать все промежуточные копии большого списка.
        if (queued.getAndSet(Write(state)) != null) return
        writer.execute {
            val latest = queued.getAndSet(null)?.state
            if (latest == null) {
                file.delete()
                return@execute
            }
            val temp = File(file.parentFile, file.name + ".tmp")
            try {
                val json = SonarJson.encodeToString(ImportDraft.serializer(), ImportDraft(state = latest.atPageBoundary()))
                temp.outputStream().use { out ->
                    out.write(json.toByteArray())
                    out.fd.sync()
                }
                Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: IOException) {
                temp.delete()
            }
        }
    }

    fun clear() {
        lastBoundary = -1
        lastHead = null
        enqueue(null)
    }

    suspend fun load(): ImportState? = withContext(dispatcher) {
        if (!file.isFile) return@withContext null
        val snapshot = try {
            SonarJson.decodeFromString(ImportDraft.serializer(), file.readText())
        } catch (_: IOException) {
            return@withContext null
        } catch (_: IllegalArgumentException) {
            return@withContext null
        }
        val state = snapshot.state
        val head = state.head ?: return@withContext null
        if (snapshot.version != 1 || state.steps.size != state.tracks.size ||
            !validSource(head) ||
            state.steps.withIndex().any { (i, step) -> step != null && step.index != i } ||
            state.choices.any { (i, track) -> state.steps.getOrNull(i) == null || !track.available || !ImportMatcher.keepsOwn(track.ref) }
        ) return@withContext null
        state.atPageBoundary()
    }

    private fun validSource(head: ImportHead): Boolean = when (val target = PlaylistImport.target(head.source)) {
        is PlaylistImport.Target.Collection -> head.service != null && head.catalog == null
        is PlaylistImport.Target.Catalog -> target.link.importable && head.service == null && head.catalog == target.link.brand
        else -> false
    }

    private companion object {
        val writer = Executors.newSingleThreadExecutor { task -> Thread(task, "import-checkpoint").apply { isDaemon = true } }
        val dispatcher = writer.asCoroutineDispatcher()
    }
}

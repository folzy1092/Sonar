package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.SetResult
import com.folzy.sonar.core.model.Track
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlin.math.abs

/** Живёт только в черновике. Повторная загрузка под тем же ref требует новой проверки. */
class SetFileVersion internal constructor(
    internal val key: Any, internal val bytes: Long, private val changed: FileTime,
) {
    internal fun stamp() = setStamp(key.toString(), bytes.toString(), changed.toString())
    internal fun matches(other: SetFileVersion?): Boolean =
        other != null && key == other.key && bytes == other.bytes && changed == other.changed
}

internal data class LocalSetTrack(
    val track: Track, val analysis: BlendAnalysis?, val version: SetFileVersion,
    val originals: Map<String, SetFileVersion> = emptyMap(),
)

internal enum class SetSwap { APPLIED, PINNED, TOO_LONG, STALE }

internal data class OfflineSetCheck(
    val total: Int, val missing: List<Int>, val bytes: Long, val analyzed: Int,
    val alternative: LocalSetTrack? = null,
) {
    val ready: Int get() = total - missing.size
}

/** Проверка уже выбранных вхождений. Файлы ищем так же, как плеер, без запроса потока или нового анализа. */
internal class BlendSetOffline(
    private val localFile: (String) -> File?,
    private val localTracks: () -> List<Track>,
    private val savedAnalysis: (String) -> BlendAnalysis?,
) {
    private fun file(track: Track): SetFileVersion? = if (track.available) inspect(track.ref, read = true) else null

    private fun inspect(ref: String, read: Boolean): SetFileVersion? {
        return try {
            val file = localFile(ref)?.canonicalFile ?: return null
            if (file.extension == "part") return null
            val info = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
            if (!info.isRegularFile || info.size() <= 0) return null
            if (read && file.inputStream().use { it.read() } < 0) return null
            SetFileVersion(info.fileKey() ?: file, info.size(), info.lastModifiedTime())
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    /** В версии храним только описание замены, не путь и не байты самого файла. */
    fun recover(snapshot: BlendSetState, replacement: SetReplacement): LocalSetTrack? {
        val card = localTracks().firstOrNull { it.ref == replacement.ref && usable(it) } ?: return null
        if (card.durationMs != replacement.durationMs || card.title != replacement.title ||
            card.artist != replacement.artist || card.ref in snapshot.sourceRefs) return null
        val live = file(card) ?: return null
        if (live.stamp() != replacement.stamp || live.key in sourceFiles(snapshot) {}) return null
        return LocalSetTrack(card, savedAnalysis(card.ref)?.takeIf { it.matches(card) }, live)
    }

    private fun usable(track: Track): Boolean = track.available && track.durationMs > 0

    private fun sameCard(track: Track): Boolean =
        localTracks().firstOrNull { it.ref == track.ref && usable(it) }?.sameRecording(track) == true

    /** За видимыми строками возможны другие имена того же файла. Нужны только метаданные, без анализа. */
    private fun sourceFiles(snapshot: BlendSetState, active: () -> Unit): Sequence<Any> =
        snapshot.sourceRefs.asSequence().mapNotNull { ref ->
            active()
            inspect(ref, read = false)?.key
        }

    /** Нужна ровно одна пропажа, причём та же, и загруженная версия, которую видел пользователь. */
    fun stillAvailable(
        snapshot: BlendSetState, before: List<Int>, missing: Int, offer: LocalSetTrack, active: () -> Unit,
    ): Boolean {
        for (slot in before) {
            active()
            val track = snapshot.tracks[slot]
            val source = file(track)
            if (slot == missing) {
                if (source != null) return false
            } else if (source == null || source.key == offer.version.key ||
                offer.originals[track.ref]?.matches(source) != true
            ) return false
        }
        return offer.version.key !in sourceFiles(snapshot, active) &&
            sameCard(offer.track) && offer.version.matches(file(offer.track))
    }

    fun check(
        snapshot: BlendSetState, result: SetResult, active: () -> Unit = {},
    ): OfflineSetCheck {
        val missing = mutableListOf<Int>()
        val files = mutableMapOf<Any, Long>()
        val originals = mutableMapOf<String, SetFileVersion>()
        var analyzed = 0
        for (row in result.rows) {
            active()
            val slot = requireNotNull(row.slot)
            val track = snapshot.tracks[slot]
            val file = file(track)
            val stale = slot == snapshot.replacedSlot && (file == null ||
                snapshot.replacementVersion?.matches(file) != true || !sameCard(track) ||
                file.key in sourceFiles(snapshot, active))
            if (file == null || stale) missing.add(slot) else {
                files[file.key] = file.bytes
                originals[track.ref] = file
            }
            if (!stale && snapshot.found[track.ref]?.matches(track) == true) analyzed++
        }
        val slot = missing.singleOrNull()
        val alternative = if (slot != null && slot !in snapshot.pins && snapshot.replacedSlot == null) {
            replacement(snapshot, slot, files.keys, active)?.copy(originals = originals)
        } else null
        return OfflineSetCheck(result.rows.size, missing, files.values.sum(), analyzed, alternative)
    }

    /** Первая подходящая карта по разнице длительности. Если карт нет, ближайший доступный файл. */
    private fun replacement(
        snapshot: BlendSetState, slot: Int, files: Set<Any>, active: () -> Unit,
    ): LocalSetTrack? {
        val duration = snapshot.tracks[slot].durationMs
        val pool = localTracks().filter { usable(it) && it.ref !in snapshot.sourceRefs }
            .distinctBy { it.ref }
            .sortedWith(compareBy<Track> { abs(it.durationMs.toLong() - duration) }.thenBy { it.ref })
        if (pool.isEmpty()) return null
        val excluded = sourceFiles(snapshot, active).toHashSet().also { it.addAll(files) }
        var fallback: LocalSetTrack? = null
        for (track in pool) {
            active()
            val file = file(track) ?: continue
            if (file.key in excluded) continue
            val analysis = savedAnalysis(track.ref)?.takeIf { it.matches(track) }
            if (analysis != null) return LocalSetTrack(track, analysis, file)
            if (fallback == null) fallback = LocalSetTrack(track, null, file)
        }
        return fallback
    }
}

internal fun BlendAnalysis.matches(track: Track): Boolean =
    validFor(track.ref) && durationMs > 0 && !(track.durationMs >= 60_000 && durationMs < track.durationMs * 0.6)

/** Данные, влияющие на выбор дорожки и длительность. Обновление обложки или счётчика ничего не меняет. */
internal fun Track.sameRecording(other: Track): Boolean =
    ref == other.ref && title == other.title && artist == other.artist && durationMs == other.durationMs

package com.folzy.sonar.playback.blend

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.blend.SetResult
import com.folzy.sonar.core.model.Track
import java.io.File
import java.io.IOException
import kotlin.math.abs

internal data class LocalSetTrack(val track: Track, val analysis: BlendAnalysis?)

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
    private fun file(track: Track): File? {
        if (!track.available) return null
        return try {
            val file = localFile(track.ref)?.canonicalFile ?: return null
            if (file.extension == "part" || !file.isFile || file.length() <= 0) return null
            file.takeIf { it.inputStream().use { stream -> stream.read() >= 0 } }
        } catch (_: IOException) {
            null
        } catch (_: SecurityException) {
            null
        }
    }

    fun available(track: Track): Boolean = file(track) != null

    fun check(
        snapshot: BlendSetState, result: SetResult, active: () -> Unit = {},
    ): OfflineSetCheck {
        val missing = mutableListOf<Int>()
        val files = hashSetOf<File>()
        var analyzed = 0
        for (row in result.rows) {
            active()
            val slot = requireNotNull(row.slot)
            val track = snapshot.tracks[slot]
            val file = file(track)
            if (file == null) missing.add(slot) else files.add(file)
            if (snapshot.found[track.ref]?.matches(track) == true) analyzed++
        }
        val slot = missing.singleOrNull()
        val alternative = if (slot != null && slot !in snapshot.pins && snapshot.replacedSlot == null) {
            replacement(snapshot, slot, files, active)
        } else null
        return OfflineSetCheck(result.rows.size, missing, files.sumOf { it.length() }, analyzed, alternative)
    }

    /** Первая подходящая карта по разнице длительности. Если карт нет, ближайший доступный файл. */
    private fun replacement(
        snapshot: BlendSetState, slot: Int, files: Set<File>, active: () -> Unit,
    ): LocalSetTrack? {
        val exclude = snapshot.tracks.mapTo(hashSetOf()) { it.ref }
        val duration = snapshot.tracks[slot].durationMs
        val pool = localTracks().filter { it.available && it.ref !in exclude && it.durationMs > 0 }
            .distinctBy { it.ref }
            .sortedWith(compareBy<Track> { abs(it.durationMs.toLong() - duration) }.thenBy { it.ref })
        var fallback: LocalSetTrack? = null
        for (track in pool) {
            active()
            val file = file(track) ?: continue
            if (file in files) continue
            val analysis = savedAnalysis(track.ref)?.takeIf { it.matches(track) }
            if (analysis != null) return LocalSetTrack(track, analysis)
            if (fallback == null) fallback = LocalSetTrack(track, null)
        }
        return fallback
    }
}

internal fun BlendAnalysis.matches(track: Track): Boolean =
    validFor(track.ref) && durationMs > 0 && !(track.durationMs >= 60_000 && durationMs < track.durationMs * 0.6)

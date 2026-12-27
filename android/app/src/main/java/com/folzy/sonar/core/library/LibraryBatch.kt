package com.folzy.sonar.core.library

import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.MOOD_KEYS
import com.folzy.sonar.core.storage.normalizeMoods
import kotlinx.coroutines.CancellationException

internal sealed interface LibraryAction {
    data class Tag(val key: String, val add: Boolean) : LibraryAction
    data class Source(val target: ServiceID?) : LibraryAction
    data class Local(val save: Boolean) : LibraryAction
    data object Repair : LibraryAction
}

internal enum class BatchStatus { Ready, Done, Queued, Failed, Same, Missing, Changed;
    val retry get() = this == Failed || this == Changed || this == Missing
}

internal data class BatchRow(
    val track: Track, val count: Int, val status: BatchStatus = BatchStatus.Ready,
    val before: String = "", val after: String = "", val tags: List<String>? = null, val source: ServiceID? = null,
)

internal interface BatchAccess {
    fun tags(ref: String): List<String>
    fun source(ref: String): ServiceID?
    suspend fun choices(track: Track): List<ServiceID>
    fun saved(ref: String): Boolean
    fun broken(ref: String): Boolean
    fun setTags(ref: String, tags: List<String>): Boolean
    fun setSource(ref: String, source: ServiceID?): Boolean
    fun setLocal(track: Track, save: Boolean): BatchStatus
}

/** В списке выбирают вхождения. У файла, тегов и предпочтения сервиса один ключ на запись. */
internal object LibraryBatch {
    fun rows(tracks: List<Track>): List<BatchRow> = tracks.groupBy { it.ref }.values.map { BatchRow(it.first(), it.size) }

    suspend fun preview(access: BatchAccess, row: BatchRow, action: LibraryAction): BatchRow {
        val track = row.track
        val ref = track.ref
        val base = BatchRow(track, row.count)
        val missing = base.copy(status = BatchStatus.Missing)
        val same = base.copy(status = BatchStatus.Same)
        try {
            if (action is LibraryAction.Tag) {
                val raw = access.tags(ref)
                if (action.key !in MOOD_KEYS || raw.any { it !in MOOD_KEYS }) return base.copy(status = BatchStatus.Changed)
                val tags = normalizeMoods(raw)
                if ((action.key in tags) == action.add) return same
                val next = normalizeMoods(if (action.add) tags + action.key else tags - action.key)
                return base.copy(before = tags.joinToString(), after = next.joinToString(), tags = next)
            }
            val own = ServiceRegistry.serviceOf(ref) ?: return missing
            if (own == ServiceID.Local) return missing
            if (action is LibraryAction.Local) {
                if (action.save && !track.available) return missing
                val saved = access.saved(ref)
                return if (saved == action.save) same else base.copy(before = saved.toString(), after = action.save.toString())
            }
            val pinned = access.source(ref)
            val next = when (action) {
                LibraryAction.Repair -> {
                    if (!access.broken(ref)) return base.copy(status = BatchStatus.Changed)
                    access.choices(track).firstOrNull {
                        it != own && it != pinned && TrackSourcePlan.pin(it.raw) == it
                    } ?: return missing
                }
                is LibraryAction.Source -> {
                    val target = action.target
                    if (target == pinned) return same
                    if (target != null && (TrackSourcePlan.pin(target.raw) != target || target !in access.choices(track))) return missing
                    target
                }
                else -> return missing
            }
            return base.copy(before = pinned?.raw ?: "auto", after = next?.raw ?: "auto", source = next)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return base.copy(status = BatchStatus.Failed)
        }
    }

    suspend fun apply(access: BatchAccess, row: BatchRow, action: LibraryAction, current: () -> Boolean): BatchStatus {
        if (row.status != BatchStatus.Ready) return row.status
        if (!current()) return BatchStatus.Changed
        val next = preview(access, row, action)
        if (!current() || next != row) return BatchStatus.Changed
        val ref = row.track.ref
        return try {
            val ok = when (action) {
                is LibraryAction.Tag -> access.tags(ref).let { normalizeMoods(it).joinToString() == row.before } &&
                    access.setTags(ref, checkNotNull(row.tags))
                is LibraryAction.Local -> return access.setLocal(row.track, action.save)
                is LibraryAction.Source, LibraryAction.Repair -> {
                    if ((access.source(ref)?.raw ?: "auto") != row.before ||
                        action == LibraryAction.Repair && !access.broken(ref)) return BatchStatus.Changed
                    access.setSource(ref, row.source)
                }
            }
            if (ok) BatchStatus.Done else BatchStatus.Failed
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            BatchStatus.Failed
        }
    }
}

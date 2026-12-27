package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

enum class RoomSeedChoice { All, Current, Empty }

/** Меняется при новом вхождении даже с тем же ref, но не при движении часов внутри трека. */
data class RoomSeedOrigin(
    val owner: Long,
    val generation: RoomGeneration,
    val layout: Long,
    val timeline: Long,
    val pos: Int,
    val ref: String?,
) {
    companion object {
        fun of(owner: Long, generation: RoomGeneration, player: PlaybackState) = RoomSeedOrigin(
            owner, generation, player.queueLayoutEpoch, player.timelineEpoch, player.pos, player.current?.ref,
        )
    }
}

/** queue уже в порядке воспроизведения, включая shuffle и строки перед текущей. Дубли не схлопываем. */
class RoomSeedPreview(
    val origin: RoomSeedOrigin,
    player: PlaybackState,
    removed: Set<String> = emptySet(),
) {
    private val eligible = player.queue.withIndex().filter { (_, track) ->
        shareable(track, removed)
    }
    val tracks: List<Track> = eligible.map { it.value }
    val skipped = player.queue.size - tracks.size
    val pos = eligible.indexOfFirst { it.index == origin.pos && it.value.ref == origin.ref }
    val current: Track? get() = tracks.getOrNull(pos)
    val canSendAll = tracks.size in 1..RoomCore.MAX_QUEUE
    val defaultChoice = when {
        canSendAll -> RoomSeedChoice.All
        current != null -> RoomSeedChoice.Current
        else -> RoomSeedChoice.Empty
    }

    /** Секунду фиксируем при подтверждении. Для повтора используем уже готовый запрос целиком. */
    fun prepare(choice: RoomSeedChoice, positionMs: Long, playing: Boolean, invite: List<String> = emptyList()): RoomSeed {
        val refs = when (choice) {
            RoomSeedChoice.All -> {
                require(canSendAll)
                tracks.map { it.ref }
            }
            RoomSeedChoice.Current -> listOf(requireNotNull(current).ref)
            RoomSeedChoice.Empty -> emptyList()
        }
        val keepAnchor = current != null && refs.isNotEmpty()
        return RoomSeed(
            origin, choice, UUID.randomUUID().toString(), refs,
            if (choice == RoomSeedChoice.All && keepAnchor) pos else 0,
            if (keepAnchor) positionMs.coerceIn(0L, 86_400_000L) else 0L,
            playing && keepAnchor, invite.toList(),
        )
    }

    companion object {
        // То же правило, что rooms.catalog_ref. Пути, адреса потоков и метаданные в запрос не попадают.
        internal fun shareable(track: Track, removed: Set<String>) =
            track.available && track.ref !in removed && catalogRef.matches(track.ref)

        private val catalogRef = Regex("(?:sc|ym):[0-9]{1,24}|yt:[a-zA-Z0-9_-]{1,32}|sp:[a-zA-Z0-9]{1,32}|vk:-?[0-9]{1,20}_[0-9]{1,20}")
    }
}

/** Не сериализуем объект целиком. Состав каждого запроса задан отдельно, включая разрешённые поля. */
class RoomSeed internal constructor(
    val origin: RoomSeedOrigin,
    val choice: RoomSeedChoice,
    val requestId: String,
    val refs: List<String>,
    val pos: Int,
    val positionMs: Long,
    val playing: Boolean,
    val invite: List<String>,
) {
    fun sameSelection(other: RoomSeed): Boolean =
        origin == other.origin && choice == other.choice && invite == other.invite && refs == other.refs && pos == other.pos

    suspend fun send(
        current: () -> Boolean,
        part: suspend (JsonObject) -> JsonObject,
        finish: suspend (JsonObject) -> Room,
    ): Room? {
        suspend fun valid(): Boolean {
            currentCoroutineContext().ensureActive()
            return current()
        }
        for ((index, batch) in refs.chunked(100).withIndex()) {
            if (!valid()) return null
            val ack = part(buildJsonObject {
                put("request_id", requestId)
                put("total", refs.size)
                put("part", index)
                put("refs", JsonArray(batch.map(::JsonPrimitive)))
            })
            if (ack["part"] != JsonPrimitive(index) || ack["total"] != JsonPrimitive(refs.size)) throw ApiError.badResponse
        }
        if (!valid()) return null
        val room = finish(buildJsonObject {
            put("request_id", requestId)
            put("total", refs.size)
            put("pos", pos)
            put("position_ms", positionMs)
            put("playing", playing)
            put("invite", JsonArray(invite.map(::JsonPrimitive)))
        })
        return if (valid()) room else null
    }
}

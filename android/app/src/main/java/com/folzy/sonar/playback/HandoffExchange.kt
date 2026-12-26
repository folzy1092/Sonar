package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Только открытые поля карточки. Адрес потока и данные входа остаются на каждом устройстве. */
@Serializable
internal data class HandoffCard(
    val ref: String, val title: String, val artist: String,
    @SerialName("duration_ms") val durationMs: Int, val explicit: Boolean,
) {
    fun valid() = ref.matches(Regex("(sc|ym|sp|yt|ytm):[A-Za-z0-9_-]{1,160}")) &&
        title.isNotBlank() && title.length <= 512 && artist.length <= 512 && durationMs in 1..86_400_000

    fun track() = Track(ref, title, artist, durationMs = durationMs, explicit = explicit)
    fun compatible(actual: Long) = actual > 0 && actual in durationMs - 1000L..durationMs + 1000L
}

@Serializable
internal data class HandoffReply(
    val phase: String, val id: String = "", val track: HandoffCard? = null,
    @SerialName("position_ms") val position: Long = -1,
    @SerialName("remaining_ms") val remaining: Long = 0,
)

internal data class HandoffOffer(val id: String, val track: HandoffCard, val position: Long, val deadline: Long)

@Serializable
internal data class HandoffRequest(
    val action: String, val id: String? = null, val target: String? = null, val track: HandoffCard? = null,
    @SerialName("position_ms") val position: Long? = null, val ref: String? = null,
    @SerialName("duration_ms") val duration: Long? = null,
)

internal interface HandoffSender {
    val track: HandoffCard
    fun position(): Long?
    fun pause(): Long?
    fun stillPaused(): Boolean
    fun restore()
}

internal interface HandoffReceiver {
    suspend fun prepare(track: HandoffCard): Long?
    suspend fun start(position: Long): Boolean
    fun playing(): Boolean
    fun silence()
    fun finish(confirmed: Boolean)
}

internal enum class HandoffResult { Done, Cancelled, Incompatible, Error }

/** Часы — монотонные. Срок начинается перед запросом, чтобы не прибавлять время доставки к разрешению на звук. */
internal class HandoffExchange(
    private val call: suspend (HandoffRequest) -> HandoffReply,
    private val now: () -> Long,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    private suspend fun ask(request: HandoffRequest, timeout: Long): HandoffReply? {
        if (timeout <= 0) return null
        return try { withTimeoutOrNull(minOf(3_000, timeout)) { call(request) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { null }
    }

    private fun HandoffReply.offer(start: Long): HandoffOffer? {
        val card = track ?: return null
        if (phase != "offered" || id.isBlank() || !card.valid() || position !in 0 until card.durationMs.toLong() ||
            remaining !in 1..60_000 || start + remaining <= now()) return null
        return HandoffOffer(id, card, position, start + remaining)
    }

    suspend fun inbox(): HandoffOffer? {
        val start = now()
        val reply = checkNotNull(ask(HandoffRequest("inbox"), 3_000))
        return if (reply.phase == "none") null else checkNotNull(reply.offer(start))
    }

    private suspend fun step(request: HandoffRequest, offer: HandoffOffer, deadline: Long): HandoffReply? {
        val reply = ask(request, deadline - now()) ?: return null
        return reply.takeIf { it.id == offer.id && it.track == offer.track && it.position in 0 until offer.track.durationMs.toLong() }
    }

    suspend fun cancel(offer: HandoffOffer): HandoffResult = withContext(NonCancellable) {
        // Если ответ release/playing пропал, сервер отличает совершившийся переход от отмены.
        val end = now() + 17_000
        while (now() < end) {
            val reply = step(HandoffRequest("cancel", offer.id), offer, end)
                ?: step(HandoffRequest("status", offer.id), offer, end)
            when (reply?.phase) {
                "playing" -> return@withContext HandoffResult.Done
                "expired", "cancelled" -> return@withContext HandoffResult.Cancelled
            }
            sleep(800)
        }
        HandoffResult.Error
    }

    suspend fun send(target: String, sender: HandoffSender): HandoffResult {
        val card = sender.track
        val start = now()
        val position = sender.position()
        if (target.isBlank() || !card.valid() || position == null || position !in 0 until card.durationMs.toLong()) {
            return HandoffResult.Incompatible
        }
        val offer = ask(HandoffRequest("offer", target = target, track = card, position = position), 3_000)
            ?.offer(start)?.takeIf { it.track == card } ?: return HandoffResult.Error
        var deadline = offer.deadline
        var pause: Long? = null
        var finished = false
        try {
            var command = HandoffRequest("status", offer.id)
            while (now() < deadline) {
                if (pause == null && sender.position() == null) return HandoffResult.Cancelled
                if (command.action == "release" && !sender.stillPaused()) return HandoffResult.Cancelled
                if (command.action == "status") sleep(800)
                val before = now()
                val reply = step(command, offer, deadline)
                command = HandoffRequest("status", offer.id)
                when (reply?.phase) {
                    "playing" -> {
                        finished = true
                        return HandoffResult.Done
                    }
                    "cancelled", "expired" -> {
                        finished = true
                        if (pause != null) sender.restore()
                        return HandoffResult.Cancelled
                    }
                    "ready" -> {
                        if (before + reply.remaining <= now()) break
                        if (pause == null) pause = sender.pause() ?: return HandoffResult.Cancelled
                        command = HandoffRequest("release", offer.id, ref = card.ref, position = pause)
                        deadline = before + reply.remaining.coerceIn(0, 15_000)
                    }
                    "released" -> deadline = before + reply.remaining.coerceIn(0, 15_000)
                }
            }
            return HandoffResult.Error
        } finally {
            if (!finished && cancel(offer) == HandoffResult.Cancelled && pause != null) sender.restore()
        }
    }

    suspend fun receive(offer: HandoffOffer, receiver: HandoffReceiver): HandoffResult {
        var confirmed = false
        var closed = false
        var started = false
        try {
            val duration = withTimeoutOrNull(offer.deadline - now()) { receiver.prepare(offer.track) }
            if (duration == null || !offer.track.compatible(duration)) return HandoffResult.Incompatible
            val ready = HandoffRequest("ready", offer.id, ref = offer.track.ref, duration = duration)
            var command = ready
            var deadline = offer.deadline
            while (now() < deadline) {
                if (command.action == "status") sleep(minOf(800L, deadline - now()))
                if (started && !receiver.playing()) return HandoffResult.Cancelled
                val before = now()
                val reply = step(command, offer, deadline)
                command = HandoffRequest("status", offer.id)
                when (reply?.phase) {
                    "playing" -> {
                        confirmed = started && receiver.playing()
                        closed = true
                        return if (confirmed) HandoffResult.Done else HandoffResult.Error
                    }
                    "expired", "cancelled" -> {
                        closed = true
                        return HandoffResult.Cancelled
                    }
                    "offered" -> if (!started) command = ready
                    "ready" -> deadline = before + reply.remaining.coerceIn(0, 15_000)
                    "released" -> {
                        deadline = before + reply.remaining.coerceIn(0, 15_000) - 500
                        if (reply.position >= duration || deadline <= now()) return HandoffResult.Incompatible
                        if (!started) {
                            started = withTimeoutOrNull(deadline - now()) { receiver.start(reply.position) } == true
                            if (!started || !receiver.playing()) return HandoffResult.Incompatible
                        }
                        command = HandoffRequest("playing", offer.id)
                    }
                }
            }
            return HandoffResult.Error
        } finally {
            if (!closed) {
                if (started) receiver.silence() else receiver.finish(false)
                confirmed = cancel(offer) == HandoffResult.Done && started
            }
            if (started || closed) receiver.finish(confirmed)
        }
    }
}

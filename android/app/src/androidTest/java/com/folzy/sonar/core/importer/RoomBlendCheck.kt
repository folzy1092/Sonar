package com.folzy.sonar.core.importer

import android.os.Handler
import android.util.Log
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.rooms.RoomAnchor
import com.folzy.sonar.core.rooms.RoomBlend
import com.folzy.sonar.core.rooms.RoomCommand
import com.folzy.sonar.core.rooms.RoomControl
import com.folzy.sonar.core.rooms.RoomCore
import com.folzy.sonar.core.rooms.RoomLimit
import com.folzy.sonar.core.rooms.RoomList
import com.folzy.sonar.core.rooms.RoomLive
import com.folzy.sonar.core.rooms.RoomLiveDeps
import com.folzy.sonar.core.rooms.RoomMember
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.blend.BlendPlayerDeck
import com.folzy.sonar.playback.blend.ServiceDecks
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Только тестовая офлайн-установка Studio 90. Подменяем снимки комнаты, не плеер или его часы. */
@UnstableApi
internal suspend fun checkRoomBlend(): String = withContext(Dispatchers.Main) {
    val state = PlaybackService.state
    val before = state.first { it.fromSnapshot && it.current != null }
    check(!before.isPlaying && SonarApp.offline.isOn && SonarApp.account.user == null &&
        before.queue.all { it.ref.matches(Regex("sc:studio[0-9]+")) })
    val tracks = before.queue.associateBy { it.ref }
    val a = tracks.getValue("sc:studio17")
    val b = tracks.getValue("sc:studio9")
    check(listOf(a, b).all { it.durationMs >= 60_000 && SonarApp.offline.isAvailable(it.ref) })
    val service = checkNotNull(PlaybackCommands.handoffService())
    val live = SonarApp.rooms
    check(live.room.value == null)
    val field = RoomLive::class.java.getDeclaredField("deps").apply { isAccessible = true }
    val real = field.get(live) as RoomLiveDeps
    val room = RoomCore.newRoom("r6", RoomMember("host"), listOf(a.ref, b.ref), live.now()).copy(
        leader = "guest", members = listOf(RoomMember("host"), RoomMember("guest")),
        anchor = RoomAnchor(live.now(), a.durationMs - 9_000L),
    )
    val messages = mutableListOf<JsonObject>()
    val fixture = object : RoomLiveDeps by real {
        override fun me() = "guest"
        override fun ownerGeneration() = 100L
        override fun usable() = true
        override suspend fun list() = RoomList(listOf(room), emptyList())
        override suspend fun limits() = RoomLimit(4, 8, blend = true)
        override suspend fun fetchTracks(refs: List<String>) = tracks.filterKeys { it in refs }
        override fun keepSocket(on: Boolean) = Unit
        override fun connected() = true
        override suspend fun send(text: String) {
            val message = SonarJson.parseToJsonElement(text).jsonObject
            (message["op"] as? JsonObject)?.let { messages += it }
        }
    }
    suspend fun waitFor(step: String, test: () -> Boolean) {
        Log.i("SonarR6", "wait $step")
        withTimeout(15_000) { while (!test()) delay(25) }
        Log.i("SonarR6", "pass $step")
    }
    field.set(live, fixture)
    try {
        check(live.load())
        waitFor("A") { service.inRoom && service.exo.playbackState == Player.STATE_READY &&
            service.exo.currentMediaItem?.mediaId == a.ref }
        val first = service.exo
        val decks = PlaybackService::class.java.getDeclaredField("decks")
            .apply { isAccessible = true }.get(service) as ServiceDecks
        val second = (decks.standby as BlendPlayerDeck).exo
        val gains = (0..32).map { i ->
            if (i == 32) listOf(0.0, 1.0) else listOf(cos(i * Math.PI / 64), sin(i * Math.PI / 64))
        }
        val plan = RoomBlend("b2", "preparing", "q0", "q1", 1, a.durationMs.toLong(),
            a.durationMs - 6_000L, 0L, b.durationMs.toLong(), 6_000L, null, gains, listOf(1.0, 1.0), listOf("host"))
        live.onState(room.copy(rev = 2, blend = plan))
        waitFor("ready") { messages.isNotEmpty() }
        check(messages.first()["ready"].toString() == "true" && !second.isPlaying &&
            second.playbackState == Player.STATE_READY && second.currentMediaItem?.mediaId == b.ref)
        val anchor = RoomAnchor(live.now(), room.anchor.position)
        val armed = room.copy(rev = 3, playing = true, anchor = anchor,
            blend = plan.copy(stage = "armed", ready = listOf("host", "guest"), start = anchor.serverTs + 3_000))
        live.onState(armed)
        waitFor("overlap") { first.isPlaying && second.isPlaying && second.volume in 0.15f..0.6f && first.volume > 0.65f }
        val cutA = first.currentPosition
        val cut = second.currentPosition
        Log.i("SonarR6", "overlap A=$cutA/${first.volume} B=$cut/${second.volume}")
        val targetA = RoomCore.anchorPosition(armed, live.now())
        val targetB = plan.bIn + targetA - plan.aOut
        withTimeout(1_000) {
            live.transport(armed.id, RoomCommand.Toggle, RoomControl.Room)
            waitFor("hold") { live.localPaused.value && !first.playWhenReady && !second.playWhenReady }
            // playWhenReady меняется сразу. Дожидаемся обработки pause обеими деками
            // и доставки их последних позиций на главный поток до начала замера.
            listOf(first, second).map { deck ->
                val paused = CompletableDeferred<Unit>()
                val main = Handler(deck.applicationLooper)
                check(Handler(deck.playbackLooper).post { main.post { paused.complete(Unit) } })
                paused
            }.forEach { it.await() }
        }
        val heldA = first.currentPosition
        val heldB = second.currentPosition
        // Отчёт при паузе может догнать часы комнаты. На каждом шаге проверяем
        // и исходный диапазон, и позицию после подтверждения, чтобы не сложить два допуска.
        fun checkHold(positionA: Long, positionB: Long) {
            check(live.room.value?.playing == true && live.localPaused.value &&
                !first.playWhenReady && !second.playWhenReady && !first.isPlaying && !second.isPlaying &&
                first.playbackState == Player.STATE_READY && second.playbackState == Player.STATE_READY &&
                first.currentMediaItem?.mediaId == a.ref && second.currentMediaItem?.mediaId == b.ref &&
                positionA > cutA - 200 && positionA < maxOf(cutA, targetA) + 200 &&
                positionB > 0 && positionB > cut - 200 && positionB < maxOf(cut, targetB) + 200 &&
                abs(positionA - heldA) < 200 && abs(positionB - heldB) < 200) {
                "hold cut=$cutA/$cut target=$targetA/$targetB A=$heldA/$positionA B=$heldB/$positionB"
            }
        }
        Log.i("SonarR6", "paused cut=$cutA/$cut target=$targetA/$targetB A=$heldA B=$heldB")
        checkHold(heldA, heldB)
        repeat(13) {
            delay(50)
            checkHold(first.currentPosition, second.currentPosition)
        }
        Log.i("SonarR6", "held cut=$cut A=${first.currentPosition} B=${second.currentPosition}")
        live.resyncNow()
        waitFor("resume") { first.isPlaying && second.isPlaying && second.volume > 0.25f &&
            second.currentPosition > maxOf(cut, heldB) + 450 }
        val drift = abs(second.currentPosition - (RoomCore.anchorPosition(armed, live.now()) - plan.aOut))
        check(drift < 350)
        waitFor("finish") { messages.any { it["type"].toString() == "\"blend.finish\"" } }
        check(messages.none { it["type"].toString() in listOf("\"next\"", "\"pause\"", "\"play\"") })
        delay(150)
        val now = live.now()
        val position = RoomCore.anchorPosition(armed, now) - plan.aOut
        live.onState(armed.copy(blend = null, pos = 1, rev = 4, anchor = RoomAnchor(now, position)))
        waitFor("transfer") { service.exo === second && second.isPlaying &&
            state.value.current?.ref == b.ref && first.currentMediaItem == null }
        val transfer = second.currentPosition
        check(transfer > 5_650 && abs(transfer - position) < 400)
        live.leave()
        waitFor("personal") { state.value.queue == before.queue && state.value.pos == before.pos &&
            !state.value.isPlaying && !service.inRoom }
        "R6 local A+B, cut=$cut ms, pause A=$heldA B=$heldB ms, drift=$drift ms, transfer=$transfer ms, personal restored"
    } finally {
        live.leave()
        field.set(live, real)
        live.syncUsable()
    }
}

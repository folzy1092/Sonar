package com.folzy.sonar.core.importer

import android.app.Instrumentation
import android.content.Intent
import android.provider.Settings
import androidx.media3.common.Player
import com.folzy.sonar.SonarActivity
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.model.StreamSource
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlaybackSnapshot
import com.folzy.sonar.playback.QueueRestore
import com.folzy.sonar.playback.queueOrigins
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.playback.RestoreMode
import com.folzy.sonar.playback.UpcomingRowTarget
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** AND-02. Запускать на чистом тестовом AVD в авиарежиме, без профиля и личной очереди. */
internal suspend fun Instrumentation.checkQueueRecovery(directory: File): String {
    check(android.os.Build.MODEL.contains("sdk", ignoreCase = true))
    check(Settings.Global.getInt(targetContext.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    val account = PlaybackService.accountKey()
    val store = SonarApp.playbackSnapshots
    check(account == PlaybackService.LOCAL_ACCOUNT && store.currentSeq(account) == null)
    val tracks = listOf(900, 101, 102, 101, 901, 103).map { Track("sc:$it", "Проверка $it", "Sonar", durationMs = 60000) }
    val source = PlaybackSnapshot(account = account, seq = 1, savedAt = System.currentTimeMillis(), tracks = tracks,
        order = listOf(0, 2, 3, 4, 1, 5), pos = 2, positionMs = 42000, shuffle = true, repeat = RepeatMode.Off)
    val local = checkNotNull(QueueRestore.plan(source, RestoreMode.QUEUE, pruneUnavailable = true) {
        it.ref !in setOf("sc:900", "sc:901")
    })
    check(local.order == listOf(2, 3, 1, 5))
    val saved = source.copy(order = local.order, pos = local.pos)
    check(store.save(account, saved.seq, PlaybackSnapshot.encode(saved)))

    val wav = File.createTempFile("queue", ".wav", directory)
    val rate = 24000
    val bytes = rate * 60 * 2
    val header = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
    header.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
        .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
        .put("data".toByteArray()).putInt(bytes)
    wav.writeBytes(header.array())
    val release = CompletableDeferred<Unit>()
    val entered = CompletableDeferred<Unit>()
    val original = PlaybackService.resolve
    val requests = java.util.concurrent.ConcurrentLinkedQueue<String>()
    try {
        startActivitySync(Intent(targetContext, SonarActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        targetContext.startService(Intent(targetContext, PlaybackService::class.java))
        PlaybackService.resolve = { track, _, _, _ ->
            requests.add(track.ref)
            entered.complete(Unit)
            release.await()
            StreamSource.File(android.net.Uri.fromFile(wav).toString(), "PCM")
        }
        return withContext(Dispatchers.Main) {
            withTimeout(15000) { while (PlaybackCommands.handoffService() == null) delay(50) }
            val service = checkNotNull(PlaybackCommands.handoffService())
            check(service.order == local.order && service.order[service.pos] == 3) { "restore ${service.order} / ${service.pos}" }
            check(service.exo.mediaItemCount == 0 && service.snapshotPositionMs() == 42000L)
            service.previous()
            check(service.snapshotPositionMs() == 0L && service.pos == 1)
            service.seek(42000)
            service.toggle()
            withTimeout(5000) { entered.await() }
            service.pause()
            service.seek(37000)
            check(service.loading && service.snapshotPositionMs() == 37000L && service.exo.mediaItemCount == 0)
            val epoch = PlaybackService.state.value.queueLayoutEpoch
            service.moveUpcoming(UpcomingRowTarget(2, epoch), toEnd = true)
            check(service.order == listOf(2, 3, 5, 1)) { "move ${service.order}" }
            service.jumpToQueueRow(2, epoch)
            check(service.pos == 1 && service.snapshotPositionMs() == 37000L)
            release.complete(Unit)
            withTimeout(10000) { while (service.loading || service.exo.playbackState != Player.STATE_READY) delay(50) }
            check(!service.exo.playWhenReady && service.snapshotPositionMs() in 36900L..37100L)
            suspend fun verifyPreload() {
                withTimeout(5000) { while (service.exo.mediaItemCount != 2) delay(50) }
                check(service.exo.getMediaItemAt(1).mediaId == "sc:103")
            }
            verifyPreload()
            check(requests.toList() == listOf("sc:101", "sc:103"))
            service.setShuffle(false)
            check(service.order == listOf(1, 2, 3, 5) && service.order[service.pos] == 3)
            verifyPreload()
            check(requests.toList() == listOf("sc:101", "sc:103", "sc:103"))
            val restored = "dup 3, 42000 -> 0 -> 37000 ms, stale tap dropped, paused ${service.order}, requests $requests"
            val lists = SonarApp.playlists
            val originalLimit = lists.limited
            check(!originalLimit())
            val rows = (1..502).map { index ->
                Track("sc:${if (index == 501) 500 else index}", "Запись $index", "Sonar", durationMs = 60_000)
            }
            val id = checkNotNull(lists.createSetCopy("Проверка очереди", rows))
            try {
                val selection = lists.selection(checkNotNull(lists.playlist(id)), lists.ownerGeneration(), false)
                val visible = listOf(498, 499, 500, 501)
                val links = selection.queueOrigins(visible, visible)
                // До конца 23 секунды, то есть уже внутри окна предварительной загрузки.
                service.startQueue(visible.map(rows::get), 1, "Проверка", startMs = 37000, sources = links)
                withTimeout(15000) {
                    while (!service.exo.isPlaying || service.exo.mediaItemCount != 2) delay(50)
                }
                check(service.exo.getMediaItemAt(1).mediaId == "sc:500")
                val allowed = links.playlists.getValue(1).queueId
                val forbidden = links.playlists.getValue(2).queueId
                check(allowed != forbidden)
                // Две копии одного ref. Убираем допуск именно у подготовленного B.
                lists.limited = { true }
                check(!service.canPrepareNext())
                lists.rename(id, "Только первые 500")
                withTimeout(6000) {
                    while (service.order.size != 2 || service.exo.mediaItemCount > 1) delay(50)
                }
                check(service.origins.playlists[service.order[service.pos]]?.queueId == allowed)
                check(service.order.none { service.origins.playlists[it]?.queueId == forbidden })
                check(service.exo.isPlaying)
                service.pause()
                lists.limited = { false }
                lists.rename(id, "Весь список")
                withTimeout(6000) { while (service.order.size != 4) delay(50) }
                check(!service.exo.playWhenReady)
                service.startQueue(visible.map(rows::get), 2, "Проверка", sources = links)
                withTimeout(15000) { while (!service.exo.isPlaying || service.loading) delay(50) }
                check(service.origins.playlists[service.order[service.pos]]?.queueId == forbidden)
                lists.limited = { true }
                lists.rename(id, "Доигрывание")
                withTimeout(6000) { while (service.order.size != 3) delay(50) }
                check(service.exo.isPlaying && !service.canPrepareNext())
                service.pause()
                withTimeout(6000) { while (service.order.size != 2) delay(50) }
                check(!service.exo.playWhenReady && !service.exo.isPlaying)
                check(service.order.none { service.origins.playlists[it]?.queueId == forbidden })
                "$restored. T04/T10/T12 preload 501 dropped, 500 playing, 4 restored paused, 501 stopped on pause"
            } finally {
                lists.limited = originalLimit
                lists.delete(id)
            }
        }
    } finally {
        PlaybackService.resolve = original
        release.cancel()
        wav.delete()
    }
}

package com.folzy.sonar.core.importer

import android.content.Context
import com.folzy.sonar.SonarApp
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.QueueBatch
import com.folzy.sonar.playback.QueueOrigins
import com.folzy.sonar.playback.QueuePlacement
import com.folzy.sonar.playback.QueueShelf
import com.folzy.sonar.playback.RestoredQueue
import com.folzy.sonar.playback.reopen
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Эмулятор Studio. Работаем только с приостановленной синтетической очередью и в конце возвращаем её без запуска. */
internal suspend fun checkQueueWorkspace(context: Context): String = withContext(Dispatchers.Main) {
    val state = PlaybackService.state
    val before = state.first { it.fromSnapshot && it.current != null }
    check(!before.isPlaying && SonarApp.offline.isOn && SonarApp.account.user == null)
    check(before.queue.size == 3 && before.queue.all { it.ref.matches(Regex("sc:(studio|set)[0-9]+")) })
    val service = checkNotNull(PlaybackCommands.handoffService())
    val capture = checkNotNull(service.captureQueue(before))
    val original = RestoredQueue(capture.tracks, capture.order, capture.position, capture.time, capture.shuffle,
        capture.repeat, capture.context, capture.origins)
    val temp = withContext(Dispatchers.IO) { Files.createTempDirectory(context.cacheDir.toPath(), "queues").toFile() }
    val shelf = QueueShelf(temp, null, null)
    try {
        val (a, b, c) = before.queue
        val sample = original.copy(tracks = listOf(a, b, a, c), order = listOf(0, 2, 1, 3), pos = 1, positionMs = 7000L,
            origins = QueueOrigins(manual = setOf(1)), shuffle = false, context = "Studio")
        check(service.openQueue(before, sample))
        check(service.planInsertion(state.value, b, QueuePlacement.Manual, null))
        val inserted = state.value
        check(inserted.queue == listOf(a, a, b, b, c))
        service.pinUpcoming(QueueBatch(inserted.queueLayoutEpoch, inserted.accountGeneration, setOf(3, 4)), true, inserted.pos)
        service.setShuffle(true)
        val pinned = state.value
        check(pinned.pos == 0 && pinned.queue.take(3) == listOf(a, b, c))
        check(pinned.queueOrigins.pinned == setOf(1, 2))
        val saved = checkNotNull(service.captureQueue(pinned))
        val label = withContext(Dispatchers.IO) { shelf.save("Studio", saved) }
        check(service.openQueue(pinned, original))
        val again = withContext(Dispatchers.IO) { checkNotNull(shelf.open(label).reopen(true) { true }) }
        check(service.openQueue(state.value, again))
        delay(1200)
        val seen = state.value
        check(seen.queue == pinned.queue && seen.queueOrigins == pinned.queueOrigins && seen.pos == 0 && seen.shuffle)
        check(seen.positionMs == 7000L && seen.fromSnapshot && !seen.isPlaying && !service.exo.playWhenReady)
        check(checkNotNull(service.captureQueue(seen)).order == saved.order)
        "queue-workspace planned pinned duplicated shuffled reopened paused"
    } finally {
        check(service.openQueue(state.value, original))
        check(state.value.queue == before.queue && state.value.pos == before.pos && state.value.positionMs == before.positionMs)
        // Instrumentation завершает процесс сразу. Дождаться записи исходной очереди,
        // иначе холодный старт может увидеть результат теста вместо очереди до него.
        val saved = CompletableDeferred<Unit>()
        SonarApp.playbackSnapshots.enqueue { saved.complete(Unit) }
        saved.await()
        withContext(Dispatchers.IO) { temp.deleteRecursively() }
    }
}

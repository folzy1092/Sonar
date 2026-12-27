package com.folzy.sonar.core.importer

import android.content.Context
import com.folzy.sonar.SonarApp
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.QueueShelf
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.playback.RestoredQueue
import com.folzy.sonar.playback.reopen
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Только подготовка воспроизводимых данных. Переходы и жесты затем делает обычная сборка приложения. */
internal suspend fun checkDemoQueue(context: Context, mode: String): String = withContext(Dispatchers.Main) {
    val before = PlaybackService.state.first { it.fromSnapshot && it.current != null }
    check(!before.isPlaying && SonarApp.offline.isOn && SonarApp.account.user == null &&
        before.queue.all { it.ref.matches(Regex("sc:studio[0-9]+")) })
    val service = checkNotNull(PlaybackCommands.handoffService())
    val archive = QueueShelf(File(context.noBackupFilesDir, "test-demo-03"), "studio", null)
    val saved = withContext(Dispatchers.IO) { archive.labels().singleOrNull() } ?: run {
        check(mode != "demo-return" && before.queue.size == 3 && before.context == "Studio 90")
        val current = checkNotNull(service.captureQueue(before))
        withContext(Dispatchers.IO) { archive.save("before", current) }
    }
    val original = withContext(Dispatchers.IO) {
        checkNotNull(archive.open(saved).reopen(true) { SonarApp.offline.isAvailable(it.ref) })
    }
    val source = original.tracks.associateBy { it.ref }
    val tracks = listOf(17, 9, 17, 9, 41, 9).map { source.getValue("sc:studio$it") }
    val sample = RestoredQueue(tracks, tracks.indices.toList(), 0, if (mode == "demo-blend") 69_000L else 12_000L,
        false, RepeatMode.Off, "Studio 90")
    val target = if (mode == "demo-return") original else sample
    check(service.openQueue(before, target))
    val written = CompletableDeferred<Unit>()
    SonarApp.playbackSnapshots.enqueue { written.complete(Unit) }
    written.await()
    if (mode == "demo-return") withContext(Dispatchers.IO) { archive.delete(saved) }
    "$mode entries=${target.order.size} position=${target.pos} ms=${target.positionMs} paused"
}

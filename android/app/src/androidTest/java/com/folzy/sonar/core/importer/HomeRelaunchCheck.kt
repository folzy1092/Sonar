package com.folzy.sonar.core.importer

import android.content.Context
import com.folzy.sonar.SonarApp
import com.folzy.sonar.features.home.HomeResume
import com.folzy.sonar.playback.AlbumOrigin
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.QueueLibrary
import com.folzy.sonar.playback.QueueShelf
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.playback.RestoredQueue
import com.folzy.sonar.playback.reopen
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Два независимых процесса. Исходная очередь тестового AVD остаётся в отдельной именованной копии до возврата. */
internal suspend fun checkHomeRelaunch(context: Context, restore: Boolean): String = withContext(Dispatchers.Main) {
    val state = PlaybackService.state
    val before = state.first { it.fromSnapshot && it.current != null }
    check(!before.isPlaying && SonarApp.offline.isOn && SonarApp.account.user == null)
    check(before.queue.all { it.ref.matches(Regex("sc:studio[0-9]+")) })
    val service = checkNotNull(PlaybackCommands.handoffService())
    val archive = QueueShelf(File(context.noBackupFilesDir, "test-k02"), "studio", null)
    suspend fun flush() {
        val written = CompletableDeferred<Unit>()
        SonarApp.playbackSnapshots.enqueue { written.complete(Unit) }
        written.await()
    }
    if (!restore) {
        check(before.queue.size == 3 && before.context == "Studio 90")
        val capture = checkNotNull(service.captureQueue(before))
        withContext(Dispatchers.IO) { archive.save("before", capture) }
        val (a, b, c) = before.queue
        val tracks = listOf(b, b, a, c)
        val sample = RestoredQueue(tracks, listOf(3, 0, 1, 2), 2, 14789L, true, RepeatMode.Off,
            "Studio K02", AlbumOrigin.origins("scalb:71", tracks, tracks.indices.toList()))
        check(service.openQueue(before, sample))
        flush()
        "home-write album duplicate queue=3/4 source=2/4"
    } else {
        check(before.context == "Studio K02" && before.queue.size == 4)
        val (label, original) = withContext(Dispatchers.IO) {
            val saved = archive.labels().single()
            saved to checkNotNull(archive.open(saved).reopen(true) { SonarApp.offline.isAvailable(it.ref) })
        }
        try {
            val resume = checkNotNull(HomeResume.resolve(before, PlaybackCommands.accountGeneration, false,
                QueueLibrary(SonarApp.playlists, true, SonarApp.offline::isAvailable),
                SonarApp.privacy.hiddenPlaylists(), SonarApp.removedTracks.refs.value))
            check(before.queue[1] == before.queue[2] && resume.pos == 2 && resume.row == 1 && resume.total == 4 && resume.local)
            check(before.positionMs == 14789L && !before.isPlaying && before.shuffle)
            "home-restore album duplicate queue=3/4 source=2/4 ms=14789 paused"
        } finally {
            check(service.openQueue(state.value, original))
            flush()
            withContext(Dispatchers.IO) { archive.delete(label) }
        }
    }
}

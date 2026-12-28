package com.folzy.sonar.core.importer

import android.app.Activity
import android.provider.Settings
import android.view.ViewGroup
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.media3.common.Player
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.lyrics.Lyrics
import com.folzy.sonar.core.lyrics.LyricsParser
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistSpot
import com.folzy.sonar.core.storage.PlaylistStore
import com.folzy.sonar.features.player.LyricsList
import com.folzy.sonar.features.player.LyricsPaneLogic
import com.folzy.sonar.features.player.LyricsTimeline
import com.folzy.sonar.features.player.lyricSample
import com.folzy.sonar.features.player.lyricStyle
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlayerBinding
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.QueueLibrary
import com.folzy.sonar.playback.QueueModel
import com.folzy.sonar.playback.SoundPrefs
import com.folzy.sonar.playback.checked
import com.folzy.sonar.playback.queueOrigins
import com.folzy.sonar.ui.theme.SonarTheme
import com.folzy.sonar.ui.theme.Theme
import java.io.File
import kotlin.math.abs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

private fun boundary(directory: File) {
    val temp = File(directory, "lyrics-lists-${System.nanoTime()}.json")
    try {
        val lists = PlaylistStore(temp, writer = { it.run() })
        val rows = (1..502).map { index ->
            val source = listOf("sc", "ym", "yt", "sp")[index % 4]
            Track(if (index == 501) "sc:500" else "$source:$index", "Studio $index", "Source")
        }
        val id = checkNotNull(lists.createSetCopy("Studio Q", rows))
        val selection = lists.selection(checkNotNull(lists.playlist(id)), lists.ownerGeneration(), false)
        val visible = listOf(498, 499, 500, 501)
        val links = selection.queueOrigins(visible, visible, mixed = true)
        val original = QueueModel(visible.map(rows::get), visible.indices.toList(), 1, links)
        lists.limited = { true }
        fun verify(q: QueueModel<Track>) = q.checked(QueueLibrary(lists, false) { true }, null, false).queue
        val limited = verify(original)
        check(limited.ordered.map { it.title } == listOf("Studio 499", "Studio 500"))
        check(limited.current?.ref == "sc:500" && limited.upcoming.isEmpty())
        check(lists.removeAt(listOf(PlaylistSpot(0, rows.first())), id).size == 1)
        val restored = verify(limited)
        check(restored.current?.title == "Studio 500" && restored.upcoming.single().title == "Studio 501")
        check(restored.upcoming.single().ref == restored.current?.ref)
    } finally {
        temp.delete()
    }
}

private fun fixture(): Lyrics {
    val lines = LyricsParser.parseLRC(
        "[00:00]Start\n[00:01]Second\n[00:02]Third\n[00:03]Fourth\n[00:04]Fifth\n[00:05]Sixth\n" +
            "[00:06]v1: Север 42\n[00:06]v2: مرحبا 42 world\n[00:06]bg: 日本語 42\n" +
            "[00:15]Donaudampfschifffahrtsgesellschaftskapitän\n[00:20]Граница 2026 العربية test", 30.0,
    )
    return Lyrics.build(lines, synced = true, source = "studio")
}

internal suspend fun checkLyricsScreen(activity: Activity, clockOnly: Boolean, directory: File): String = withContext(Dispatchers.Main) {
    check(android.os.Build.MODEL.contains("sdk", ignoreCase = true))
    check(Settings.Global.getInt(activity.contentResolver, Settings.Global.AIRPLANE_MODE_ON) == 1)
    check(SonarApp.account.user == null && SonarApp.offline.isOn)
    val lyrics = fixture()
    val player = PlayerController(activity.applicationContext, PlayerBinding()) {}
    val state = player.state
    val before = withTimeout(20_000) { state.first { it.current != null && !it.isPlaying && !it.isLoading } }
    val track = checkNotNull(before.current)
    check(before.queue.all { it.ref.matches(Regex("sc:studio[0-9]+")) } && SonarApp.offline.isAvailable(track.ref))
    val service = checkNotNull(PlaybackCommands.handoffService())
    val savedRate = SoundPrefs.of(activity).state.value.rate
    val originalOffset = SonarApp.lyrics.offset(track.ref)
    suspend fun until(test: () -> Boolean) = withTimeout(15_000) { while (!test()) delay(30) }
    try {
        if (clockOnly) {
            withContext(Dispatchers.IO) { boundary(directory) }
            val timeline = LyricsTimeline()
            fun read(): Long {
                val sample = state.value.lyricSample(player.heardRate.value ?: player.sound.value.exactRate) {
                    PlaybackCommands.livePositionMs()
                }
                timeline.update(sample)
                return (timeline.read() * 1000).toLong()
            }
            service.seek(2_000)
            service.toggle()
            service.seek(7_300)
            service.pause()
            check(abs(read() - 7_300) < 100)
            until { !service.loading && service.exo.playbackState == Player.STATE_READY }
            check(!service.exo.playWhenReady && abs(service.snapshotPositionMs() - 7_300) < 180)
            var drift = 0L
            for (rate in listOf(0.7, 1.3)) {
                player.setRate(rate)
                if (!service.isWantingToPlay()) service.toggle()
                until { service.exo.isPlaying && abs(service.exo.playbackParameters.speed - rate) < 0.01 }
                repeat(8) {
                    read()
                    delay(85)
                    drift = maxOf(drift, abs((timeline.read() * 1000).toLong() - service.exo.currentPosition))
                }
                service.pause()
                val held = read()
                delay(150)
                check(abs(read() - held) < 80)
            }
            check(drift < 300) { "drift=$drift" }
            service.seek(3_000)
            until { abs(read() - 3_000) < 100 }
            "L07 seek=7300 rates=0.7/1.3 pause=true reverse=3000 maxDriftMs=$drift mixedQueue=500/501"
        } else {
            service.seek(7_300)
            until { abs(state.value.positionMs - 7_300) < 200 }
            SonarApp.lyrics.setOffset(0.2, track.ref)
            check(abs(SonarApp.lyrics.offset(track.ref) - 0.2) < 0.01)
            val view = ComposeView(activity)
            val done = CompletableDeferred<Int>()
            activity.addContentView(view, ViewGroup.LayoutParams(-1, -1))
            view.setContent {
                SonarTheme {
                    val measurer = rememberTextMeasurer()
                    var count = 0
                    for (width in listOf(224, 330, 800)) for (scale in listOf(1f, 1.6f)) {
                        for (row in lyrics.lines.drop(6)) {
                            val result = measurer.measure(
                                row.text, lyricStyle(row, LyricsPaneLogic.fontSize(width.toFloat())),
                                constraints = Constraints(maxWidth = width), density = Density(1f, scale),
                            )
                            if (!result.hasVisualOverflow && result.getLineEnd(result.lineCount - 1) == row.text.length) count++
                        }
                    }
                    Box(Modifier.fillMaxSize().background(Theme.background).systemBarsPadding()) {
                        LyricsList(lyrics, track, player, state.value, onMenu = {})
                    }
                    SideEffect { done.complete(count) }
                }
            }
            try {
                val measured = withTimeout(15_000) { done.await() }
                check(measured == 30)
                android.util.Log.i("StudioLyrics", "READY")
                delay(8_000)
                "L03 L08 lines=30/30 widths=224,330,800 scales=1,1.6 offset=200"
            } finally {
                (view.parent as? ViewGroup)?.removeView(view)
            }
        }
    } finally {
        withContext(NonCancellable) {
            service.pause()
            player.setRate(savedRate)
            SonarApp.lyrics.setOffset(originalOffset, track.ref)
            service.seek(before.positionMs)
            service.flushSnapshot()
            val saved = CompletableDeferred<Unit>()
            SonarApp.playbackSnapshots.enqueue { saved.complete(Unit) }
            saved.await()
        }
    }
}

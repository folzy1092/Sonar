package com.folzy.sonar.core.importer

import android.app.Notification
import android.app.NotificationManager
import android.media.AudioManager
import android.media.session.MediaSession
import androidx.compose.ui.platform.ComposeView
import android.view.ViewGroup.LayoutParams
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.folzy.sonar.SonarActivity
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.blend.BlendKind
import com.folzy.sonar.core.blend.BlendNext
import com.folzy.sonar.core.blend.TransitionPlan
import com.folzy.sonar.features.player.blend.BlendCard
import com.folzy.sonar.features.player.blend.BlendLabel
import com.folzy.sonar.features.player.blend.BlendPill
import com.folzy.sonar.features.player.blend.ClipControls
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.blend.ClipOutput
import com.folzy.sonar.ui.theme.SonarTheme
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Реальная карточка на синтетических локальных записях Studio 90. Жесты снаружи через UI Automator. */
internal suspend fun checkClipEditor(activity: SonarActivity): String = withContext(Dispatchers.Main) {
    val state = PlaybackService.state
    val before = state.first { it.fromSnapshot && it.current != null }
    check(SonarApp.offline.isOn && SonarApp.account.user == null && !before.isPlaying)
    check(before.queue.all { it.ref.matches(Regex("sc:(studio|set)[0-9]+")) })
    val service = checkNotNull(PlaybackCommands.handoffService())
    val from = checkNotNull(before.current).ref
    val to = before.upcoming.first().ref
    val app = activity.applicationContext
    val notes = app.getSystemService(NotificationManager::class.java)
    val sound = app.getSystemService(AudioManager::class.java)
    @Suppress("DEPRECATION")
    fun sessions() = notes.activeNotifications.mapNotNull {
        it.notification.extras.getParcelable<MediaSession.Token>(Notification.EXTRA_MEDIA_SESSION)
    }.toSet()
    val initial = sessions()
    val history = SonarApp.history.recent.value
    val refs = SonarApp.history.allPlayedRefs()
    suspend fun analysis(ref: String) = checkNotNull(SonarApp.blend.peek(ref) ?: SonarApp.blend.request(ref).await()).also {
        android.util.Log.i("StudioClip", "stable=${it.gridStable} bpm=${it.bpm} duration=${it.durationMs}")
        check(it.gridStable && it.durationMs > 55000 && ClipOutput.file(app, ref) != null)
    }
    val a = analysis(from)
    val b = analysis(to)
    val plan = TransitionPlan(BlendKind.BASS, true, 8, 30000.0, 30000.0 + 1920000 / a.bpm, 0.0, 0, a.bpm, b.bpm,
        1.0, 0.0, 0.0, 0.0, 0.0, 1.0, emptyMap(), bassSwapBar = 4.0)
    val pair = BlendNext(from, to, plan, 1, 1)
    val done = CompletableDeferred<Unit>()
    // Оставляем исходный rememberPlayer и его привязку к сервису на месте.
    val view = ComposeView(activity)
    activity.addContentView(view, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    view.setContent {
        SonarTheme {
            Column(Modifier.fillMaxSize().background(Theme.background).systemBarsPadding()
                .verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                BlendCard {
                    BlendLabel("Studio 90 · A → B")
                    ClipControls(pair, null, before) { !done.isCompleted }
                }
                BlendPill("Finish test", false) { done.complete(Unit) }
            }
        }
    }
    var active = 0
    var stopped = false
    android.util.Log.i("StudioClip", "READY")
    while (!done.isCompleted) {
        delay(100)
        if (sound.isMusicActive) active++ else if (active > 3) stopped = true
        check(!service.exo.playWhenReady && !state.value.isPlaying && before.positionMs == state.value.positionMs)
        check(sessions() == initial && state.value.pos == before.pos && state.value.queue == before.queue)
    }
    check(active > 3 && stopped && !sound.isMusicActive)
    check(history == SonarApp.history.recent.value && refs == SonarApp.history.allPlayedRefs())
    "F01 A/B active=$active stopped=$stopped ms=${before.positionMs} history, queue, session unchanged"
}

package com.folzy.sonar.core.importer

import android.content.Context
import androidx.media3.common.Player
import com.folzy.sonar.SonarApp
import com.folzy.sonar.playback.EqLayer
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.SoundPrefs
import com.folzy.sonar.playback.fx.EqMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** Загруженная синтетическая очередь. Меняем только временный слой и возвращаем исходную позицию. */
internal suspend fun checkEqAudition(context: Context): String = withContext(Dispatchers.Main) {
    val state = PlaybackService.state
    suspend fun waitFor(check: () -> Boolean) = withTimeout(12_000) { while (!check()) delay(50) }
    waitFor { state.value.fromSnapshot && state.value.current != null }
    val before = state.value
    check(SonarApp.offline.isOn && SonarApp.account.user == null && !before.isPlaying)
    check(before.queue.all { it.ref.matches(Regex("sc:(studio|set)[0-9]+")) })
    val service = checkNotNull(PlaybackCommands.handoffService())
    val sound = SoundPrefs.of(context)
    val initial = sound.state.value
    val profiles = sound.profiles
    check(initial.eqEnabled && profiles.state.value.session == null && !profiles.state.value.trackOn)
    val temporary = EqMath.presets.single { it.name == "Вокал" }.gains
    profiles.toggleSession(profiles.state.value)
    val deck = service.exo
    var listener: Player.Listener? = null
    try {
        check(profiles.state.value.layer == EqLayer.Session)
        profiles.edit(temporary)
        PlaybackCommands.seek(3_000L)
        waitFor { state.value.positionMs == 3_000L }
        PlaybackCommands.toggle()
        waitFor { service.exo.isPlaying && state.value.positionMs > 3_500L }
        val epoch = state.value.timelineEpoch
        val compare = checkNotNull(service.startEqComparison(epoch, temporary))
        fun note(stage: String) {
            val exo = service.exo
            android.util.Log.i("StudioEq", "$stage epoch=$epoch/${state.value.timelineEpoch} ms=${exo.currentPosition}" +
                " playing=${exo.isPlaying} wanted=${exo.playWhenReady} player=${exo.playbackState}" +
                " ready=${compare.ready} ended=${compare.ended} buffer=${exo.totalBufferedDuration}")
        }
        listener = object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(Player.EVENT_PLAYBACK_STATE_CHANGED, Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        Player.EVENT_POSITION_DISCONTINUITY, Player.EVENT_AUDIO_SESSION_ID, Player.EVENT_IS_PLAYING_CHANGED)) {
                    note("event " + (0 until events.size()).joinToString { events[it].toString() })
                }
            }
        }
        deck.addListener(listener)
        note("started")
        waitFor { compare.ready || compare.ended }
        note("measured")
        check(compare.ready && !compare.ended)
        val start = service.exo.currentPosition
        var last = start
        repeat(18) {
            compare.dry = it % 2 == 0
            delay(80)
            val next = service.exo.currentPosition
            note("toggle $it")
            check(next >= last && state.value.timelineEpoch == epoch && !compare.ended && service.exo.isPlaying)
            last = next
        }
        check(last - start > 800)
        profiles.edit(EqMath.presets.single { it.name == "Ночь" }.gains)
        waitFor { compare.ended && state.value.timelineEpoch == epoch }
        val moved = checkNotNull(service.startEqComparison(epoch, profiles.state.value.gains))
        PlaybackCommands.seek(10_000L)
        waitFor { moved.ended && service.exo.isPlaying && service.exo.currentPosition >= 9900 }
        val paused = checkNotNull(service.startEqComparison(epoch, profiles.state.value.gains))
        PlaybackCommands.pause()
        waitFor { paused.ended && !state.value.isPlaying }
        "Y01 live PCM ready, 18 toggles, same epoch, ${start}→${last}ms, stopped on preset, seek and pause"
    } finally {
        listener?.let(deck::removeListener)
        PlaybackCommands.pause()
        if (profiles.state.value.session != null) profiles.toggleSession(profiles.state.value)
        check(sound.state.value.eqGains == initial.eqGains)
        PlaybackCommands.seek(before.positionMs)
        waitFor { !state.value.isPlaying && state.value.queue == before.queue && state.value.pos == before.pos &&
            kotlin.math.abs(state.value.positionMs - before.positionMs) < 250L }
        service.flushSnapshot()
        val saved = kotlinx.coroutines.CompletableDeferred<Unit>()
        SonarApp.playbackSnapshots.enqueue { saved.complete(Unit) }
        saved.await()
    }
}

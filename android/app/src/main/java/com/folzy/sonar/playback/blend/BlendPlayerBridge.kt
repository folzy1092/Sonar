package com.folzy.sonar.playback.blend

import android.content.Context
import com.folzy.sonar.core.blend.BlendPhase
import com.folzy.sonar.core.blend.BlendRatings
import com.folzy.sonar.core.blend.BlendSettings
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.playback.SoundPrefs

// Мост «сет и «Свести в сет» ↔ плеер приложения»: то, что на iPhone делает сам `PlaybackEngine` (он и есть
// `BlendPartyEngine` и `BlendSetPlayer`). Здесь — читает `PlaybackService.state` и настройки, ставит очередь командами
// `PlaybackCommands`. Порт `ios/Sonar/Playback/PlaybackEngine.swift` (`extension: BlendPartyEngine`); **менять в обоих
// местах.** Изоляция: всё зовётся с главного потока (тик плеера, кнопки), как `@MainActor` на iPhone.

internal class BlendPlayerBridge(
    private val context: Context,
    private val ratings: () -> BlendRatings,
) : BlendPartyEngine {
    private val state get() = PlaybackService.state.value

    override val contextTitle: String? get() = state.context
    override val current: Track? get() = state.current
    override val nextRef: String? get() = state.upcoming.firstOrNull()?.ref
    override val positionSec: Double get() = state.positionMs / MS_PER_SEC
    override val durationSec: Double get() = state.durationMs / MS_PER_SEC
    override val blendIdle: Boolean get() = PlaybackService.blendState.value.phase == BlendPhase.IDLE
    override val rate: Double get() = SoundPrefs.of(context).state.value.exactRate
    override val pitchLinked: Boolean get() = SoundPrefs.of(context).state.value.pitchLinked

    private val prefs get() = DecksPrefs.of(context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE))
    val crossfadeSec: Double get() = prefs.crossfadeSec
    val shuffledOrRepeated: Boolean get() = state.shuffle || state.repeat != RepeatMode.Off

    override fun settings(): BlendSettings = settings(prefs, ratings())

    override fun enqueue(track: Track) = PlaybackCommands.addToQueue(track)

    override fun removeUpcoming(index: Int) = PlaybackCommands.removeUpcoming(index)

    override fun play(list: List<Track>, at: Int, context: String) {
        if (at !in list.indices) return
        // У сета может быть первый запуск звука в этом окне. Без подключения команда останется ждать в очереди.
        PlayerController.ensureService()
        PlaybackCommands.play(list, at, context)
    }

    companion object {
        private const val MS_PER_SEC = 1000.0
        const val SETTINGS_PREFS = "settings"

        /** Настройки сведения вместе с балансом оценок за 60 дней: так их видят планировщик и сет (`settings.ratings` на iPhone). */
        fun settings(prefs: DecksPrefs, ratings: BlendRatings): BlendSettings = prefs.blendSettings().copy(ratings = ratings.balance)
    }
}

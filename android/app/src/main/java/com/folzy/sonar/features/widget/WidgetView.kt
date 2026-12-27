package com.folzy.sonar.features.widget

import com.folzy.sonar.playback.privateListening
import com.folzy.sonar.features.shortcuts.PlayTarget
import com.folzy.sonar.playback.PlaybackState

// Что рисует виджет «Домой» — вид состояния плеера без Android и Glance (тестируется на JVM). Равенство важно: `WidgetUpdater`
// перерисовывает виджет, только когда вид изменился (позиция трека, очередь и буферизация виджет не касаются).

/**
 * Состояние виджета. [title] — null, если ничего не играет (виджет «спит»: знак Sonar и кнопки). Кнопки управления
 * ([hasControls]) показываем, только пока есть трек: нет трека — нечем управлять.
 */
data class WidgetView(
    val title: String? = null,
    val artist: String = "",
    val coverUrl: String? = null,
    val isPlaying: Boolean = false,
    val timelineEpoch: Long = 0,
    val queueLayoutEpoch: Long = 0,
    val accountGeneration: Long = 0,
    val occurrence: Int = 0,
) {
    // Никаких ref, URL или имён в Intent. После перезапуска счётчики могут повториться.
    internal val actionKey: String
        get() = "$session/$accountGeneration/$timelineEpoch/$queueLayoutEpoch/$occurrence/$isPlaying"

    val hasControls: Boolean get() = title != null

    companion object {
        private val session = java.util.UUID.randomUUID().toString()

        /** Кнопки быстрого запуска — те же цели, что у ярлыков значка: Любимые, Sonar Mix, Капсула дня. */
        val launchButtons: List<PlayTarget> = listOf(PlayTarget.Liked, PlayTarget.Wave, PlayTarget.Capsule)

        /** Вид по состоянию плеера. Трек итогов — не «сейчас играет» (как в `NowPush`): виджет его не показывает. */
        fun from(state: PlaybackState): WidgetView {
            val track = state.current
            if (track == null || state.isRecap || !privateListening.publicSince(state.visibilityMark)) return WidgetView()
            return WidgetView(
                title = track.title,
                artist = track.artist,
                coverUrl = track.coverUrl?.takeIf { it.isNotBlank() },
                isPlaying = state.isPlaying,
                timelineEpoch = state.timelineEpoch,
                queueLayoutEpoch = state.queueLayoutEpoch,
                accountGeneration = state.accountGeneration,
                occurrence = state.pos,
            )
        }
    }
}

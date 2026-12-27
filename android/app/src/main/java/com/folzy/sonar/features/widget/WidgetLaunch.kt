package com.folzy.sonar.features.widget

import android.content.Context
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.offline.OfflineHomeLogic
import com.folzy.sonar.features.shortcuts.PlayTarget
import com.folzy.sonar.features.shortcuts.QuickPlayLogic
import com.folzy.sonar.features.shortcuts.QuickPlayPlan
import com.folzy.sonar.features.shortcuts.WaveMix
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.privateListening
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** На ярлыке нет идентификатора пользователя. После перезапуска процесса в том же профиле
 * разрешаем быстрый запуск, после выхода и повторного входа требуется свежий виджет. */
internal object WidgetLaunch {
    const val PARAMETER = "widget"
    private const val PREFS = "sonar.widget"
    private const val KEY = "generation"
    @Volatile private var previousMark: Long? = null
    private var changes: MutableStateFlow<String>? = null

    @Synchronized
    fun generation(context: Context): StateFlow<String> {
        changes?.let { return it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val ticket = prefs.getString(KEY, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY, it).apply()
        }
        return MutableStateFlow(ticket).also { changes = it }
    }

    @Synchronized
    fun invalidate(context: Context) {
        previousMark = PlaybackService.state.value.visibilityMark.takeIf { PlaybackService.state.value.current != null }
        val next = UUID.randomUUID().toString()
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, next).apply()
        changes?.value = next
    }

    fun frames(context: Context): Flow<WidgetFrame> = combine(
        PlaybackService.state, privateListening.state, generation(context),
    ) { state, _, ticket -> WidgetFrame(if (previousMark != null && previousMark == state.visibilityMark) WidgetView() else WidgetView.from(state), ticket) }.distinctUntilChanged()
}

internal data class WidgetFrame(val view: WidgetView, val ticket: String)

internal fun widgetFile(ref: String): Boolean {
    val file = SonarApp.downloads.localFile(ref) ?: SonarApp.waveCache.localFile(ref) ?: return false
    return file.isFile && file.canRead() && file.length() > 0
}

internal fun widgetTracks(
    tracks: List<Track>, offline: Boolean, removed: (String) -> Boolean, local: (String) -> Boolean,
): List<Track> = tracks.filter { it.available && !removed(it.ref) && (!offline || local(it.ref)) }

/** Только выбранная полка. В офлайне Mix использует тот же локальный подбор, что и Главная. */
internal suspend fun widgetPlan(
    target: PlayTarget, offline: Boolean, shuffle: Boolean, waveMix: WaveMix, current: Track?,
): QuickPlayPlan {
    val job = currentCoroutineContext()
    fun playable(rows: List<Track>): List<Track> = widgetTracks(rows, offline, SonarApp.removedTracks::isMarked) {
        job.ensureActive()
        widgetFile(it)
    }
    val liked = SonarApp.library.liked.value
    val unavailable = QuickPlayPlan.Empty(if (offline) "Недоступно в офлайне" else "Трек не найден")
    if (target == PlayTarget.Wave) {
        if (waveMix == WaveMix.Playing) return QuickPlayPlan.WaveKeep
        if (waveMix == WaveMix.Paused) return if (playable(listOfNotNull(current)).isNotEmpty()) {
            QuickPlayPlan.WaveResume
        } else unavailable
        if (!offline) return QuickPlayPlan.WaveStart
        val all = playable(SonarApp.offline.availableTracks)
        if (!OfflineHomeLogic.hasMix(all)) return unavailable
        val mix = OfflineHomeLogic.mix(all, liked, SonarApp.history.signals, SonarApp.history.recommendationRecent(),
            System.currentTimeMillis()) { Random.nextDouble() }
        return if (mix.isEmpty()) unavailable else QuickPlayPlan.Queue(mix, 0, "Sonar Mix офлайн")
    }
    val source = if (target == PlayTarget.Liked) liked else SonarApp.capsule.tracks.value
    val available = playable(source)
    if (available.isEmpty() && source.isNotEmpty()) return unavailable
    return QuickPlayLogic.plan(target, available, available, shuffle, waveMix) { Random.nextInt(it) }
}

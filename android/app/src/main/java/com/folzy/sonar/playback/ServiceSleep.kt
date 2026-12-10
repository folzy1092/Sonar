package com.folzy.sonar.playback

import androidx.media3.common.C
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

// Таймер сна в сервисе — порт `setSleep` / `checkSleep` / `applyVolumes` из `PlaybackEngine` iPhone
// (`ios/Sonar/Playback/PlaybackEngine.swift`), правила — `SleepTimer`. Живёт в `PlaybackService`, поэтому переживает
// закрытие листа и экрана. Тикает раз в полсекунды, а пока громкость уходит (последние 30 с таймера, последние ≤ 12 с трека) — раз в 50 мс. Время вышло — громкость
// уже ушла в ноль, дальше пауза. «Конец трека»: следующий не подгружается и после трека встаёт на паузе — это в сервисе
// (`PlaybackService.stopAfterTrack`), здесь только затухание конца трека.

/** Таймер сна сейчас (null — не заведён): читают экраны, пишет только [ServiceSleep]. */
object SleepStore {
    private val mutable = MutableStateFlow<SleepTimer?>(null)

    val state: StateFlow<SleepTimer?> = mutable.asStateFlow()

    internal fun set(timer: SleepTimer?) {
        mutable.value = timer
    }
}

internal class ServiceSleep(
    private val service: PlaybackService,
    private val scope: CoroutineScope,
    private val recap: RecapSession,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var job: Job? = null

    /** Громкость сейчас опущена нами — вернуть, когда затухание кончится или таймер снимут. */
    private var lowered = false

    val isEndOfTrack: Boolean get() = SleepStore.state.value?.isEndOfTrack == true

    /** Включить таймер ([option]) или выключить (null). Завели новый поверх идущего — идущий заменяется. */
    fun set(option: SleepOption?) {
        job?.cancel()
        job = null
        SleepStore.set(option?.let { SleepTimer.start(it, clock()) })
        if (option == null) {
            restoreVolume()
            return
        }
        job = scope.launch { watch() }
    }

    /** Сервис закрывается: таймера больше нет. */
    fun reset() {
        job?.cancel()
        job = null
        SleepStore.set(null)
        lowered = false
    }

    private suspend fun watch() {
        while (scope.isActive) {
            val timer = SleepStore.state.value ?: return
            val now = clock()
            if (timer.isDue(now)) {
                finishByTime()
                return
            }
            val fading = applyVolume(timer, now)
            delay(if (fading) FADE_TICK_MS else IDLE_TICK_MS)
        }
    }

    /** Минуты вышли — пауза; громкость к этому моменту уже в нуле, возвращаем её на паузе. */
    private fun finishByTime() {
        SleepStore.set(null)
        service.pause()
        restoreVolume()
    }

    /** Громкость по кривой таймера; true — идёт затухание (или вот-вот начнётся). */
    private fun applyVolume(timer: SleepTimer, now: Long): Boolean {
        // загружается трек или играют итоги — их громкость не наша
        if (service.loading || recap.isActive) return false
        val exo = service.exo
        val positionSec = exo.currentPosition.coerceAtLeast(0) / MS_IN_SECOND
        val durationSec = exo.duration.takeIf { it != C.TIME_UNSET && it > 0 }?.let { it / MS_IN_SECOND } ?: 0.0
        val factor = timer.factor(now, positionSec, durationSec).toFloat()
        if (factor < 1f) {
            service.externalVolume = factor
            lowered = true
        } else {
            restoreVolume()
        }
        return timer.isFading(now, positionSec, durationSec)
    }

    /** Вернуть полную громкость, если опускали мы. */
    fun restoreVolume() {
        if (!lowered) return
        lowered = false
        if (!recap.isActive) service.externalVolume = 1f
    }

    /** Начали грузить другой трек: громкость, опущенная к концу прошлого («до конца трека»), возвращается до его старта. */
    fun restoreOnTrackChange() {
        if (isEndOfTrack) restoreVolume()
    }

    private companion object {
        const val FADE_TICK_MS = 50L
        const val IDLE_TICK_MS = 500L
        const val MS_IN_SECOND = 1000.0
    }
}

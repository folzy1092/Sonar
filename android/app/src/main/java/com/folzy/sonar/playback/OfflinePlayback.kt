package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineQueue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Офлайн включили (`OfflineMode.state`, `docs/OFFLINE.md` §9): из «Далее» и «Было» уходит недоступное; играет недоступный —
// затихает и встаёт на паузу (следующий сам не стартует). Порт `PlaybackEngine.offlineChanged` (`ios/Sonar/Playback/
// PlaybackEngine.swift`) — **менять в обоих местах: iOS и Android.** Правила — чистые функции [OfflinePrunePlan], сервис
// только вызывает [OfflineQueueGuard.onModeChanged]. Снимок очереди на диск у Android-плеера есть (`PlaybackSnapshot`, `ServiceSnapshot`), чистка очереди его не трогает: он обновится на
// ближайшей записи.

internal object OfflinePrunePlan {
    /** Очередь после чистки и надо ли гасить звук текущего трека (недоступный и играет). */
    data class Result(val order: List<Int>, val pos: Int, val fadeCurrent: Boolean)

    fun plan(tracks: List<Track>, order: List<Int>, pos: Int, isPlaying: Boolean, isLocal: (String) -> Boolean): Result {
        val pruned = OfflineQueue.prune(order, pos) { index -> tracks.getOrNull(index)?.let { isLocal(it.ref) } ?: false }
        val current = pruned.order.getOrNull(pruned.pos)?.let(tracks::getOrNull)
        val fade = isPlaying && current != null && !isLocal(current.ref)
        return Result(pruned.order, pruned.pos, fade)
    }

    /** Громкость по шагам затухания: от почти [start] до нуля (`fadeSteps` × `fadeStepMs` на iPhone). */
    fun fadeVolumes(start: Float): List<Float> =
        (OfflineQueue.FADE_STEPS - 1 downTo 0).map { start * it / OfflineQueue.FADE_STEPS }
}

internal object OfflineFailurePlan {
    /**
     * Загрузка текущего трека кончилась ошибкой. Если офлайн включили, пока шёл запрос ([offlineAtStart] — был ли он включён
     * при старте загрузки, [offlineNow] — сейчас), запрос оборвал сам режим: трек не виноват. Тогда не пропускаем на следующий и
     * не показываем ошибку, а встаём на текущем (§9: «следующий сам не стартует»). Ошибку по типу не отличить: провайдеры
     * заворачивают `IOException` в `ServiceError`. Офлайн был включён уже при старте — «Нет в офлайне» остаётся обычной ошибкой.
     */
    fun pausesInstead(offlineAtStart: Boolean, offlineNow: Boolean): Boolean = !offlineAtStart && offlineNow

    /**
     * Ошибка самого ExoPlayer (`onPlayerError`). Нелокальный элемент попадает в ExoPlayer только при выключенном офлайне, так что
     * «офлайн включён сейчас, а трек не с телефона» — сеть оборвал сам режим (в том числе после бесшовного перехода, когда флаг
     * «был ли офлайн при загрузке» устарел): встаём на текущем, без повтора и пропуска. [trackIsLocal] — файл с телефона не
     * открылся: это обычная ошибка трека.
     */
    fun pausesOnPlayerError(offlineNow: Boolean, trackIsLocal: Boolean): Boolean = offlineNow && !trackIsLocal
}

/** Чистит очередь сервиса при включении офлайна; живёт на главном потоке сервиса. */
internal class OfflineQueueGuard(
    private val service: PlaybackService,
    private val scope: CoroutineScope,
    private val sources: LocalSources = AppLocalSources,
) {
    private var fade: Job? = null

    private var initialGain: Float? = null

    fun cancelFade() {
        fade?.cancel()
        fade = null
        initialGain?.let { service.externalVolume = it }
        initialGain = null
    }

    fun onModeChanged(on: Boolean) {
        cancelFade()
        if (service.order.isEmpty()) return
        if (!on) {
            service.resyncPreloaded()
            return
        }
        val plan = OfflinePrunePlan.plan(service.tracks, service.order, service.pos, service.isWantingToPlay(), sources::isLocal)
        service.order = plan.order
        service.pos = plan.pos
        service.rebuildQueueView()
        if (service.mustStopOffline()) {
            if (service.loading || !plan.fadeCurrent) {
                service.stopOfflineSource()
                return
            }
            service.hideOfflinePreload()
            fadeOutAndPause()
        } else {
            service.preferOfflineFile()
        }
    }

    private fun fadeOutAndPause() {
        val epoch = service.offlineTimeline
        val start = service.externalVolume
        initialGain = start
        fade = scope.launch {
            fadeWhileCurrent(start,
                current = { service.offlineTimeline == epoch && service.mustStopOffline() },
                apply = { service.externalVolume = it },
                pause = { service.stopOfflineSource() })
            // При смене строки исходную громкость восстановил replaceTimeline до первого сэмпла B.
            cancelFade()
        }
    }
}

/** Не сравнивать только ref. Два соседних вхождения могут быть одной песней. */
internal suspend fun fadeWhileCurrent(
    start: Float, current: () -> Boolean, apply: (Float) -> Unit, pause: () -> Unit,
    waitStep: suspend () -> Unit = { delay(OfflineQueue.FADE_STEP_MS.toLong()) },
) {
    for (volume in OfflinePrunePlan.fadeVolumes(start)) {
        if (!current()) return
        apply(volume)
        waitStep()
    }
    if (current()) pause()
}

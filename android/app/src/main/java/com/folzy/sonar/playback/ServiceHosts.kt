package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track

// Доступ музыки итогов и волны к очереди и ExoPlayer сервиса. Правила — `RecapSession` и `WaveDriver`; здесь только
// чтение и запись очереди `PlaybackService` (его `internal`-поля) — поведение то же, что было внутри сервиса.
// Повтор в снимке — свой (`ownRepeat`), а не рабочий `repeat`: в комнате тот всегда Off, итоги затёрли бы выбор человека.

/** Музыка итогов: снимок очереди, возврат, громкость, пауза, закрытие прослушивания. */
internal class ServiceRecapHost(private val service: PlaybackService) : RecapHost {
    override fun capture() = with(service) {
        RecapSnapshot(tracks, order, pos, context, ownRepeat, shuffle, snapshotPositionMs(), origins, playPrivacy)
    }

    override fun load(snapshot: RecapSnapshot, autoplay: Boolean) = restore(snapshot, autoplay, resetRate = true)

    fun restore(snapshot: RecapSnapshot, autoplay: Boolean, resetRate: Boolean) = with(service) {
        tracks = snapshot.tracks
        origins = snapshot.origins
        order = snapshot.order
        pos = snapshot.pos
        context = snapshot.context
        ownRepeat = snapshot.repeat
        shuffle = snapshot.shuffle
        beginUserLoad()
        rebuildQueueView()
        loadCurrent(autoplay, Attempt.Plain, snapshot.positionMs, resetRate = resetRate, privacy = snapshot.visibilityMark)
    }

    override fun setVolume(volume: Float) {
        service.externalVolume = volume
    }

    override fun pause() = service.pause()

    override fun endListening() = service.endListening(manualSkip = true, toWave = false)
}

/** Волна: размер и позиция очереди, замена, порция в конец, обрезка «Далее». */
internal class ServiceWaveHost(private val service: PlaybackService, private val recap: RecapSession) : WaveHost {
    override val keepNext: Boolean get() = service.keepWaveHead
    override val canRetune: Boolean get() = !recap.isActive && !service.inRoom
    override val size: Int get() = service.order.size
    override val position: Int get() = service.pos

    override fun replace(tracks: List<Track>, context: String?, firstSuggestion: Int) {
        service.shuffle = false
        service.startQueue(tracks, 0, context, firstSuggestion = firstSuggestion)
    }

    // пока играют итоги, порция волны в их очередь не дописывается; волна вернёт её в пул
    override fun append(tracks: List<Track>): Boolean {
        if (recap.isActive) return false
        service.editQueue { it.appended(tracks) }
        return true
    }

    override fun truncate(keep: Int): List<Track> = with(service) {
        val gone = origins.waveTail(order, pos, keep)
        val removed = gone.mapNotNull { tracks.getOrNull(it) }
        editQueue { it.withoutUpcoming(gone.toSet()) }
        removed
    }

    override fun refresh() = service.publish()
}

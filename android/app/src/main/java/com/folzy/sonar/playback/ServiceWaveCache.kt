package com.folzy.sonar.playback

import com.folzy.sonar.SonarApp
import com.folzy.sonar.playback.wave.WaveStore

// Волна без сети (A7) в сервисе: кэш следующих треков и переход к подкачанному. Правила — `WaveCache` и `WaveCachePlan`; здесь
// только чтение очереди `PlaybackService` (его `internal`-поля) — поведение то же, что было внутри сервиса.

internal class ServiceWaveCache(private val service: PlaybackService, private val recap: RecapSession) {
    /** Следующие треки волны — в кэш (на безлимитной сети), сыгранное — из кэша вон. */
    fun refresh() = with(service) {
        SonarApp.waveCache.refresh(QueueModel(tracks, order, pos).upcoming, currentTrack, isWave())
    }

    /**
     * Волна без сети: этого трека на телефоне нет — позиция ближайшего подкачанного, а не ошибка «нет сети»; null — оставаться
     * на месте.
     */
    fun skipTarget(fresh: Boolean): Int? = with(service) {
        val refs = order.mapNotNull { tracks.getOrNull(it)?.ref }
        WaveCachePlan.skipTarget(isWave(), fresh, SonarApp.waveCache.isOnline, pos, refs, AppLocalSources::isLocal)
    }

    private fun isWave(): Boolean = WaveStore.state.value.active && !recap.isActive
}

package com.folzy.sonar.playback

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.wave.WaveError
import com.folzy.sonar.playback.wave.WaveSource
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** MyWave допускает частичный ответ сервисов. Если порция пуста, различаем сбой связи и отсутствие совпадений. */
internal class TempoWaveSource(private val delegate: WaveSource) : WaveSource by delegate {
    var failure: TempoFailure? = null
        private set

    private suspend fun request(action: suspend () -> List<Track>): List<Track> = try {
        action()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Exception) {
        if (failure != TempoFailure.NETWORK) failure = if (error is IOException) TempoFailure.NETWORK else TempoFailure.SOURCE
        throw error
    }

    override suspend fun similar(ref: String, limit: Int) = request { delegate.similar(ref, limit) }
    override suspend fun artistTop(ref: String, limit: Int) = request { delegate.artistTop(ref, limit) }
}

/** Основной дек не подтвердил выбранный источник и сервис уже восстановил предыдущую очередь. */
internal class TempoUnavailable : Exception()

internal sealed interface TempoStart {
    data class Ready(
        val seed: Track,
        val guide: FixedTempoSelection,
        val prepared: SharedAudio?,
        val tracks: List<Track>,
        val refill: FixedTempoRefill,
    ) : TempoStart
    data class Failed(val reason: TempoFailure) : TempoStart
    data object Cancelled : TempoStart
}

/** Никаких записей в плеер до проверки выбранного трека и появления хотя бы одного подходящего соседа. */
internal class FixedTempoStart(
    private val cached: (String) -> BlendAnalysis?,
    private val analyze: suspend (Track) -> BlendAnalysis?,
    private val resolve: suspend (Track) -> SharedAudio,
    private val confirm: suspend (Track, SharedAudio) -> Boolean,
    private val first: suspend (Track) -> List<Track>,
    private val more: suspend () -> List<Track>,
    private val issue: () -> TempoFailure? = { null },
) {
    suspend fun prepare(
        seed: Track, playing: String?, current: () -> Boolean, eligible: (Track) -> Boolean,
    ): TempoStart {
        if (!current()) return TempoStart.Cancelled
        if (!eligible(seed)) return TempoStart.Failed(TempoFailure.SOURCE)
        return try {
            withTimeoutOrNull(35_000L) {
                val prepared = if (seed.ref == playing) null else {
                    val stream = resolve(seed)
                    if (!current()) return@withTimeoutOrNull TempoStart.Cancelled
                    if (stream.ref != seed.ref || !confirm(seed, stream)) return@withTimeoutOrNull TempoStart.Failed(TempoFailure.SOURCE)
                    stream
                }
                if (!current()) return@withTimeoutOrNull TempoStart.Cancelled
                val seedMap = cached(seed.ref) ?: analyze(seed)
                val guide = FixedTempoSelection.of(seedMap, seed.ref)
                    ?: return@withTimeoutOrNull TempoStart.Failed(TempoFailure.RHYTHM)
                if (!current()) return@withTimeoutOrNull TempoStart.Cancelled
                val pool = first(seed).filter { it.ref != seed.ref }.distinctBy { it.ref }
                if (!current()) return@withTimeoutOrNull TempoStart.Cancelled
                if (pool.isNotEmpty() && pool.none { it.available }) return@withTimeoutOrNull TempoStart.Failed(TempoFailure.SOURCE)
                val refill = FixedTempoRefill(pool, more)
                val picker = FixedTempoPicker(guide, null, cached, { resolve(it).ref == it.ref }, analyze)
                fun allowed(track: Track) = track.ref != seed.ref && eligible(track)
                refill.search(2, { 0L }, current, ::allowed, picker, initial = true) { picker.prepare(it, current) }
                if (!current() || !eligible(seed)) return@withTimeoutOrNull TempoStart.Cancelled
                val ready = refill.takeReady(0, ::allowed)
                if (ready.isEmpty()) TempoStart.Failed(issue() ?: picker.failure)
                else TempoStart.Ready(seed, guide, prepared, ready, refill)
            } ?: TempoStart.Failed(TempoFailure.NETWORK)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IOException) {
            TempoStart.Failed(TempoFailure.NETWORK)
        } catch (_: WaveError) {
            TempoStart.Failed(issue() ?: TempoFailure.MATCH)
        } catch (_: Exception) {
            TempoStart.Failed(TempoFailure.SOURCE)
        }
    }
}

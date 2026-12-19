package com.folzy.sonar.playback

import com.folzy.sonar.core.model.Track
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Буфер одной сессии темпа. Не меняет плеер, не копирует режим или настройки в обычную Волну. */
internal class FixedTempoRefill(
    firstRemaining: List<Track>,
    private val nextPortion: suspend () -> List<Track>,
) {
    private val candidates = ArrayDeque(firstRemaining)
    private val checked = hashSetOf<String>()
    private val ready = mutableListOf<Track>()
    private var searching = false
    private var retryAtMs = 0L

    fun missing(left: Int) = (LOOK_AHEAD - left).coerceIn(0, LOOK_AHEAD)

    fun canSearch(left: Int, nowMs: Long) =
        missing(left) > 0 && ready.isEmpty() && !searching && nowMs >= retryAtMs

    /** Один запрос порции, не больше восьми проверок и единственный лимит времени. Уже проверенное не теряется при таймауте. */
    suspend fun search(
        slots: Int,
        nowMs: () -> Long,
        stillCurrent: () -> Boolean,
        eligible: (Track) -> Boolean,
        prepare: suspend (Track) -> Boolean,
    ) {
        if (searching || slots <= 0 || !stillCurrent()) return
        searching = true
        try {
            withTimeoutOrNull(BUDGET_MS) {
                if (candidates.isEmpty()) candidates.addAll(nextPortion())
                repeat(MAX_CHECKS) {
                    if (!stillCurrent() || ready.size >= slots) return@withTimeoutOrNull
                    val track = candidates.removeFirstOrNull() ?: return@withTimeoutOrNull
                    if (!checked.add(track.ref) || !eligible(track)) return@repeat
                    if (prepare(track) && stillCurrent()) ready += track
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Отказ источника не прерывает текущий трек. Следующий ограниченный поиск — после паузы.
        } finally {
            if (ready.isEmpty()) retryAtMs = nowMs() + RETRY_MS
            searching = false
        }
    }

    /** Проверяем правила на момент вставки; добавление в очередь — только в сервисе с актуальной сессией. */
    fun takeReady(left: Int, eligible: (Track) -> Boolean): List<Track> {
        if (searching) return emptyList()
        ready.removeAll { !eligible(it) }
        val count = minOf(missing(left), ready.size)
        return ready.take(count).also { ready.subList(0, count).clear() }
    }

    private companion object {
        const val LOOK_AHEAD = 3
        const val MAX_CHECKS = 8
        const val BUDGET_MS = 25_000L
        const val RETRY_MS = 20_000L
    }
}

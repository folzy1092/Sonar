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

    /** Один запрос порции, до 12 проверок на старте, затем до восьми и единственный лимит времени. Уже проверенное не теряется при таймауте. */
    suspend fun search(
        slots: Int,
        nowMs: () -> Long,
        stillCurrent: () -> Boolean,
        eligible: (Track) -> Boolean,
        picker: FixedTempoPicker? = null,
        initial: Boolean = false,
        prepare: suspend (Track) -> Boolean,
    ) {
        if (searching || slots <= 0 || !stillCurrent()) return
        searching = true
        try {
            withTimeoutOrNull(BUDGET_MS) {
                if (candidates.isEmpty() && !initial) {
                    val next = nextPortion()
                    if (!stillCurrent()) return@withTimeoutOrNull
                    candidates.addAll(next)
                }
                if (!stillCurrent()) return@withTimeoutOrNull
                val limit = if (initial) 12 else MAX_CHECKS
                val pool = candidates.asSequence().filter { it.ref !in checked && eligible(it) }
                    .distinctBy { it.ref }.take(limit).toMutableList()
                candidates.removeAll { it.ref in checked || !eligible(it) }
                while (stillCurrent() && ready.size < slots && pool.isNotEmpty()) {
                    val quick = initial && ready.isNotEmpty()
                    val track = if (picker == null) pool.first() else picker.choose(pool, quick)
                    if (track == null) {
                        // При старте вернём уже готовый результат, остальное оставим пополнению.
                        if (!quick) checked.addAll(pool.map { it.ref })
                        break
                    }
                    pool.remove(track)
                    checked.add(track.ref)
                    val accepted = if (quick) withTimeoutOrNull(500L) { prepare(track) } else prepare(track)
                    if (accepted == null) {
                        checked.remove(track.ref)
                        break
                    }
                    if (accepted && stillCurrent() && eligible(track)) ready += track
                }
            }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            // Отказ источника не прерывает текущий трек. Следующий ограниченный поиск — после паузы.
        } finally {
            candidates.removeAll { it.ref in checked }
            if (!stillCurrent()) ready.clear()
            else if (ready.isEmpty()) retryAtMs = nowMs() + RETRY_MS
            searching = false
        }
    }

    fun discardReady() = ready.clear()

    /** Язык или жанр поменялся. Следующую порцию MyWave отберёт уже с новой настройкой. */
    fun changeOptions() {
        ready.clear()
        candidates.clear()
        retryAtMs = 0L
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

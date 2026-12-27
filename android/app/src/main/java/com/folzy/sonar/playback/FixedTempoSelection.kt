package com.folzy.sonar.playback

import com.folzy.sonar.core.blend.BlendAnalysis
import com.folzy.sonar.core.model.Track
import java.io.IOException
import kotlin.math.abs
import kotlin.math.ln
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Зеркала — FixedTempoSelection.swift и fixed-tempo-wave.ts. Ориентир не зависит от скорости дека. */
internal class FixedTempoSelection private constructor(
    val seedRef: String,
    val bpm: Double?,
    private val profile: List<Double>,
) {
    companion object {
        fun of(a: BlendAnalysis?, expectedRef: String): FixedTempoSelection? {
            if (a == null || expectedRef.isBlank() || a.ref != expectedRef) return null
            val bars = a.bars
            val channels = listOf(bars.low, bars.onsets, bars.mid, bars.energy)
            if (channels.any { it.size != bars.low.size }) return null
            val valid = bars.low.indices.filter { i -> channels.all { it[i] in 0.0..1.0 } }
            if (valid.isEmpty()) return null
            val strong = valid.sortedByDescending { bars.low[it] + bars.onsets[it] }.take((valid.size + 1) / 2)
            val bpm = a.bpm.takeIf { a.gridStable && a.bpmConf in 0.6..1.0 && it in 60.0..200.0 }
            return FixedTempoSelection(expectedRef, bpm, channels.map { part -> strong.sumOf { part[it] } / strong.size })
        }
    }

    /** Чем ниже, тем ближе звучание. Половинный и двойной темп автоматически не приравниваются. */
    fun score(candidate: FixedTempoSelection, after: FixedTempoSelection?, index: Int): Double? {
        if (candidate.seedRef == seedRef) return null
        val current = after ?: this
        fun distance(from: FixedTempoSelection) =
            profile.indices.sumOf { abs(from.profile[it] - candidate.profile[it]) } / profile.size
        fun delta(from: Double?) = if (from != null && candidate.bpm != null) abs(ln(candidate.bpm / from)) else 0.1
        val character = distance(this)
        if (character > (if (bpm != null && candidate.bpm != null) 0.24 else 0.12)) return null
        val drift = delta(bpm)
        val jump = delta(current.bpm ?: bpm)
        if (drift > 0.25 || jump > 0.22) return null
        return character + 0.25 * distance(current) + 0.3 * drift + 0.4 * jump + 0.002 * index
    }
}

internal enum class TempoFailure(val key: String) {
    NETWORK("Не удалось загрузить подборку. Проверь подключение к сети"),
    SOURCE("Этот трек недоступен"),
    RHYTHM("Не удалось определить ритм трека"),
    MATCH("Нет треков, которые подходят по темпу"),
}

/** Одна порция. Быстрый путь — читаем карты целой группы до запроса первого нового анализа.
 * Проверки источника последовательные, чтобы с телефона не качать несколько файлов одновременно. */
internal class FixedTempoPicker(
    private val seed: FixedTempoSelection,
    after: FixedTempoSelection?,
    private val cached: (String) -> BlendAnalysis?,
    private val playable: suspend (Track) -> Boolean,
    private val analyze: suspend (Track) -> BlendAnalysis?,
) {
    private val profiles = mutableMapOf<String, FixedTempoSelection?>()
    private var last = after
    private var network = false
    private var unavailable = false
    private var unknown = false
    private var compared = false

    val failure get() = when {
        network -> TempoFailure.NETWORK
        unavailable -> TempoFailure.SOURCE
        !compared && unknown -> TempoFailure.RHYTHM
        else -> TempoFailure.MATCH
    }

    /** Ограниченная группа. Сохраняем исходный индекс внутри неё для разрешения близких результатов. */
    fun choose(pool: List<Track>, quickOnly: Boolean): Track? {
        var best: Track? = null
        var cold: Track? = null
        var score = Double.POSITIVE_INFINITY
        for ((i, track) in pool.withIndex()) {
            val ref = track.ref
            if (ref !in profiles) {
                val a = cached(ref)
                if (a == null) {
                    if (!quickOnly && cold == null) cold = track
                    continue
                }
                profiles[ref] = FixedTempoSelection.of(a, ref)
            }
            val profile = profiles[ref]
            if (profile == null) {
                unknown = true
                continue
            }
            compared = true
            val rank = seed.score(profile, last, i) ?: continue
            if (rank < score) {
                score = rank
                best = track
            }
        }
        return best ?: cold
    }

    suspend fun prepare(track: Track, current: () -> Boolean): Boolean {
        try {
            val result = withTimeoutOrNull(8_000L) {
                if (!current()) return@withTimeoutOrNull false
                if (!playable(track)) {
                    unavailable = true
                    return@withTimeoutOrNull false
                }
                if (!current()) return@withTimeoutOrNull false
                val profile = profiles[track.ref] ?: FixedTempoSelection.of(analyze(track), track.ref)
                if (profile == null) {
                    unknown = true
                    return@withTimeoutOrNull false
                }
                compared = true
                if (!current() || seed.score(profile, last, 0) == null) return@withTimeoutOrNull false
                last = profile
                true
            }
            if (result == null) network = true
            return result == true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: IOException) {
            network = true
        } catch (_: Exception) {
            unavailable = true
        }
        return false
    }
}

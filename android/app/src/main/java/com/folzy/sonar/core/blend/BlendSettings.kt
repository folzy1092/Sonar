package com.folzy.sonar.core.blend

import kotlin.math.abs

// Настройки сведения (docs/BLEND.md §7.3, §10.2) — порт `ios/Sonar/Core/Blend/BlendSettings.swift`
// ↔ `windows/src/player/blend/settings.ts` и `BlendSettings` из `controller.svelte.ts`; менять во всех местах и в
// тестах. Ключи `audio.blend_*` → `BlendSettings` контроллера и выбор «Переход между треками»
// (Обычный · Кроссфейд · Сведение) поверх `audio.blend` и `audio.crossfade`. Хранения здесь нет: только модель и
// разбор сырых значений (docs/SETTINGS.md).

data class BlendSettings(
    val type: BlendType,
    val lengthSec: Double,
    val cutSec: Double,
    val tempoTolPct: Double,
    val keyShift: Boolean,
    /** Перевес 👍/👎 по видам за 60 дней (§8.6): «Авто» реже берёт вид с минусом. */
    val ratings: Map<BlendKind, Double> = emptyMap(),
    val timing: BlendTiming = BlendTiming.Auto,
) {
    companion object {
        /** Значения по умолчанию из §7.3. */
        val defaults = BlendSettings(BlendType.AUTO, lengthSec = 10.0, cutSec = 16.0, tempoTolPct = 8.0, keyShift = true)
    }
}

/** Телефон держит темп A. Один договор для действующих дек, оценки кандидатов и расчёта времени сета. */
internal fun BlendSettings.playbackOptions(
    rateA: Double, rateB: Double, linkedA: Boolean, linkedB: Boolean,
    vocalsA: BlendVocalTiming? = null, vocalsB: BlendVocalTiming? = null,
) = PlanOpts(
    type = type, lengthSec = lengthSec, cutSec = cutSec, tempoTolPct = tempoTolPct, keyShift = keyShift,
    rateA = rateA, rateB = rateB, linkedA = linkedA, linkedB = linkedB,
    ratings = ratings, timing = timing, vocalsA = vocalsA, vocalsB = vocalsB, heldTempo = true,
)

/** Имена ключей настроек (docs/SETTINGS.md). */
object BlendKeyNames {
    const val ENABLED = "audio.blend"
    const val TYPE = "audio.blend_type"
    const val LENGTH = "audio.blend_length"
    const val TIMING = "audio.blend_timing"
    const val START_BEFORE = "audio.blend_start_before"
    const val CUT = "audio.blend_cut"
    const val TEMPO = "audio.blend_tempo"
    const val KEY = "audio.blend_key"
    const val CROSSFADE = "audio.crossfade"
}

/** Сырые значения ключей `audio.blend_type|length|cut|tempo|key` — что лежит в настройках, может быть старым или битым. */
data class BlendKeys(
    val type: Any? = null,
    val length: Any? = null,
    val cut: Any? = null,
    val tempo: Any? = null,
    val key: Any? = null,
    val timing: Any? = null,
    val startBefore: Any? = null,
)

/** «Переход между треками». */
enum class TransitionMode { NORMAL, CROSSFADE, BLEND }

data class ModeValues(val blend: Boolean, val crossfade: Double)

object BlendPrefs {
    val types: List<BlendType> = BlendType.entries
    val lengths: List<Double> = listOf(6.0, 10.0, 16.0)
    const val CUT_MAX_SEC = 45.0

    /** Отметка на ползунке «Можно срезать». */
    const val CUT_RECOMMENDED_SEC = 16.0
    const val TEMPO_TOL_MAX_PCT = 12.0

    /** Кроссфейд, который включается выбором «Кроссфейд», если длины ещё нет, с. */
    const val CROSSFADE_DEFAULT_SEC = 6.0

    fun blendSettings(k: BlendKeys): BlendSettings {
        val type = BlendType.fromRaw(k.type as? String) ?: BlendType.AUTO
        return BlendSettings(
            type = type,
            lengthSec = nearestLength(number(k.length) ?: 10.0),
            cutSec = BlendMath.clamp(BlendMath.jsRound(number(k.cut) ?: CUT_RECOMMENDED_SEC), 0.0, CUT_MAX_SEC),
            tempoTolPct = BlendMath.clamp(BlendMath.jsRound(number(k.tempo) ?: 8.0), 0.0, TEMPO_TOL_MAX_PCT),
            keyShift = k.key != false,
            timing = when (k.timing) {
                "startBefore" -> BlendTiming.StartBefore(BlendMath.jsRound(number(k.startBefore) ?: 16.0).coerceIn(1.0, CUT_MAX_SEC))
                "cutLimit" -> BlendTiming.CutLimit
                else -> BlendTiming.Auto
            },
        )
    }

    fun transitionMode(blend: Boolean, crossfadeSec: Double): TransitionMode {
        if (blend) return TransitionMode.BLEND
        return if (crossfadeSec > 0) TransitionMode.CROSSFADE else TransitionMode.NORMAL
    }

    /** Что записать в `audio.blend` и `audio.crossfade`. Сведение длину кроссфейда не трогает — это подстраховка. */
    fun applyMode(mode: TransitionMode, crossfadeSec: Double): ModeValues =
        when (mode) {
            TransitionMode.BLEND -> ModeValues(true, crossfadeSec)
            TransitionMode.CROSSFADE -> ModeValues(false, if (crossfadeSec > 0) crossfadeSec else CROSSFADE_DEFAULT_SEC)
            TransitionMode.NORMAL -> ModeValues(false, 0.0)
        }

    /** Ближайшая из трёх длин. */
    private fun nearestLength(sec: Double): Double =
        lengths.fold(10.0) { best, l -> if (abs(l - sec) < abs(best - sec)) l else best }

    /** Конечное число, но не логическое и не строка (на ПК `typeof v === 'number'`). */
    private fun number(v: Any?): Double? {
        val d = (v as? Number)?.toDouble() ?: return null
        return if (d.isFinite()) d else null
    }
}

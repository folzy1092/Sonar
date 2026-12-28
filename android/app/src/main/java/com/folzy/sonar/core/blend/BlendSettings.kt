package com.folzy.sonar.core.blend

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
    const val CROSSFADE = "audio.crossfade"
}

/** «Переход между треками». */
enum class TransitionMode { NORMAL, CROSSFADE, BLEND }

data class ModeValues(val blend: Boolean, val crossfade: Double)

object BlendPrefs {
    val types: List<BlendType> = BlendType.entries
    /** Кроссфейд, который включается выбором «Кроссфейд», если длины ещё нет, с. */
    const val CROSSFADE_DEFAULT_SEC = 6.0

    fun blendSettings(raw: Any?): BlendSettings = BlendSettings.defaults.copy(
        type = BlendType.fromRaw(raw as? String) ?: BlendType.AUTO,
    )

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
}

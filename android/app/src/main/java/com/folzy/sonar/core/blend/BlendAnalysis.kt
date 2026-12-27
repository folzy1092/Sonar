package com.folzy.sonar.core.blend

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Результат анализа трека для сведения (docs/BLEND.md §4.3–4.4) — порт `ios/Sonar/Core/Blend/BlendAnalysis.swift`
// ↔ `BlendAnalysis` из `windows/src/player/blend/analysis.ts`; менять во всех местах. Те же поля и те же ключи
// JSON: анализ кэшируется и ходит между платформами. Считает `BlendAnalyzer`.
//
// JSON пишется как на ПК: `key: null` — явно (iPhone ключ опускает, читают оба вида); числа — как есть.

/** Поменяли алгоритм — поднять: старые результаты пересчитаются при следующем проигрывании. Совпадает с `ANALYSIS_VERSION` на ПК и `blendAnalysisVersion` на iPhone. */
const val BLEND_ANALYSIS_VERSION = 3

const val BEATS_PER_BAR = 4

@Serializable
enum class PhraseKind {
    @SerialName("intro") INTRO,
    @SerialName("body") BODY,
    @SerialName("build") BUILD,
    @SerialName("drop") DROP,
    @SerialName("outro") OUTRO,
}

@Serializable
data class BlendPhrase(val bar: Int, val kind: PhraseKind)

/** Признаки по тактам, 0…1. В v2 к ним добавляется маска низких атак. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BlendBars(
    val energy: List<Double>,
    val low: List<Double>,
    val mid: List<Double>,
    val onsets: List<Double>,
    /** 16 позиций такта, младший бит — «раз». У старой карты маски нет. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val kicks: List<Int>? = null,
    /** Уверенность в долях такта, 0…100. −1 означает, что наблюдений не хватило. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val pulse: List<Int>? = null,
    /** Маска сильных долей, младший бит — первая доля такта. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val accents: List<Int>? = null,
    /** Тональность в окне четырёх тактов, −1 — не определена. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val localKey: List<Int>? = null,
    /** Уверенность в локальной тональности, 0…100. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val localKeyConf: List<Int>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val highAttack: List<Double>? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BlendAnalysis(
    val version: Int,
    val ref: String,
    val durationMs: Double,
    /** Без тишины по краям. */
    val startMs: Double,
    val endMs: Double,
    val bpm: Double,
    val bpmConf: Double,
    /** Длина доли, 60000 / bpm. */
    val beatMs: Double,
    /** Первая доля сетки. */
    val firstBeatMs: Double,
    /** Какая доля сетки — «раз», 0…3. */
    val downbeat: Int,
    val gridStable: Boolean,
    /** 0…11 мажор, 12…23 минор, null — не знаем. */
    @EncodeDefault val key: Int? = null,
    val keyConf: Double,
    /** ~LUFS. */
    val loudness: Double,
    val bars: BlendBars,
    val phrases: List<BlendPhrase>,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val sections: List<BlendSection>? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val localLufs: List<Double>? = null,
) {
    fun toJson(): String = BlendJson.encodeToString(serializer(), this)

    /** Принимаем только целую карту одного трека. Отрицательный firstBeatMs возможен на границе сетки. */
    internal fun validFor(expected: String): Boolean {
        if (ref.isBlank() || ref != expected || !durationMs.isFinite() ||
            startMs !in 0.0..durationMs || endMs !in startMs..durationMs ||
            !beatMs.isFinite() || beatMs <= 0 || !bpm.isFinite() || bpm <= 0 ||
            !firstBeatMs.isFinite() || !loudness.isFinite() || downbeat !in 0 until BEATS_PER_BAR ||
            bpmConf !in 0.0..1.0 || keyConf !in 0.0..1.0 || (key != null && key !in 0..23)) return false
        val count = bars.low.size
        if (listOf(bars.energy, bars.low, bars.mid, bars.onsets).any { xs ->
                xs.size != count || xs.any { it !in 0.0..1.0 }
            } || phrases.any { it.bar < 0 }) return false
        if (version == BLEND_ANALYSIS_VERSION) {
            val levels = localLufs ?: return false
            val high = bars.highAttack ?: return false
            if (levels.isEmpty() || kotlin.math.abs(levels.size - kotlin.math.ceil(durationMs / 1000)) > 1 ||
                levels.any { it !in -70.0..60.0 } || high.size != count || high.any { it !in 0.0..1.0 }) return false
        }
        val masks = bars.kicks
        if (sections != null) {
            if (version < 2 || sections.size != phrases.size ||
                (count > 0 && sections.firstOrNull()?.bar != 0) || sections.indices.any { i ->
                    val section = sections[i]
                    section.confidence !in 0.0..1.0 || section.bar != phrases[i].bar ||
                        section.bar !in 0 until count || (i > 0 && section.bar <= sections[i - 1].bar)
                }) return false
        }
        val pulse = bars.pulse
        val accents = bars.accents
        if (pulse != null || accents != null) {
            if (version < 2 || pulse?.size != count || pulse.any { it !in -1..100 } ||
                accents?.size != count || accents.any { it !in 0..15 }) return false
        }
        val local = bars.localKey
        val confidence = bars.localKeyConf
        if (local != null || confidence != null) {
            if (version < 2 || local?.size != count || local.any { it !in -1..23 } ||
                confidence?.size != count || confidence.any { it !in 0..100 }) return false
        }
        return when (version) {
            1 -> masks == null
            2, BLEND_ANALYSIS_VERSION -> masks != null && masks.size == count && masks.all { it in 0..0xffff }
            else -> false
        }
    }

    companion object {
        /** Разбор JSON анализа с ПК или iPhone; `null` — не разобрался. */
        fun fromJson(text: String): BlendAnalysis? =
            try {
                BlendJson.decodeFromString(serializer(), text).takeIf { it.validFor(it.ref) }
            } catch (_: kotlinx.serialization.SerializationException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
    }
}

/** `key: null` пишется явно (как `JSON.stringify` на ПК), лишние поля при чтении игнорируются. */
val BlendJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

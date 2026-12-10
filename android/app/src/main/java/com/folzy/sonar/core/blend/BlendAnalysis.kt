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
const val BLEND_ANALYSIS_VERSION = 1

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

/** Признаки по тактам, 0…1. */
@Serializable
data class BlendBars(
    val energy: List<Double>,
    val low: List<Double>,
    val mid: List<Double>,
    val onsets: List<Double>,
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
) {
    fun toJson(): String = BlendJson.encodeToString(serializer(), this)

    companion object {
        /** Разбор JSON анализа с ПК или iPhone; `null` — не разобрался. */
        fun fromJson(text: String): BlendAnalysis? =
            try {
                BlendJson.decodeFromString(serializer(), text)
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

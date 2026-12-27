package com.folzy.sonar.features.player

import com.folzy.sonar.playback.SoundMath
import com.folzy.sonar.playback.SoundStore
import com.folzy.sonar.playback.fx.Biquad
import com.folzy.sonar.playback.fx.EqMath
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

// Логика листа эквалайзера без Compose (под JVM-тест) — порт `EqualizerSheet` и `AudioSettingsView.equalizerSummary`
// (`ios/Sonar/Features/Settings/Player/AudioSettingsView.swift`), `EqualizerUserPresets` и `EqualizerCurve`
// (`ios/Sonar/Core/Settings/EqualizerExtras.swift`): сводка строки настроек, свои пресеты («Мои», `audio.eq_presets`),
// шаг ползунка, точки кривой АЧХ. **Менять в обоих местах: iOS, Android** (на ПК — `EqButton.svelte`).
// Не перенесено: «удержи пресет, чтобы послушать» (`HoldGate`), «у трека свой звук» и подсказка про HLS — на Android
// нет ни «звука для трека», ни HLS мимо эквалайзера.

/** Какой пресет сейчас: [builtin] — встроенный (имя нужно перевести), иначе свой (имя как набрал владелец). */
data class EqualizerMatch(val name: String, val builtin: Boolean)

object EqualizerLogic {
    /** Шаг ползунка — пальцем точнее не нужно. */
    const val STEP_DB = 0.5

    /** Кривая на экране: точек по логарифмической шкале 20 Гц … 20 кГц. */
    const val CURVE_POINTS = 256
    const val CURVE_SAMPLE_RATE = 48_000.0
    const val CURVE_MIN_HZ = 20.0
    const val CURVE_MAX_HZ = 20_000.0

    /** Совпадение кривой с пресетом — до 0.05 дБ (как `presetMatching` и iOS). */
    private const val MATCH_EPSILON_DB = 0.05

    /**
     * Сводка для строки «Эквалайзер» в настройках: «Выключен» / «Ровно» / имя пресета / «Своя кривая». Фиксированные
     * подписи и имена встроенных пресетов идут через [translate]; имя своего пресета — как есть.
     */
    fun summary(gains: List<Double>, enabled: Boolean, user: List<EqMath.Preset>, translate: (String) -> String): String {
        if (!enabled) return translate("Выключен")
        if (EqMath.isFlat(gains)) return translate("Ровно")
        val match = matching(gains, user) ?: return translate("Своя кривая")
        return if (match.builtin) translate(match.name) else match.name
    }

    /** Сначала свои пресеты, потом встроенные (`EqualizerUserPresets.matching`). */
    fun matching(gains: List<Double>, user: List<EqMath.Preset>): EqualizerMatch? {
        val own = user.firstOrNull { sameCurve(it.gains, gains) }
        if (own != null) return EqualizerMatch(own.name, builtin = false)
        return EqMath.presetMatching(gains)?.let { EqualizerMatch(it.name, builtin = true) }
    }

    private fun sameCurve(a: List<Double>, b: List<Double>): Boolean =
        a.size == b.size && a.indices.all { abs(a[it] - b[it]) < MATCH_EPSILON_DB }

    /** Доля ширины ползунка (0…1) → дБ: середина — 0, шаг [STEP_DB], в пределах ±12. */
    fun gainAt(part: Double): Double {
        val db = EqMath.clamp(part.coerceIn(0.0, 1.0) * 2 * EqMath.MAX_DB - EqMath.MAX_DB)
        return SoundMath.roundHalfAway(db / STEP_DB) * STEP_DB
    }

    /** Кривая без одной правки: полоса [band] получает [db], остальные не меняются. */
    fun withGain(gains: List<Double>, band: Int, db: Double): List<Double> =
        gains.mapIndexed { index, gain -> if (index == band) db else gain }

    /** Подпись дБ справа от полосы: «0», «+3.5», «-2.0». */
    fun gainLabel(db: Double): String = if (db == 0.0) "0" else String.format(Locale.ROOT, "%+.1f", db)

    /** Доля шкалы (0…1) для частоты — где поставить точку полосы на кривой. */
    fun position(frequency: Double): Double = ln(frequency / CURVE_MIN_HZ) / ln(CURVE_MAX_HZ / CURVE_MIN_HZ)

    /** Частота точки [part] (0…1) логарифмической шкалы. */
    fun frequencyAt(part: Double): Double = CURVE_MIN_HZ * (CURVE_MAX_HZ / CURVE_MIN_HZ).pow(part.coerceIn(0.0, 1.0))

    data class Response(
        val rate: Int,
        val estimate: Boolean,
        val points: List<Pair<Double, Double>>,
        val bands: List<Pair<Double, Double>?>,
        val peak: Double,
        val span: Double,
    ) {
        val headroom: Double get() = max(0.0, peak)
        val unavailable: List<Int> get() = bands.indices.filter { bands[it] == null }
    }

    /** АЧХ каскада, включая накопление усиления соседних полос. Коэффициенты округлены как в Equalizer.rebuild. */
    fun response(gains: List<Double>, sampleRate: Int?, count: Int = CURVE_POINTS): Response {
        val actual = sampleRate?.takeIf { it in 8000..384000 }
        val rate = actual?.toDouble() ?: CURVE_SAMPLE_RATE
        val top = min(CURVE_MAX_HZ, rate / 2 - 1)
        val filters = EqMath.filters(EqMath.normalize(gains), rate).filterNot { it.isIdentity }.map {
            Biquad(it.b0.toFloat().toDouble(), it.b1.toFloat().toDouble(), it.b2.toFloat().toDouble(),
                it.a1.toFloat().toDouble(), it.a2.toFloat().toDouble())
        }
        fun db(frequency: Double) = filters.sumOf { it.responseDb(frequency, rate) }
        val n = count.coerceIn(2, 4096)
        val points = List(n) { i ->
            val part = i.toDouble() / (n - 1)
            val frequency = (CURVE_MIN_HZ * (top / CURVE_MIN_HZ).pow(part)).toFloat().toDouble()
            part to db(frequency)
        }
        val bands = EqMath.frequencies.map { hz ->
            if (EqMath.available(hz, rate)) position(hz) / position(top) to db(hz) else null
        }
        // Полки продолжаются за границей видимого графика. Для запаса считаем и их предельные значения.
        val visible = points + bands.filterNotNull()
        val peak = maxOf(visible.maxOf { it.second }, db(0.0), db(rate / 2))
        val span = max(EqMath.MAX_DB, visible.maxOf { abs(it.second) })
        return Response(rate.toInt(), actual == null, points, bands, peak, span)
    }

    /** Совместимый диапазон ±12 дБ для получателей прежнего набора точек. */
    fun curve(gains: List<Double>, count: Int = CURVE_POINTS): List<Pair<Double, Double>> =
        response(gains, null, count).points.map { (part, db) -> part to db.coerceIn(-EqMath.MAX_DB, EqMath.MAX_DB) }
}

/**
 * Свои пресеты эквалайзера: JSON-строка `[{name, gains}]` под ключом `audio.eq_presets` (как на iOS и ПК). Новые сверху,
 * одинаковое название заменяет старое.
 */
object EqualizerUserPresets {
    const val KEY = "audio.eq_presets"
    const val MAX_NAME = 24

    @Serializable
    private class Item(val name: String, val gains: List<Double>)

    private val json = Json { ignoreUnknownKeys = true }

    /** Битая строка, пустое имя, не 12 чисел и повтор имени — пропускаются; числа зажимаются в ±12 дБ. */
    fun parse(raw: String?): List<EqMath.Preset> {
        if (raw.isNullOrBlank()) return emptyList()
        val items = runCatching { json.decodeFromString<List<Item>>(raw) }.getOrNull() ?: return emptyList()
        val seen = HashSet<String>()
        return items.mapNotNull { item ->
            val name = item.name.trim()
            if (name.isEmpty() || item.gains.size != EqMath.BANDS || !seen.add(name)) return@mapNotNull null
            EqMath.Preset(name, item.gains.map(EqMath::clamp))
        }
    }

    /** Пустой список — пустая строка. */
    fun encode(presets: List<EqMath.Preset>): String {
        if (presets.isEmpty()) return ""
        return json.encodeToString(presets.map { Item(it.name, it.gains) })
    }

    /** Сохранить кривую под названием (до [MAX_NAME] знаков); пустое название — список без изменений. */
    fun adding(name: String, gains: List<Double>, list: List<EqMath.Preset>): List<EqMath.Preset> {
        val clean = name.trim().take(MAX_NAME)
        if (clean.isEmpty()) return list
        return listOf(EqMath.Preset(clean, EqMath.normalize(gains))) + list.filter { it.name != clean }
    }

    fun removing(name: String, list: List<EqMath.Preset>): List<EqMath.Preset> = list.filter { it.name != name }

    fun load(store: SoundStore): List<EqMath.Preset> = parse(store.getString(KEY))

    fun save(store: SoundStore, list: List<EqMath.Preset>) = store.putString(KEY, encode(list))
}

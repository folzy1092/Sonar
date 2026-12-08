package com.folzy.sonar.core.sync

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.array
import com.folzy.sonar.core.model.bool
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.isObject
import com.folzy.sonar.core.model.number
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Звук трека («Для этого трека») в синке — порт `TrackSound.normalized()` / `fromSync` / `json` с iPhone
// (`ios/Sonar/Core/Library/TrackSound.swift`) и ПК (`windows/src-tauri/src/store/track_sound.rs`). Модели `TrackSound` на Android
// пока нет (`LibraryStore.sounds` — сырая JSON-строка), поэтому здесь только значение: пределы и округление те же, что у
// остальных клиентов. **Менять во всех местах: iOS, Windows, Android.** Вид значения всегда один (`canonical`): стабильные
// числа и порядок полей, иначе журнал синка принял бы смену формата записи за правку.
internal object TrackSoundSync {
    private const val EQ_BANDS = 12
    private const val EQ_MAX_DB = 12.0
    private const val SPACE_MAX = 16.0
    private val RATE_RANGE = 0.5..2.0
    private val PITCH_RANGE = -12.0..12.0

    /** Из сырого JSON хранилища в значение `sound` для `track_pref`; не разобралось — null. */
    fun toSync(raw: String): JsonObject? {
        val parsed = try {
            SonarJson.parseToJsonElement(raw)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return canonical(parsed)
    }

    /** `speed` для старых клиентов — скорость звука. */
    fun rate(sound: JsonObject): JsonElement = sound.getValue("rate")

    /** Из значения `track_pref`: `sound`, а у старых клиентов (только «Запомнить скорость») — из `speed`. Ничего — null. */
    fun fromSync(value: JsonElement): String? {
        val sound = value["sound"]
        if (sound.isObject) return canonical(sound)?.toString()
        val speed = value["speed"].number ?: return null
        return canonical(JsonObject(mapOf("rate" to JsonPrimitive(speed))))?.toString()
    }

    /** Нормализованный `sound`: пределы, округление, те же поля, что шлёт iPhone. Не числа или нет `rate` — null. */
    fun canonical(sound: JsonElement): JsonObject? {
        if (!sound.isObject) return null
        val rate = sound["rate"].number?.takeIf { it.isFinite() } ?: return null
        val pitch = (sound["pitch"].number ?: 0.0).takeIf { it.isFinite() } ?: return null
        val reverb = (sound["reverb"].number ?: 0.0).takeIf { it.isFinite() } ?: return null
        val space = (sound["space"].number ?: 0.0).let { if (it.isFinite()) clampSpace(it) else 0 }
        return JsonObject(
            linkedMapOf(
                "rate" to JsonPrimitive(round(rate.coerceIn(RATE_RANGE), 100.0)),
                "pitch" to JsonPrimitive(round(pitch.coerceIn(PITCH_RANGE), 10.0)),
                "linked" to JsonPrimitive(sound["linked"].bool ?: false),
                "reverb" to JsonPrimitive(round(reverb.coerceIn(0.0..1.0), 100.0)),
                "eq" to (eqCurve(sound["eq"]) ?: JsonNull),
                "space" to JsonPrimitive(space),
            ),
        )
    }

    /** Кривая: ровно 12 конечных чисел, каждое ±12 дБ с шагом 0.1; иначе — общая кривая (null). */
    private fun eqCurve(value: JsonElement): JsonArray? {
        val gains = value.array?.mapNotNull { it.number } ?: return null
        if (gains.size != EQ_BANDS || !gains.all { it.isFinite() }) return null
        return JsonArray(gains.map { JsonPrimitive(round(max(-EQ_MAX_DB, min(EQ_MAX_DB, it)), 10.0)) })
    }

    private fun clampSpace(value: Double): Int = min(SPACE_MAX, max(0.0, roundHalfAway(value))).toInt()

    /** `+ 0.0` — чтобы минус-ноль не писался как «-0.0». */
    private fun round(value: Double, per: Double): Double = roundHalfAway(value * per) / per + 0.0

    /** Как `rounded()` в Swift и `f64::round` в Rust: .5 уходит от нуля. */
    private fun roundHalfAway(x: Double): Double = if (x < 0) -floor(abs(x) + 0.5) else floor(x + 0.5)
}

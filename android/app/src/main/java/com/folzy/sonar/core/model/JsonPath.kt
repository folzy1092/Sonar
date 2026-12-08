package com.folzy.sonar.core.model

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Замена `JSONValue.swift` (`ios/Sonar/Core/Models/JSONValue.swift`): сырой ответ сервиса — kotlinx `JsonElement`,
// а цепочки `json["a"]["b"][0]` дают эти расширения. Отсутствующий ключ или индекс — `JsonNull`, поэтому цепочки
// безопасны, как на iPhone и в `serde_json::Value` на ПК.

/** Общий разбор JSON: лишние поля игнорируются, `null`-поля не пишутся (как синтезированный `Codable`), значения по умолчанию пишутся. */
val SonarJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

operator fun JsonElement.get(key: String): JsonElement = (this as? JsonObject)?.get(key) ?: JsonNull

operator fun JsonElement.get(index: Int): JsonElement = (this as? JsonArray)?.getOrNull(index) ?: JsonNull

val JsonElement.isNull: Boolean get() = this is JsonNull

val JsonElement.isObject: Boolean get() = this is JsonObject

val JsonElement.string: String? get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Целое: число без дробной части (id, длительности, счётчики). Строка `"5"` — не число. */
val JsonElement.int: Int?
    get() = long?.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()

val JsonElement.long: Long?
    get() {
        val primitive = (this as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull } ?: return null
        primitive.content.toLongOrNull()?.let { return it }
        val double = primitive.content.toDoubleOrNull() ?: return null
        return if (double.rem(1.0) == 0.0 && kotlin.math.abs(double) < MAX_EXACT_DOUBLE) double.toLong() else null
    }

/** Любое число (длительности с дробью). */
val JsonElement.number: Double?
    get() = (this as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.content?.toDoubleOrNull()

val JsonElement.bool: Boolean?
    get() = (this as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.content?.let {
        when (it) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

val JsonElement.array: List<JsonElement>? get() = this as? JsonArray

/** Пусто, если не массив. */
val JsonElement.items: List<JsonElement> get() = array ?: emptyList()

/** id бывает и строкой, и числом. */
val JsonElement.idString: String? get() = string ?: long?.toString()

/** Значение по пути: `json.at("user", "avatar", 0)`; ключ — строка, индекс — число. */
fun JsonElement.at(vararg path: Any): JsonElement =
    path.fold(this) { node, step ->
        when (step) {
            is String -> node[step]
            is Int -> node[step]
            else -> JsonNull
        }
    }

private const val MAX_EXACT_DOUBLE = 9e15

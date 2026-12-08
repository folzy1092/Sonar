package com.folzy.sonar.app.nav

import com.folzy.sonar.core.stats.RecapRef
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

// `RecapRef` лежит в `core/stats` и не сериализуется сам, а маршрут `Route.Recap` переживает поворот и смерть процесса
// в JSON стеков. Пишем его так же, как ключ итогов (`RecapRef.id`): `month-2026-11`, `year-2026`.

/** `month-2026-11` / `year-2026` → [RecapRef]; всё прочее (в том числе месяц вне 1–12) — `null`. */
fun parseRecapRef(id: String): RecapRef? {
    val parts = id.split('-')
    val year = parts.getOrNull(1)?.toIntOrNull() ?: return null
    return when {
        parts.size == 2 && parts[0] == "year" -> RecapRef.year(year)
        parts.size == 3 && parts[0] == "month" -> parts[2].toIntOrNull()?.takeIf { it in 1..MONTHS }?.let { RecapRef.month(year, it) }
        else -> null
    }
}

private const val MONTHS = 12

object RecapRefSerializer : KSerializer<RecapRef> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("RecapRef", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: RecapRef) = encoder.encodeString(value.id)

    override fun deserialize(decoder: Decoder): RecapRef {
        val id = decoder.decodeString()
        return parseRecapRef(id) ?: throw SerializationException("Неизвестные итоги: $id")
    }
}

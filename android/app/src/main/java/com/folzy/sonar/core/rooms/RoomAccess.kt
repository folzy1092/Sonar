package com.folzy.sonar.core.rooms

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
data class RoomAccess(
    val version: Long,
    val paused: Boolean,
    @SerialName("password_required") val passwordRequired: Boolean,
    @SerialName("can_remove") val canRemove: Boolean = false,
) {
    init { require(version >= 0) }

    fun pause(value: Boolean): JsonObject = buildJsonObject {
        put("version", version)
        put("paused", value)
    }

    /** Отсутствующее поле сохраняет пароль, явный null его удаляет. */
    fun password(value: String?): JsonObject = buildJsonObject {
        require(value == null || validRoomPassword(value))
        put("version", version)
        if (value == null) put("password", JsonNull) else put("password", value)
    }
}

fun validRoomPassword(value: String): Boolean =
    value.isNotBlank() && value.codePointCount(0, value.length) <= 128 &&
        value.codePoints().noneMatch { it in 0xD800..0xDFFF }

internal fun entryBody(password: String, blend: Boolean = false): JsonObject = buildJsonObject {
    require(validRoomPassword(password))
    put("password", password)
    put("transport_version", if (blend) 3 else 2)
}

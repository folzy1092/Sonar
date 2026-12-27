package com.folzy.sonar.core.rooms

import com.folzy.sonar.core.model.SonarJson
import com.folzy.sonar.core.model.string
import kotlin.math.floor
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

// Формы и сообщения сокета комнат (docs/API.md «Комнаты») — верхняя часть iPhone `ios/Sonar/Core/Rooms/RoomLive.swift`
// и ПК `windows/src/lib/rooms/room-live.svelte.ts`: сборка и разбор JSON без состояния. Менять во всех трёх местах;
// тесты — `RoomLiveTest`.

@Serializable
data class RoomInvite(
    @SerialName("room_id") val roomId: String,
    val from: String,
)

data class RoomSuggestion(val by: String, val ref: String)

data class RoomLimit(val free: Int, val deep: Int, val blend: Boolean = false) {
    companion object {
        val standard = RoomLimit(free = RoomCore.MAX_MEMBERS, deep = RoomCore.MAX_MEMBERS_DEEP)
    }
}

data class RoomList(val rooms: List<Room>, val invites: List<RoomInvite>, val complete: Boolean = true)

/** Кнопка тоста («Войти»). */
data class RoomToastAction(val label: String, val run: () -> Unit)

/** То, что приходит по сокету. */
sealed interface RoomEvent {
    data class Pong(val t0: Long, val serverTs: Long) : RoomEvent
    data class State(val room: Room, val pauseCheck: String? = null) : RoomEvent
    data class Error(val room: String, val code: String) : RoomEvent
    data class Suggested(val room: String, val by: String, val ref: String) : RoomEvent
    data class Invite(val roomId: String, val from: String) : RoomEvent
}

/** Сообщения сокета комнат: сборка и разбор без состояния. Ключи JSON — по алфавиту, как на iPhone. */
object RoomWire {
    private fun json(fields: Map<String, JsonElement>): String =
        SonarJson.encodeToString(JsonObject.serializer(), JsonObject(fields.toSortedMap()))

    fun op(op: RoomOp): Map<String, JsonElement> {
        val out = mutableMapOf<String, JsonElement>("type" to JsonPrimitive(op.name))
        when (op) {
            is RoomOp.Play -> op.position?.let { out["position_ms"] = JsonPrimitive(it) }
            is RoomOp.Pause -> out["position_ms"] = JsonPrimitive(op.position)
            is RoomOp.SpeedSet -> out["speed"] = JsonPrimitive(op.speed)
            is RoomOp.Seek -> out["position_ms"] = JsonPrimitive(op.position)
            is RoomOp.Jump -> out["index"] = JsonPrimitive(op.index)
            is RoomOp.QueueRemove -> out["index"] = JsonPrimitive(op.index)
            is RoomOp.QueueAdd -> out["ref"] = JsonPrimitive(op.ref)
            is RoomOp.Suggest -> out["ref"] = JsonPrimitive(op.ref)
            is RoomOp.QueueMove -> {
                out["from"] = JsonPrimitive(op.from)
                out["to"] = JsonPrimitive(op.to)
            }
            is RoomOp.LeaderSet -> out["username"] = JsonPrimitive(op.username)
            is RoomOp.QueueEditorSet -> {
                out["username"] = JsonPrimitive(op.username)
                out["on"] = JsonPrimitive(op.on)
            }
            is RoomOp.QueueVote -> {
                out["entry_id"] = JsonPrimitive(op.entryId)
                out["on"] = JsonPrimitive(op.on)
            }
            is RoomOp.QueueReady -> {
                out["entry_id"] = JsonPrimitive(op.entryId)
                out["ready"] = JsonPrimitive(op.ready)
            }
            is RoomOp.DjSet -> {
                out["username"] = JsonPrimitive(op.username)
                out["on"] = JsonPrimitive(op.on)
            }
            is RoomOp.Join, RoomOp.Leave, RoomOp.Next, RoomOp.Prev, RoomOp.QueueClear, RoomOp.Close -> Unit
        }
        return out
    }

    fun opMessage(room: String, op: RoomOp, clientRev: Int): String = json(
        mapOf(
            "type" to JsonPrimitive("room.op"),
            "room" to JsonPrimitive(room),
            "op" to JsonObject(op(op).toSortedMap()),
            "client_rev" to JsonPrimitive(clientRev),
        ),
    )

    internal fun blend(room: Room, command: RoomBlendCommand): String = json(mapOf(
        "type" to JsonPrimitive("room.op"),
        "room" to JsonPrimitive(room.id),
        "op" to command.body(),
        "client_rev" to JsonPrimitive(room.rev),
    ))

    fun join(room: String, pauseCheck: String? = null, blend: Boolean = false): String = json(buildMap {
        put("type", JsonPrimitive("room.join"))
        put("room", JsonPrimitive(room))
        put("transport_version", JsonPrimitive(if (blend) 3 else 2))
        if (pauseCheck != null) put("pause_check", JsonPrimitive(pauseCheck))
    })

    fun leave(room: String): String = json(mapOf("type" to JsonPrimitive("room.leave"), "room" to JsonPrimitive(room)))

    fun suggest(room: String, ref: String): String = json(
        mapOf("type" to JsonPrimitive("room.suggest"), "room" to JsonPrimitive(room), "ref" to JsonPrimitive(ref)),
    )

    fun ping(t0: Long): String = json(mapOf("type" to JsonPrimitive("ping"), "t0" to JsonPrimitive(t0)))

    /** Событие комнат; чужое, битое или неполное — null. */
    fun parse(text: String): RoomEvent? {
        val raw = try {
            SonarJson.parseToJsonElement(text).jsonObject
        } catch (_: IllegalArgumentException) {
            return null
        }
        return when (raw["type"]?.string) {
            "pong" -> pong(raw)
            "room.state" -> state(raw)
            "room.error" -> {
                val room = raw["room"]?.string ?: return null
                val code = raw["code"]?.string ?: return null
                RoomEvent.Error(room, code)
            }
            "room.suggested" -> {
                val room = raw["room"]?.string ?: return null
                val by = raw["by"]?.string ?: return null
                val ref = raw["ref"]?.string ?: return null
                RoomEvent.Suggested(room, by, ref)
            }
            "room.invite" -> {
                val roomId = raw["room_id"]?.string ?: return null
                val from = raw["from"]?.string ?: return null
                RoomEvent.Invite(roomId, from)
            }
            else -> null
        }
    }

    private fun pong(raw: JsonObject): RoomEvent? {
        val t0 = number(raw["t0"]) ?: return null
        val serverTs = number(raw["server_ts"]) ?: return null
        return RoomEvent.Pong(t0, serverTs)
    }

    private fun state(raw: JsonObject): RoomEvent? {
        val element = raw["room"] as? JsonObject ?: return null
        return try {
            RoomEvent.State(SonarJson.decodeFromJsonElement(Room.serializer(), element), raw["pause_check"]?.string)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** Число из JSON (не строка), округлённое, как `rounded()` в Swift; не конечное или не влезает в `Long` — null. */
    private fun number(element: JsonElement?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        val value = primitive.doubleOrNull ?: return null
        if (!value.isFinite()) return null
        val rounded = if (value < 0) -floor(-value + 0.5) else floor(value + 0.5)
        if (rounded < Long.MIN_VALUE.toDouble() || rounded >= Long.MAX_VALUE.toDouble()) return null
        return rounded.toLong()
    }
}

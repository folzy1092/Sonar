package com.folzy.sonar.core.rooms

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Команды R6 всегда ждут снимка. В них нет локальных URL, путей и настроек звучания. */
internal sealed class RoomBlendCommand(val type: String) {
    data class Offer(val a: String, val b: String, val aEnd: Long, val bEnd: Long) : RoomBlendCommand("offer")
    data class Ready(val id: String, val ready: Boolean) : RoomBlendCommand("ready")
    data class Start(val id: String) : RoomBlendCommand("start")
    data class Cancel(val id: String) : RoomBlendCommand("cancel")
    data class Finish(val id: String) : RoomBlendCommand("finish")

    fun hostAction(room: Room, now: Long, allowed: Boolean): Boolean {
        val p = room.blend
        if (this is Cancel) return id == p?.id
        if (!allowed || room.speed != 1.0) return false
        val position = RoomCore.anchorPosition(room, now)
        return when (this) {
            is Offer -> p == null && a != b && a == room.queue.getOrNull(room.pos)?.entryId &&
                b == room.queue.getOrNull(room.pos + 1)?.entryId && aEnd - position >= 8_000 && bEnd > DURATION
            is Start -> p?.id == id && p.stage == "preparing" && p.matches(room, p.aEnd, p.bEnd) &&
                room.playing && p.aOut - position >= 1_500 && room.members.all { it.username in p.ready }
            else -> false
        }
    }

    fun body() = buildJsonObject {
        put("type", "blend.${this@RoomBlendCommand.type}")
        when (val op = this@RoomBlendCommand) {
            is Offer -> {
                put("version", 1)
                put("a", op.a)
                put("b", op.b)
                put("a_end_ms", op.aEnd)
                put("b_end_ms", op.bEnd)
                put("b_in_ms", 0)
                put("duration_ms", DURATION)
            }
            is Ready -> {
                put("id", op.id)
                put("ready", op.ready)
            }
            is Start -> put("id", op.id)
            is Cancel -> put("id", op.id)
            is Finish -> put("id", op.id)
        }
    }

    companion object {
        const val DURATION = 6_000L
    }
}

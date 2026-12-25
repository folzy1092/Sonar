package com.folzy.sonar.core.rooms

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// Комната совместного прослушивания (docs/ROOMS.md) — порт iPhone `ios/Sonar/Core/Rooms/RoomCore.swift` и ПК
// `windows/src/lib/rooms/room-core.ts`: состояние, роли и права, операции с `rev`. Без сети: сервер комнат следует
// тем же правилам. Правила менять во всех четырёх местах (+ сервер `server/sonar/rooms.py`), в docs/ROOMS.md и в тестах
// (`RoomCoreTest`).
// Время — миллисекунды, `Long` (часы сервера не влезают в `Int`); индексы и `rev` — `Int`.

@Serializable
data class RoomMember(
    val username: String,
    @SerialName("display_name") val displayName: String? = null,
    @SerialName("avatar_url") val avatarUrl: String? = null,
)

@Serializable
data class RoomItem(
    val ref: String,
    @SerialName("added_by") val addedBy: String,
    @SerialName("entry_id") val entryId: String? = null,
)

/** Якорь времени: в момент `serverTs` (часы сервера, мс) лидер был на `position` (мс). */
@Serializable
data class RoomAnchor(
    @SerialName("server_ts_ms") val serverTs: Long,
    @SerialName("position_ms") val position: Long,
)

@Serializable
data class Room(
    val id: String,
    /** Создал комнату, единственный может её закрыть. */
    val host: String,
    /** Чьи Play / пауза / перемотка главные. */
    val leader: String,
    /** Могут менять очередь (хост и лидер — всегда, без записи здесь). */
    val djs: List<String>,
    val members: List<RoomMember>,
    val queue: List<RoomItem>,
    /** Индекс играющего трека в `queue`. */
    val pos: Int,
    val playing: Boolean,
    val anchor: RoomAnchor,
    val rev: Int,
    val closed: Boolean,
) {
    fun isMember(username: String): Boolean = members.any { it.username == username }
}

enum class RoomRole(val title: String) {
    Host("Хост"),
    Leader("Лидер"),
    Dj("Диджей"),
    Listener("Слушатель"),
}

sealed interface RoomOp {
    /** Имя операции в протоколе (docs/API.md «Комнаты»). */
    val name: String

    data class Join(val member: RoomMember) : RoomOp {
        override val name get() = "join"
    }

    data object Leave : RoomOp {
        override val name get() = "leave"
    }

    data class Play(val position: Long? = null) : RoomOp {
        override val name get() = "play"
    }

    data class Pause(val position: Long) : RoomOp {
        override val name get() = "pause"
    }

    data class Seek(val position: Long) : RoomOp {
        override val name get() = "seek"
    }

    data object Next : RoomOp {
        override val name get() = "next"
    }

    data object Prev : RoomOp {
        override val name get() = "prev"
    }

    data class Jump(val index: Int) : RoomOp {
        override val name get() = "jump"
    }

    data class QueueAdd(val ref: String) : RoomOp {
        override val name get() = "queue.add"
    }

    data object QueueClear : RoomOp {
        override val name get() = "queue.clear"
    }

    data class QueueRemove(val index: Int) : RoomOp {
        override val name get() = "queue.remove"
    }

    data class QueueMove(val from: Int, val to: Int) : RoomOp {
        override val name get() = "queue.move"
    }

    data class LeaderSet(val username: String) : RoomOp {
        override val name get() = "leader.set"
    }

    data class DjSet(val username: String, val on: Boolean) : RoomOp {
        override val name get() = "dj.set"
    }

    data class Suggest(val ref: String) : RoomOp {
        override val name get() = "suggest"
    }

    data object Close : RoomOp {
        override val name get() = "close"
    }
}

/** Причина отказа; [code] — как в протоколе (`not_member`, `bad_index`, `no_user`). */
enum class RoomError(val code: String, val message: String?) {
    Closed("closed", "Комната закрыта"),
    Forbidden("forbidden", "У этой роли нет на это прав"),
    Full("full", "В комнате нет мест"),
    NotMember("not_member", "Ты не в комнате"),
    BadIndex("bad_index", "Так нельзя: этот трек играет или очередь кончилась"),
    NoUser("no_user", "Этого участника уже нет в комнате"),

    /** Ничего не изменилось; молчит. */
    Noop("noop", null),
}

/** Итог [RoomCore.apply]: новая комната или отказ (аналог `Result<Room, RoomError>`). */
sealed interface RoomResult {
    data class Ok(val room: Room) : RoomResult
    data class Failure(val error: RoomError) : RoomResult

    val roomOrNull: Room? get() = (this as? Ok)?.room
    val errorOrNull: RoomError? get() = (this as? Failure)?.error
}

object RoomCore {
    /** Участников бесплатно и с Sonar Deep у хоста (решение владельца 2026-11-25; потом — `GET /config`). */
    const val MAX_MEMBERS = 4
    const val MAX_MEMBERS_DEEP = 8
    const val MAX_QUEUE = 1000

    /** Через сколько после команды стартует новый трек: у каждого успевает прогреться поток. */
    const val START_DELAY_MS = 1500L

    /** Как у плеера: дальше этой отметки «назад» — в начало трека, иначе — предыдущий. */
    private const val PREV_RESTART_MS = 3000L

    /** Предел комнаты решает подписка хоста. */
    fun limit(hostHasDeep: Boolean): Int = if (hostHasDeep) MAX_MEMBERS_DEEP else MAX_MEMBERS

    /** Роли участника, сильнейшая первой; не участник — пусто. */
    fun roles(room: Room, username: String): List<RoomRole> {
        if (!room.isMember(username)) return emptyList()
        val out = buildList {
            if (room.host == username) add(RoomRole.Host)
            if (room.leader == username) add(RoomRole.Leader)
            if (username in room.djs) add(RoomRole.Dj)
        }
        return out.ifEmpty { listOf(RoomRole.Listener) }
    }

    fun mainRole(room: Room, username: String): RoomRole? = roles(room, username).firstOrNull()

    fun canControl(room: Room, username: String): Boolean =
        room.isMember(username) && room.leader == username

    fun canEditQueue(room: Room, username: String): Boolean =
        room.isMember(username) && (room.host == username || room.leader == username || username in room.djs)

    fun canManageRoles(room: Room, username: String): Boolean =
        room.isMember(username) && (room.host == username || room.leader == username)

    fun can(room: Room, username: String, op: RoomOp): Boolean {
        if (op is RoomOp.Join) return !room.closed
        if (!room.isMember(username)) return false
        return when (op) {
            is RoomOp.Join -> !room.closed
            RoomOp.Leave, is RoomOp.Suggest -> true
            is RoomOp.Play, is RoomOp.Pause, is RoomOp.Seek, RoomOp.Next, RoomOp.Prev, is RoomOp.Jump ->
                canControl(room, username)
            is RoomOp.QueueAdd, is RoomOp.QueueRemove, is RoomOp.QueueMove -> canEditQueue(room, username)
            is RoomOp.LeaderSet, is RoomOp.DjSet -> canManageRoles(room, username)
            RoomOp.QueueClear, RoomOp.Close -> room.host == username
        }
    }

    /** Позиция лидера сейчас по якорю (часы сервера). */
    fun anchorPosition(playing: Boolean, anchor: RoomAnchor, serverNow: Long): Long =
        if (playing) anchor.position + maxOf(0L, serverNow - anchor.serverTs) else anchor.position

    fun anchorPosition(room: Room, serverNow: Long): Long = anchorPosition(room.playing, room.anchor, serverNow)

    /** Применить операцию участника [by] в момент [serverNow]. Принятая — `rev + 1`, отказ — ошибка. */
    fun apply(room: Room, by: String, op: RoomOp, serverNow: Long, maxMembers: Int = MAX_MEMBERS): RoomResult {
        if (room.closed) return fail(RoomError.Closed)
        if (op is RoomOp.Join) {
            if (op.member.username != by) return fail(RoomError.Forbidden)
            if (room.isMember(by)) return fail(RoomError.Noop)
            if (room.members.size >= maxMembers) return fail(RoomError.Full)
            return done(room) { it.copy(members = it.members + op.member) }
        }
        if (!room.isMember(by)) return fail(RoomError.NotMember)
        if (!can(room, by, op)) return fail(RoomError.Forbidden)

        fun at(position: Long, playing: Boolean? = null): (Room) -> Room = { r ->
            r.copy(
                anchor = RoomAnchor(serverNow, maxOf(0L, position)),
                playing = playing ?: r.playing,
            )
        }
        fun startTrack(pos: Int): (Room) -> Room = { r ->
            r.copy(pos = pos, anchor = RoomAnchor(serverNow + START_DELAY_MS, 0L))
        }
        val now = anchorPosition(room, serverNow)

        return when (op) {
            is RoomOp.Join -> fail(RoomError.Noop)
            RoomOp.Leave -> leave(room, by, serverNow)
            is RoomOp.Play -> {
                if (room.playing && op.position == null) fail(RoomError.Noop)
                else done(room, at(op.position ?: now, playing = true))
            }
            is RoomOp.Pause -> {
                if (!room.playing) fail(RoomError.Noop) else done(room, at(op.position, playing = false))
            }
            is RoomOp.Seek -> done(room, at(op.position))
            RoomOp.Next -> {
                if (room.pos + 1 >= room.queue.size) fail(RoomError.BadIndex)
                else done(room, startTrack(room.pos + 1))
            }
            RoomOp.Prev ->
                // как у плеера: дальше 3 с — в начало трека, иначе — предыдущий
                if (now > PREV_RESTART_MS || room.pos == 0) done(room, at(0L))
                else done(room, startTrack(room.pos - 1))
            is RoomOp.Jump -> {
                if (op.index !in room.queue.indices) fail(RoomError.BadIndex)
                else done(room, startTrack(op.index))
            }
            is RoomOp.QueueAdd -> {
                if (room.queue.size >= MAX_QUEUE) fail(RoomError.Full)
                else done(room) { it.copy(queue = it.queue + RoomItem(op.ref, by, "r${it.rev + 1}")) }
            }
            RoomOp.QueueClear -> {
                if (room.queue.isEmpty() && !room.playing) fail(RoomError.Noop)
                else done(room) {
                    it.copy(queue = emptyList(), pos = 0, playing = false, anchor = RoomAnchor(serverNow, 0L))
                }
            }
            is RoomOp.QueueRemove -> {
                if (op.index !in room.queue.indices || op.index == room.pos) fail(RoomError.BadIndex)
                else done(room) { r ->
                    r.copy(
                        queue = r.queue.filterIndexed { i, _ -> i != op.index },
                        pos = if (op.index < r.pos) r.pos - 1 else r.pos,
                    )
                }
            }
            is RoomOp.QueueMove -> {
                if (op.from !in room.queue.indices || op.to !in room.queue.indices) fail(RoomError.BadIndex)
                else if (op.from == op.to) fail(RoomError.Noop)
                else done(room) { r ->
                    val queue = r.queue.toMutableList()
                    queue.add(op.to, queue.removeAt(op.from))
                    r.copy(queue = queue, pos = movedPos(r.pos, op.from, op.to))
                }
            }
            is RoomOp.LeaderSet -> {
                if (!room.isMember(op.username)) fail(RoomError.NoUser)
                else if (room.leader == op.username) fail(RoomError.Noop)
                // новый лидер подхватывает с той же точки — у слушателей ничего не дёргается
                else done(room) { it.copy(leader = op.username, anchor = RoomAnchor(serverNow, now)) }
            }
            is RoomOp.DjSet -> {
                if (!room.isMember(op.username)) fail(RoomError.NoUser)
                else if ((op.username in room.djs) == op.on) fail(RoomError.Noop)
                else done(room) { r ->
                    r.copy(djs = if (op.on) r.djs + op.username else r.djs.filter { it != op.username })
                }
            }
            is RoomOp.Suggest -> fail(RoomError.Noop)
            RoomOp.Close -> done(room) { it.copy(closed = true, playing = false) }
        }
    }

    private fun leave(room: Room, by: String, serverNow: Long): RoomResult {
        val now = anchorPosition(room, serverNow)
        return done(room) { r ->
            val rest = r.copy(members = r.members.filter { it.username != by })
            when {
                // ушёл хост — комната закрывается: чужую комнату без хозяина никто не закроет
                room.host == by -> rest.copy(closed = true, playing = false)
                // ушёл лидер — пульт возвращается хосту с той же точки
                room.leader == by -> rest.copy(
                    djs = rest.djs.filter { it != by },
                    leader = room.host,
                    anchor = RoomAnchor(serverNow, now),
                )
                else -> rest.copy(djs = rest.djs.filter { it != by })
            }
        }
    }

    /** Куда уезжает играющий трек после перестановки `from → to`. */
    fun movedPos(pos: Int, from: Int, to: Int): Int = when {
        from == pos -> to
        from < pos && to >= pos -> pos - 1
        from > pos && to <= pos -> pos + 1
        else -> pos
    }

    private fun fail(error: RoomError): RoomResult = RoomResult.Failure(error)

    private fun done(room: Room, patch: (Room) -> Room): RoomResult =
        RoomResult.Ok(patch(room).copy(rev = room.rev + 1))

    /** Принять снимок с сервера: только новее нашего. */
    fun accept(local: Room?, incoming: Room): Room =
        if (local != null && local.id == incoming.id && incoming.rev <= local.rev) local else incoming

    /** Новая комната хоста: он же лидер; открывается на паузе. */
    fun newRoom(id: String, host: RoomMember, queue: List<String>, serverNow: Long): Room = Room(
        id = id,
        host = host.username,
        leader = host.username,
        djs = emptyList(),
        members = listOf(host),
        queue = queue.mapIndexed { index, ref -> RoomItem(ref, host.username, "q$index") },
        pos = 0,
        playing = false,
        anchor = RoomAnchor(serverNow, 0L),
        rev = 1,
        closed = false,
    )
}

package com.folzy.sonar.core.rooms

import com.folzy.sonar.playback.SoundMath
import kotlin.math.roundToInt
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
    @SerialName("queue_editor") val queueEditor: Boolean? = null,
    @SerialName("vote_entry") val voteEntry: String? = null,
    @SerialName("next_ready") val nextReady: Boolean? = null,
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
    /** Ведущий вместе с хостом выбирает треки и перематывает. Общий play/pause только у хоста. */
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
    /** Нет поля у старого сервера — слушаем на 1×, настройка недоступна. */
    val speed: Double? = null,
    val blend: RoomBlend? = null,
) {
    fun isMember(username: String): Boolean = members.any { it.username == username }

    val speedHundredths: Int get() = RoomCore.validSpeed(speed) ?: 100
    val rate: Double get() = speedHundredths / 100.0
}

/** R6. Общий план двух вхождений. Время и коэффициенты задаёт серверный снимок. */
@Serializable
data class RoomBlend(
    val id: String, val stage: String, val a: String, val b: String, val version: Int,
    @SerialName("a_end_ms") val aEnd: Long, @SerialName("a_out_ms") val aOut: Long,
    @SerialName("b_in_ms") val bIn: Long, @SerialName("b_end_ms") val bEnd: Long,
    @SerialName("duration_ms") val duration: Long, @SerialName("start_ms") val start: Long?,
    val gains: List<List<Double>>, val rates: List<Double>, val ready: List<String>,
) {
    data class Frame(val aMs: Long, val bMs: Long, val aGain: Double, val bGain: Double,
                     val runB: Boolean, val finished: Boolean)

    fun matches(room: Room, lengthA: Long, lengthB: Long): Boolean {
        if (version != 1 || rates != listOf(1.0, 1.0) || room.closed || room.speed != 1.0 ||
            room.queue.getOrNull(room.pos)?.entryId != a || room.queue.getOrNull(room.pos + 1)?.entryId != b ||
            a == b || duration !in 500..30000 || listOf(aEnd, aOut, bIn, bEnd, lengthA, lengthB).any { it !in 0..86_400_000 } ||
            aOut + duration != aEnd || bIn + duration >= bEnd || kotlin.math.abs(lengthA - aEnd) > 100 ||
            kotlin.math.abs(lengthB - bEnd) > 100 || gains.size != 33 ||
            gains.first() != listOf(1.0, 0.0) || gains.last() != listOf(0.0, 1.0)) return false
        return gains.indices.all { i ->
            val angle = i * kotlin.math.PI / 64
            val row = gains[i]
            row.size == 2 && kotlin.math.abs(row[0] - kotlin.math.cos(angle)) < 0.000001 &&
                kotlin.math.abs(row[1] - kotlin.math.sin(angle)) < 0.000001
        }
    }

    fun frame(room: Room, now: Long, lengthA: Long, lengthB: Long, held: Boolean): Frame? {
        val time = 0L..9_007_199_254_740_991L
        if (stage != "armed" || room.blend != this || !matches(room, lengthA, lengthB) ||
            room.anchor.position !in 0..86_400_000 || room.anchor.serverTs !in time || now !in time ||
            start != (if (room.playing) room.anchor.serverTs + aOut - room.anchor.position else null)) return null
        val elapsed = RoomCore.anchorPosition(room, now) - aOut
        val fraction = elapsed.coerceIn(0, duration) * 32.0 / duration
        val index = minOf(31, fraction.toInt())
        fun gain(side: Int): Double {
            val x = gains[index][side]
            return x + (gains[index + 1][side] - x) * (fraction - index)
        }
        return Frame(minOf(aEnd, aOut + elapsed), minOf(bEnd, bIn + maxOf(0, elapsed)), gain(0), gain(1),
            !held && room.playing && elapsed >= 0 && bIn + elapsed < bEnd, elapsed >= duration)
    }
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

    data class SpeedSet(val speed: Double) : RoomOp {
        override val name get() = "speed.set"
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

    data class QueueEditorSet(val username: String, val on: Boolean) : RoomOp {
        override val name get() = "queue.editor.set"
    }

    data class QueueVote(val entryId: String, val on: Boolean) : RoomOp {
        override val name get() = "queue.vote"
    }

    data class QueueReady(val entryId: String, val ready: Boolean?) : RoomOp {
        override val name get() = "queue.ready"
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
    Incompatible("incompatible", "Для общей скорости всем участникам нужно обновить Sonar"),
    BadSpeed("bad_speed", "Допустимая скорость от 0,50× до 2,00× с шагом 0,01×"),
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
        room.isMember(username) && (room.host == username || room.leader == username)

    fun validSpeed(speed: Double?): Int? {
        if (speed == null || !speed.isFinite() || speed !in SoundMath.RATE_MIN..SoundMath.RATE_MAX) return null
        return (speed * 100).roundToInt().takeIf { it / 100.0 == speed }
    }

    fun canChangeSpeed(room: Room, username: String): Boolean =
        !room.closed && validSpeed(room.speed) != null && room.isMember(username) &&
            (room.host == username || username in room.djs)

    fun supportsChoices(room: Room): Boolean =
        room.members.isNotEmpty() && room.members.all { it.queueEditor != null }

    fun canEditQueue(room: Room, username: String): Boolean =
        room.members.any { it.username == username && (room.host == username || room.leader == username ||
            username in room.djs || (it.queueEditor == true && supportsChoices(room))) }

    fun canManageRoles(room: Room, username: String): Boolean =
        room.isMember(username) && room.host == username

    fun can(room: Room, username: String, op: RoomOp): Boolean {
        if (op is RoomOp.Join) return !room.closed
        if (!room.isMember(username)) return false
        return when (op) {
            is RoomOp.Join -> !room.closed
            RoomOp.Leave, is RoomOp.Suggest -> true
            is RoomOp.Play, is RoomOp.Pause -> room.host == username
            is RoomOp.SpeedSet -> canChangeSpeed(room, username)
            is RoomOp.Seek, RoomOp.Next, RoomOp.Prev, is RoomOp.Jump -> canControl(room, username)
            is RoomOp.QueueAdd, is RoomOp.QueueRemove, is RoomOp.QueueMove -> canEditQueue(room, username)
            is RoomOp.QueueEditorSet -> supportsChoices(room) && canManageRoles(room, username)
            is RoomOp.QueueVote, is RoomOp.QueueReady -> supportsChoices(room)
            is RoomOp.LeaderSet, is RoomOp.DjSet -> canManageRoles(room, username)
            RoomOp.QueueClear, RoomOp.Close -> room.host == username
        }
    }

    /** Позиция лидера сейчас по якорю (часы сервера). */
    fun anchorPosition(playing: Boolean, anchor: RoomAnchor, serverNow: Long, speedHundredths: Int = 100): Long =
        if (playing) anchor.position + (maxOf(0L, serverNow - anchor.serverTs) * speedHundredths + 50) / 100
        else anchor.position

    fun anchorPosition(room: Room, serverNow: Long): Long =
        anchorPosition(room.playing, room.anchor, serverNow, room.speedHundredths)

    fun advanceWait(room: Room, serverNow: Long, duration: Long): Long {
        val remaining = maxOf(0L, duration - anchorPosition(room, serverNow))
        val speed = room.speedHundredths
        return maxOf(0L, room.anchor.serverTs - serverNow) + (remaining * 100 + speed - 1) / speed
    }

    /** Применить операцию участника [by] в момент [serverNow]. Принятая — `rev + 1`, отказ — ошибка. */
    fun apply(room: Room, by: String, op: RoomOp, serverNow: Long, maxMembers: Int = MAX_MEMBERS): RoomResult {
        if (room.closed) return fail(RoomError.Closed)
        if (op is RoomOp.Join) {
            if (op.member.username != by) return fail(RoomError.Forbidden)
            if (room.isMember(by)) return fail(RoomError.Noop)
            if (room.members.size >= maxMembers) return fail(RoomError.Full)
            val added = if (supportsChoices(room)) fresh(op.member) else op.member
            return done(room) { it.copy(members = it.members + added) }
        }
        if (!room.isMember(by)) return fail(RoomError.NotMember)
        if (op is RoomOp.SpeedSet && validSpeed(room.speed) == null) return fail(RoomError.Incompatible)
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
                if (room.playing) fail(RoomError.Noop)
                else done(room, at(op.position ?: now, playing = true))
            }
            is RoomOp.Pause -> {
                if (!room.playing) fail(RoomError.Noop) else done(room, at(now, playing = false))
            }
            is RoomOp.SpeedSet -> {
                val speed = validSpeed(op.speed) ?: return fail(RoomError.BadSpeed)
                if (speed == room.speedHundredths) fail(RoomError.Noop)
                else done(room) {
                    it.copy(speed = speed / 100.0, anchor = RoomAnchor(maxOf(serverNow, room.anchor.serverTs), now))
                }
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
            is RoomOp.QueueEditorSet, is RoomOp.QueueVote, is RoomOp.QueueReady -> {
                val target = if (op is RoomOp.QueueEditorSet) op.username else by
                val member = room.members.find { it.username == target } ?: return fail(RoomError.NoUser)
                val changed = when (op) {
                    is RoomOp.QueueEditorSet -> {
                        if (target == room.host) return fail(RoomError.Forbidden)
                        if (op.on == member.queueEditor) return fail(RoomError.Noop)
                        member.copy(queueEditor = op.on)
                    }
                    is RoomOp.QueueReady -> {
                        if (op.entryId.isBlank() || room.queue.getOrNull(room.pos + 1)?.entryId != op.entryId) {
                            return fail(RoomError.BadIndex)
                        }
                        if (op.ready == member.nextReady) return fail(RoomError.Noop)
                        member.copy(nextReady = op.ready)
                    }
                    is RoomOp.QueueVote -> {
                        if (op.entryId.isBlank() || (room.pos + 1..room.queue.lastIndex).none { room.queue[it].entryId == op.entryId }) {
                            return fail(RoomError.BadIndex)
                        }
                        if (op.on == (member.voteEntry == op.entryId)) return fail(RoomError.Noop)
                        member.copy(voteEntry = op.entryId.takeIf { op.on })
                    }
                    else -> return fail(RoomError.Forbidden)
                }
                done(room) { r -> r.copy(members = r.members.map { if (it.username == target) changed else it }) }
            }
            is RoomOp.LeaderSet -> {
                if (!room.isMember(op.username)) fail(RoomError.NoUser)
                else if (room.leader == op.username) fail(RoomError.Noop)
                // новый лидер подхватывает с той же точки — у слушателей ничего не дёргается
                else done(room) { it.copy(leader = op.username, anchor = leaderAnchor(room, serverNow)) }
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

    private fun leaderAnchor(room: Room, serverNow: Long) = RoomAnchor(
        if (room.playing) maxOf(serverNow, room.anchor.serverTs) else serverNow,
        anchorPosition(room, serverNow),
    )

    private fun leave(room: Room, by: String, serverNow: Long): RoomResult {
        return done(room) { r ->
            val rest = r.copy(members = r.members.filter { it.username != by })
            when {
                // ушёл хост — комната закрывается: чужую комнату без хозяина никто не закроет
                room.host == by -> rest.copy(closed = true, playing = false)
                // ушёл лидер — пульт возвращается хосту с той же точки
                room.leader == by -> rest.copy(
                    djs = rest.djs.filter { it != by },
                    leader = room.host,
                    anchor = leaderAnchor(room, serverNow),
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

    private fun fresh(member: RoomMember) = member.copy(queueEditor = false, voteEntry = null, nextReady = null)

    private fun done(room: Room, patch: (Room) -> Room): RoomResult {
        val next = patch(room).copy(rev = room.rev + 1)
        if (!supportsChoices(room)) return RoomResult.Ok(next)
        if (next.closed) return RoomResult.Ok(next.copy(members = next.members.map(::fresh)))
        if (next.queue === room.queue && next.pos == room.pos) return RoomResult.Ok(next)
        val future = next.queue.asSequence().drop(next.pos + 1).mapNotNull { it.entryId }.toSet()
        val upcoming = next.queue.getOrNull(next.pos + 1)?.entryId
        val same = upcoming != null && upcoming == room.queue.getOrNull(room.pos + 1)?.entryId
        return RoomResult.Ok(next.copy(members = next.members.map { member ->
            member.copy(voteEntry = member.voteEntry?.takeIf { it in future }, nextReady = member.nextReady.takeIf { same })
        }))
    }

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
        speed = 1.0,
    )
}

package com.folzy.sonar.features.social

import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.Room
import com.folzy.sonar.core.rooms.RoomCore
import com.folzy.sonar.core.rooms.RoomItem
import com.folzy.sonar.core.rooms.RoomLimit
import com.folzy.sonar.core.rooms.RoomLive
import com.folzy.sonar.core.rooms.RoomMember
import com.folzy.sonar.core.rooms.RoomOp
import com.folzy.sonar.core.rooms.RoomPlan
import com.folzy.sonar.core.rooms.RoomSuggestion
import com.folzy.sonar.core.social.FriendMember

/**
 * Чистые решения экрана «Комнаты» — то, что на iPhone зашито прямо во `View`
 * (`ios/Sonar/Features/Social/SocialPreviewView.swift`). Без Compose, плеера и сети. Менять вместе с iPhone.
 */
object RoomsLogic {
    /** Что показывать под приглашениями (порядок условий — как `roomContent` на iPhone). */
    enum class Content { Unavailable, Room, Closed, Loading, NoRoom }

    fun content(usable: Boolean, room: Room?, loaded: Boolean): Content = when {
        !usable -> Content.Unavailable
        room != null && !room.closed -> Content.Room
        room?.closed == true -> Content.Closed
        !loaded -> Content.Loading
        else -> Content.NoRoom
    }

    /** Подсказка вместо экрана: без входа или в офлайне. [title] — строка раздела, [footer] — пояснение под ним. */
    data class Unavailable(val title: String, val footer: String)

    fun unavailable(offline: Boolean): Unavailable =
        if (offline) {
            Unavailable(
                title = t("Офлайн: сообщество недоступно"),
                footer = t("Выключи офлайн-режим, чтобы слушать вместе и переписываться."),
            )
        } else {
            Unavailable(
                title = t("Нужен вход в аккаунт"),
                footer = t("Войди в аккаунт Sonar: комнаты и сообщения живут на сервере."),
            )
        }

    // --- общее

    fun roomTitle(room: Room?, nameOf: (String) -> String): String =
        if (room == null) t("Моя комната") else t("Комната {name}", mapOf("name" to nameOf(room.host)))

    /** Сколько мест в комнате: решает подписка хоста (свою знаем, чужую — по тому, что уже сидит больше `free`). */
    fun capacity(limit: RoomLimit, room: Room, me: String, meHasDeep: Boolean): Int =
        RoomLive.roomCapacity(limit, memberCount = room.members.size, hostIsMeAndDeep = room.host == me && meHasDeep)

    /** Имя друга: отображаемое, иначе ник. */
    fun friendName(friend: FriendMember): String = friend.displayName.ifEmpty { friend.username }

    /** Для аватара с буквой: как на iPhone, только имя, без картинки. */
    fun avatarOf(name: String, username: String): FriendMember = FriendMember(username = username, displayName = name)

    // --- «Сейчас играет»

    /** Карточка играющего трека комнаты; нет её в кэше или индекс вне очереди — `null`. */
    fun currentTrack(room: Room, tracks: Map<String, Track>): Track? =
        room.queue.getOrNull(room.pos)?.let { tracks[it.ref] }

    fun trackTitle(track: Track?): String = track?.title ?: "—"

    fun trackArtist(track: Track?): String = track?.artist.orEmpty()

    fun nowPlayingFooter(room: Room, me: String, nameOf: (String) -> String): String =
        if (room.host == me) {
            t("Пульт у тебя: пауза и перемотка — у всех сразу")
        } else if (RoomCore.canControl(room, me)) {
            t("Ты выбираешь треки и перематываешь для всех. Пауза только у тебя.")
        } else {
            t("Пультом управляет {name}", mapOf("name" to nameOf(room.leader)))
        }

    /** Даже ведущий возвращается из личной очереди в комнату явным действием. */
    fun canResync(room: Room, me: String, personal: Boolean = false): Boolean =
        room.isMember(me) && (personal || !RoomCore.canControl(room, me)) && RoomPlan.currentRef(room) != null

    fun mayConfirmClear(shown: Room, current: Room?, me: String): Boolean =
        current != null && !current.closed && current.host == me && current.queue.isNotEmpty() &&
            shown.id == current.id && shown.rev == current.rev && shown.queue == current.queue

    private fun durationOf(track: Track?): Long = (track?.durationMs ?: 0).toLong()

    /** Позиция по якорю (часы сервера), не дальше конца трека. */
    fun position(room: Room, track: Track?, serverNow: Long): Long =
        minOf(durationOf(track), RoomCore.anchorPosition(room, serverNow)).coerceAtLeast(0L)

    /** Доля шкалы 0…1; нет длительности — пустая шкала. */
    fun progress(positionMs: Long, durationMs: Long): Float =
        (positionMs.toDouble() / maxOf(1L, durationMs)).coerceIn(0.0, 1.0).toFloat()

    /** «1:05» — минуты без нуля впереди, секунды из двух цифр. */
    fun clock(ms: Long): String {
        val seconds = maxOf(0L, ms) / 1000
        return "${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
    }

    fun timeLine(positionMs: Long, durationMs: Long): String = "${clock(positionMs)} / ${clock(durationMs)}"

    /**
     * Что отправить кнопкой «Пауза / Играть». Паузу ставим на позиции по часам сервера в момент нажатия, а не на последней
     * отрисованной; длительность неизвестна — ограничения сверху нет.
     */
    fun playPauseOp(room: Room, track: Track?, serverNow: Long): RoomOp {
        if (!room.playing) return RoomOp.Play(null)
        val duration = durationOf(track)
        val limit = if (duration > 0) duration else Long.MAX_VALUE
        return RoomOp.Pause(minOf(limit, RoomCore.anchorPosition(room, serverNow)))
    }

    // --- участники

    fun membersTitle(room: Room, capacity: Int): String = "${t("Участники")} · ${room.members.size} / $capacity"

    /** Подпись роли: «Хост», «Лидер», «Диджей», «Слушатель». */
    fun roleText(room: Room, username: String): String =
        RoomCore.mainRole(room, username)?.let { t(it.title) }.orEmpty()

    /** Хост отдал пульт: он остался хостом, а лидер — другой. */
    fun handedOver(room: Room, username: String): Boolean = room.host == username && room.leader != username

    fun memberSubtitle(room: Room, username: String): String {
        val role = roleText(room, username)
        return if (handedOver(room, username)) "$role · ${t("пульт отдан")}" else role
    }

    /** Хост может назначить диджеем и действующего ведущего. */
    fun canGiveRoles(room: Room, me: String, member: RoomMember): Boolean =
        RoomCore.canManageRoles(room, me) && (member.username != room.leader || canToggleDj(room, member))

    /** «Диджей» не у хоста: ему и так можно всё. */
    fun canToggleDj(room: Room, member: RoomMember): Boolean = member.username != room.host

    fun isDj(room: Room, username: String): Boolean = username in room.djs

    /** Хозяин закрывает комнату, остальные — выходят. */
    fun leaveClosesRoom(room: Room, me: String): Boolean = room.host == me

    // --- «Позвать друга»

    /** Друзья, которых ещё нет в комнате. */
    fun invitable(room: Room, friends: List<FriendMember>?): List<FriendMember> =
        (friends ?: emptyList()).filter { friend -> room.members.none { it.username == friend.username } }

    sealed interface InviteState {
        /** Мест нет. */
        data object Full : InviteState

        /** Звать некого. */
        data object Nobody : InviteState

        /** Ранее загруженных друзей оставляем доступными, даже если очередное чтение не удалось. */
        data class Friends(val list: List<FriendMember>, val notice: InviteNotice? = null) : InviteState
    }

    enum class InviteNotice : InviteState { Loading, Failed }

    fun inviteState(
        room: Room,
        capacity: Int,
        friends: List<FriendMember>?,
        loading: Boolean,
        failed: Boolean,
    ): InviteState {
        if (room.members.size >= capacity) return InviteState.Full
        val notice = when {
            loading -> InviteNotice.Loading
            failed -> InviteNotice.Failed
            friends == null -> InviteNotice.Loading
            else -> null
        }
        val list = invitable(room, friends)
        return if (list.isEmpty()) notice ?: InviteState.Nobody else InviteState.Friends(list, notice)
    }

    // --- очередь и предложения

    /** Кто может менять очередь — «Добавить», остальные — «Предложить». */
    fun queueAddTitle(canEdit: Boolean): String =
        if (canEdit) t("Добавить, что играет у меня") else t("Предложить, что играет у меня")

    fun queueAddOp(canEdit: Boolean, ref: String): RoomOp = if (canEdit) RoomOp.QueueAdd(ref) else RoomOp.Suggest(ref)

    /** «Аня предлагает · Артист» — артист, если карточка трека уже есть. */
    fun suggestionSubtitle(suggestion: RoomSuggestion, track: Track?, nameOf: (String) -> String): String {
        val by = t("{name} предлагает", mapOf("name" to nameOf(suggestion.by)))
        return if (track != null) "$by · ${track.artist}" else by
    }

    fun suggestionTitle(suggestion: RoomSuggestion, track: Track?): String = track?.title ?: suggestion.ref

    /** Как выглядит строка очереди. */
    data class QueueRow(
        val title: String,
        val subtitle: String,
        val coverUrl: String?,
        /** Играет сейчас: подсветка. */
        val current: Boolean,
        /** Уже сыграл: приглушён. */
        val played: Boolean,
        /** По строке можно перейти к треку: у меня пульт и он не играет. */
        val canJump: Boolean,
        /** Есть «✕»: могу менять очередь, и трек не играет. */
        val canRemove: Boolean,
    )

    fun queueRow(
        room: Room,
        index: Int,
        item: RoomItem,
        track: Track?,
        me: String,
        nameOf: (String) -> String,
    ): QueueRow {
        val current = index == room.pos
        val who = if (item.addedBy == me) t("Ты") else nameOf(item.addedBy)
        return QueueRow(
            title = track?.title ?: item.ref,
            subtitle = "${track?.artist.orEmpty()} · $who",
            coverUrl = track?.coverUrl,
            current = current,
            played = index < room.pos,
            canJump = RoomCore.canControl(room, me) && !current,
            canRemove = RoomCore.canEditQueue(room, me) && !current,
        )
    }

    /** Приглушение строк, которые уже сыграли (`opacity(0.55)` на iPhone). */
    const val PLAYED_ALPHA = 0.55f
}

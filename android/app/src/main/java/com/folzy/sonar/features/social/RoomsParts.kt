package com.folzy.sonar.features.social

import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.flags.FeatureFlags
import com.folzy.sonar.core.rooms.RoomBlendCommand
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.rooms.Room
import com.folzy.sonar.core.rooms.RoomCommand
import com.folzy.sonar.core.rooms.RoomControl
import com.folzy.sonar.core.rooms.RoomCore
import com.folzy.sonar.core.rooms.RoomInvite
import com.folzy.sonar.core.rooms.RoomLive
import com.folzy.sonar.core.rooms.RoomMember
import com.folzy.sonar.core.rooms.RoomOp
import com.folzy.sonar.core.rooms.RoomSuggestion
import com.folzy.sonar.features.player.RoomControls
import com.folzy.sonar.features.player.RoomSpeedControl
import com.folzy.sonar.features.friends.FriendAvatar
import com.folzy.sonar.features.settings.RowDivider
import com.folzy.sonar.features.settings.SettingsSection
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.delay

// Карточки экрана «Комнаты» — порт `SocialPreviewView` iPhone (`ios/Sonar/Features/Social/SocialPreviewView.swift`).
// Решения — в `RoomsLogic`; здесь только вид и отправка операций в `RoomLive`.

private val ListenCover = 72.dp
private val ListenCoverRadius = 12.dp
private val QueueCover = 40.dp
private val QueueCoverRadius = 8.dp
private val SideButton = 38.dp
private val SideIcon = 18.dp
private val MainButton = 44.dp
private val MainIcon = 20.dp
private val SmallIcon = 16.dp
private val InfoRowHeight = 52.dp

// Промежутки, которых нет среди `Sp` (4 · 8 · 12 · 16 · 24 …): взяты как на iPhone.
private val ListenGap = 14.dp
private val TitleGap = 3.dp
private val ProgressGap = 6.dp
private val LineGap = 2.dp
private const val TICK_MS = 500L
private const val ROW_OFF_ALPHA = 0.45f

// --- кирпичики (на iPhone — `SystemRow`, `SystemButtonRow`, `chip`)

/** Строка-сообщение в карточке: значок (необязательный) и текст. */
@Composable
internal fun RoomInfoRow(title: String, modifier: Modifier = Modifier, @DrawableRes icon: Int? = null) {
    Row(
        modifier.fillMaxWidth().heightIn(min = InfoRowHeight).padding(horizontal = Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        if (icon != null) {
            Icon(painterResource(icon), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(IconSize.l))
        }
        Text(title, style = TypeScale.body.style(), color = Theme.text)
    }
}

/** Строка-кнопка: значок и текст слева, как `SystemButtonRow`; `tint` красит оба. */
@Composable
internal fun RoomActionRow(
    @DrawableRes icon: Int,
    title: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    tint: Color? = null,
) {
    Row(
        modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else ROW_OFF_ALPHA)
            .heightIn(min = InfoRowHeight)
            .pressable(scale = 0.99f, enabled = enabled, onClick = onClick)
            .padding(horizontal = Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = tint ?: Theme.textSecondary, modifier = Modifier.size(IconSize.l))
        Text(title, style = TypeScale.body.style(), color = tint ?: Theme.text)
    }
}

/** Капсула-выбор: включённая — на подложке акцента, выключенная — тонкий контур. */
@Composable
internal fun RoomChip(title: String, on: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .heightIn(min = Ctl.s)
            .semantics { selected = on }
            .pressable(scale = 0.95f, onClick = onClick)
            .then(if (on) Modifier.background(Theme.accentSoft, CircleShape) else Modifier.border(Line.hair, Theme.line, CircleShape))
            .padding(horizontal = Sp.s3),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            title,
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = if (on) Theme.text else Theme.textSecondary,
        )
    }
}

/** «✕» в строке очереди: убрать трек или отклонить предложение. */
@Composable
private fun RoomRemoveButton(label: String, onClick: () -> Unit) {
    Box(
        Modifier
            .size(Ctl.s)
            .pressable(scale = 0.85f, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_close), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(SmallIcon))
    }
}

// --- приглашения ко мне

@Composable
internal fun InviteCard(invite: RoomInvite, live: RoomLive) {
    SettingsSection(title = null, footer = t("Войдёшь — у вас будет общая очередь, играет у всех одновременно.")) {
        RoomInfoRow(t("{name} зовёт тебя в комнату", mapOf("name" to invite.from)), icon = R.drawable.ic_user_heart)
        RowDivider()
        Row(
            Modifier.padding(horizontal = Sp.s4, vertical = Sp.s3),
            horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        ) {
            RoomChip(t("Не сейчас"), on = false, onClick = { live.decline(invite.roomId) })
            RoomChip(t("Войти"), on = true, onClick = { if (invite in live.invites.value) live.acceptInvite(invite.roomId) })
        }
    }
}

// --- нет комнаты / закрыта / грузится

@Composable
internal fun NoRoomCard(live: RoomLive) {
    SettingsSection(
        title = t("Своей комнаты пока нет"),
        footer = t("Создай комнату и позови друзей: очередь общая, играет у всех в одно время."),
    ) {
        RoomSeedAction(live)
    }
}

@Composable
internal fun LoadingNote(failed: Boolean = false) {
    Text(
        if (failed) t("Не удалось загрузить данные. Попробуй еще раз.") else t("Загружаю…"),
        style = TypeScale.small.style(),
        color = Theme.textTertiary,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(vertical = Sp.s5),
    )
}

// --- «Сейчас играет»

@Composable
internal fun NowPlayingCard(room: Room, track: Track?, live: RoomLive, personal: Boolean) {
    val localPaused by live.localPaused.collectAsState()
    val controls = RoomControls(room, live.me, localPaused)
    val session = live.session
    SettingsSection(
        title = RoomsLogic.roomTitle(room, live::nameOf),
        footer = RoomsLogic.nowPlayingFooter(room, live.me, live::nameOf),
    ) {
        Column(Modifier.padding(Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ListenGap)) {
                CoverImage(track?.coverUrl, ListenCover, ListenCoverRadius)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TitleGap)) {
                    Text(
                        RoomsLogic.trackTitle(track),
                        style = TypeScale.body.style(FontWeight.SemiBold),
                        color = Theme.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        RoomsLogic.trackArtist(track),
                        style = TypeScale.small.style(),
                        color = Theme.textSecondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            NowPlayingProgress(room, track, controls, live)
            controls.pauseNote?.let { Text(it, style = TypeScale.body.style(), color = Theme.text) }
            if (localPaused) {
                RoomChip(t("Вернуться в эфир"), on = false, onClick = {
                    live.transport(room.id, RoomCommand.SetPlaying(true), RoomControl.Room, session)
                })
            } else if (RoomsLogic.canResync(room, live.me, personal)) {
                // слушатель уехал от ведущего (пауза, звонок, плохая сеть) — встать на его позицию сейчас, не ждать подстройки
                RoomChip(t("Синхронизировать"), on = false, onClick = { if (session == live.session) live.resyncNow() })
            }
            RoomSpeedControl(controls, live)
        }
    }
}

/** Шкала и кнопки пульта; позиция пересчитывается раз в секунду (`TimelineView` на iPhone). */
@Composable
private fun NowPlayingProgress(room: Room, track: Track?, controls: RoomControls, live: RoomLive) {
    val session = live.session
    fun command(action: RoomCommand) = live.transport(room.id, action, RoomControl.Room, session)
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(TICK_MS)
            tick += 1
        }
    }
    val duration = (track?.durationMs ?: 0).toLong()
    val position = remember(tick, room, track) { RoomsLogic.position(room, track, live.now()) }
    Column(verticalArrangement = Arrangement.spacedBy(ProgressGap)) {
        LinearProgressIndicator(
            progress = { RoomsLogic.progress(position, duration) },
            modifier = Modifier.fillMaxWidth(),
            color = Theme.accent,
            trackColor = Theme.raisedHigh,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                RoomsLogic.timeLine(position, duration),
                style = TypeScale.meta.style(mono = true),
                color = Theme.textTertiary,
                modifier = Modifier.weight(1f),
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(Sp.s2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircleButton(
                    R.drawable.ic_prev,
                    t("Предыдущий трек"),
                    { command(RoomCommand.Previous) },
                    size = SideButton,
                    iconSize = SideIcon,
                    enabled = controls.canPrevious,
                )
                CircleButton(
                    icon = if (controls.playing) R.drawable.ic_pause_fill else R.drawable.ic_play_fill,
                    contentDescription = controls.toggleLabel,
                    onClick = { command(RoomCommand.Toggle) },
                    size = MainButton,
                    iconSize = MainIcon,
                    enabled = controls.canToggle,
                )
                CircleButton(
                    R.drawable.ic_next,
                    t("Следующий трек"),
                    { command(RoomCommand.Next) },
                    size = SideButton,
                    iconSize = SideIcon,
                    enabled = controls.canNext,
                )
            }
        }
    }
}

// --- участники

@Composable
internal fun MembersCard(room: Room, capacity: Int, live: RoomLive) {
    SettingsSection(
        title = RoomsLogic.membersTitle(room, capacity),
        footer = t("Эквалайзер и эффекты остаются на твоём устройстве."),
    ) {
        room.members.forEachIndexed { index, member ->
            if (index > 0) RowDivider()
            MemberRow(room, member, live)
        }
        RowDivider()
        val closing by live.closing.collectAsState()
        val session = live.session
        if (RoomsLogic.leaveClosesRoom(room, live.me)) {
            var confirmClose by remember(room.id, session) { mutableStateOf(false) }
            RoomActionRow(R.drawable.ic_close, t("Закрыть комнату"), enabled = !closing,
                onClick = { confirmClose = true }, tint = Theme.danger)
            if (confirmClose) ConfirmDialog(
                title = t("Закрыть комнату"),
                message = t("Совместное прослушивание закончится для всех участников."),
                confirmLabel = t("Закрыть"),
                destructive = true,
                onConfirm = {
                    confirmClose = false
                    if (session == live.session) live.op(RoomOp.Close)
                },
                onDismiss = { confirmClose = false },
            )
        } else {
            RoomActionRow(R.drawable.ic_close, t("Выйти из комнаты"), enabled = !closing,
                onClick = { if (session == live.session) live.op(RoomOp.Leave) }, tint = Theme.danger)
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun MemberRow(room: Room, member: RoomMember, live: RoomLive) {
    val name = live.nameOf(member.username)
    val mine = member.username == live.me
    val choices = RoomCore.supportsChoices(room)
    val editor = choices && member.queueEditor == true
    val toggle = choices && room.host == live.me && !mine &&
        (editor || (member.username != room.leader && member.username !in room.djs))
    val canRemove by live.canRemove.collectAsState()
    Column(
        Modifier
            .fillMaxWidth()
            .background(if (mine) Theme.accentSoft else Color.Transparent)
            .padding(horizontal = Sp.s4, vertical = Sp.s3),
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
            FriendAvatar(RoomsLogic.avatarOf(name, member.username), Ctl.m)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(LineGap)) {
                Text(name, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
                Text(RoomsLogic.memberSubtitle(room, member.username), style = TypeScale.small.style(), color = Theme.textTertiary)
                if (editor) Text(t("Правка очереди"), style = TypeScale.small.style(), color = Theme.textSecondary)
                if (choices && !room.queue.getOrNull(room.pos + 1)?.entryId.isNullOrBlank() && member.nextReady != null) {
                    Text(if (member.nextReady) t("Готов слушать") else t("Не могу слушать"),
                        style = TypeScale.small.style(), color = Theme.textSecondary)
                }
            }
            if (canRemove && !mine && room.host == live.me) {
                val session = live.session
                val removing by live.removing.collectAsState()
                val closing by live.closing.collectAsState()
                val pending by live.awaitingConfirmation.collectAsState()
                val enabled = !removing && !closing && !pending
                var confirm by remember(session, room.id, member.username, room.rev) { mutableStateOf(false) }
                val label = t("Исключить из комнаты")
                CircleButton(R.drawable.ic_trash, "$label · @${member.username}", { confirm = true },
                    size = 44.dp, iconSize = SideIcon, enabled = enabled)
                if (confirm && enabled) ConfirmDialog(
                    title = label,
                    message = t("Чтобы вернуться, @{name} понадобится новое приглашение", mapOf("name" to member.username)),
                    confirmLabel = label,
                    destructive = true,
                    onConfirm = {
                        confirm = false
                        live.removeMember(room.id, member.username, room.rev, session)
                    },
                    onDismiss = { confirm = false },
                )
            }
        }
        if (RoomsLogic.canGiveRoles(room, live.me, member) || toggle) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                if (member.username != room.leader) {
                    RoomChip(t("Отдать пульт"), on = false, onClick = { live.op(RoomOp.LeaderSet(member.username)) })
                }
                if (RoomsLogic.canToggleDj(room, member)) {
                    val dj = RoomsLogic.isDj(room, member.username)
                    RoomChip(t("Диджей"), on = dj, onClick = { live.op(RoomOp.DjSet(member.username, !dj)) })
                }
                if (toggle) {
                    val label = t("Правка очереди для {name}", mapOf("name" to name))
                    RoomChip(t("Правка очереди"), editor,
                        { live.queueRowOp(room, RoomOp.QueueEditorSet(member.username, !editor)) },
                        Modifier.semantics { contentDescription = label })
                }
            }
        }
    }
}

// --- «Позвать друга»

@Composable
internal fun InviteFriendsCard(state: RoomsLogic.InviteState, live: RoomLive, onRetry: () -> Unit) {
    SettingsSection(title = t("Позвать друга")) {
        when (state) {
            RoomsLogic.InviteState.Full -> RoomInfoRow(t("В комнате нет мест"))
            RoomsLogic.InviteState.Nobody -> RoomInfoRow(t("Позвать некого: все друзья уже здесь или список пуст"))
            is RoomsLogic.InviteNotice -> InviteLoadNotice(state, onRetry)
            is RoomsLogic.InviteState.Friends -> {
                state.notice?.let {
                    InviteLoadNotice(it, onRetry)
                    RowDivider()
                }
                state.list.forEachIndexed { index, friend ->
                    if (index > 0) RowDivider()
                    val name = RoomsLogic.friendName(friend)
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s2),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
                    ) {
                        FriendAvatar(RoomsLogic.avatarOf(name, friend.username), Ctl.m)
                        Text(
                            name,
                            style = TypeScale.body.style(FontWeight.Medium),
                            color = Theme.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        RoomChip(t("Позвать"), on = false, onClick = {
                            if (SonarApp.friends.list.value?.any { it.username == friend.username } == true) {
                                live.inviteFriend(friend.username, name)
                            }
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun InviteLoadNotice(notice: RoomsLogic.InviteNotice, onRetry: () -> Unit) {
    when (notice) {
        RoomsLogic.InviteNotice.Loading -> RoomInfoRow(t("Загружаю…"))
        RoomsLogic.InviteNotice.Failed -> {
            RoomInfoRow(t("Не удалось загрузить друзей"))
            RowDivider()
            RoomActionRow(R.drawable.ic_refresh, t("Повторить"), onClick = onRetry)
        }
    }
}

// --- очередь и предложения

@Composable
internal fun QueueCard(
    room: Room,
    suggestions: List<RoomSuggestion>,
    tracks: Map<String, Track>,
    playingRef: String?,
    live: RoomLive,
) {
    val edit = RoomCore.canEditQueue(room, live.me)
    val self = room.members.firstOrNull { it.username == live.me && RoomCore.supportsChoices(room) }
    val votes = room.members.mapNotNull { it.voteEntry }.groupingBy { it }.eachCount()
    val waiting by live.awaitingConfirmation.collectAsState()
    var confirmClear by remember(room.id, room.rev, waiting) { mutableStateOf(false) }
    val full = room.queue.size >= RoomCore.MAX_QUEUE
    val next = room.queue.getOrNull(room.pos + 1)
    if (self != null && next != null && !next.entryId.isNullOrBlank()) {
        ReadyCard(room, next.entryId, tracks[next.ref]?.title ?: "…", self, live)
    }
    SettingsSection(title = t("Очередь комнаты")) {
        RoomActionRow(
            icon = R.drawable.ic_plus,
            title = if (edit && full) t("Очередь комнаты заполнена") else RoomsLogic.queueAddTitle(edit),
            enabled = playingRef != null && (!edit || !full),
            onClick = { playingRef?.let { live.op(RoomsLogic.queueAddOp(edit, it)) } },
        )
        if (room.host == live.me && room.queue.isNotEmpty()) {
            RowDivider()
            RoomActionRow(
                R.drawable.ic_trash, t("Очистить очередь"), enabled = !waiting,
                onClick = { confirmClear = true }, tint = Theme.danger,
            )
            if (confirmClear && !waiting) ConfirmDialog(
                title = t("Очистить очередь комнаты?"),
                message = t("Остановить музыку и убрать {count} у всех?", mapOf("count" to tracksCount(room.queue.size))),
                confirmLabel = t("Очистить"),
                destructive = true,
                onConfirm = {
                    confirmClear = false
                    if (RoomsLogic.mayConfirmClear(room, live.room.value, live.me)) live.op(RoomOp.QueueClear)
                },
                onDismiss = { confirmClear = false },
            )
        }
        suggestions.forEach { suggestion ->
            RowDivider()
            SuggestionRow(suggestion, tracks[suggestion.ref], edit, live)
        }
        room.queue.forEachIndexed { index, item ->
            RowDivider()
            val row = RoomsLogic.queueRow(room, index, item, tracks[item.ref], live.me, live::nameOf)
            QueueRow(row, index, room, live)
            if (self != null && index > room.pos && !item.entryId.isNullOrBlank()) {
                QueueVoteRow(room, index, row.title, item.entryId, votes[item.entryId] ?: 0, self.voteEntry == item.entryId,
                    edit, live)
            }
        }
    }
}

@Composable
@OptIn(ExperimentalLayoutApi::class)
private fun ReadyCard(room: Room, entry: String, title: String, self: RoomMember, live: RoomLive) {
    SettingsSection(title = t("Следующий трек"),
        footer = t("Твой ответ видят участники. Если кто-то не может слушать, остальные продолжают.")) {
        RoomInfoRow(title)
        FlowRow(modifier = Modifier.padding(horizontal = Sp.s4, vertical = Sp.s2),
            horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            for (answer in listOf(true, false)) {
                val active = self.nextReady == answer
                RoomChip(if (answer) t("Готов слушать") else t("Не могу слушать"), active, {
                    live.queueRowOp(room, RoomOp.QueueReady(entry, if (active) null else answer))
                })
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QueueVoteRow(room: Room, index: Int, title: String, entry: String, count: Int, voted: Boolean,
    edit: Boolean, live: RoomLive) {
    val label = t("Голос за следующий трек «{track}». Всего голосов {count}",
        mapOf("track" to title, "count" to count.toString()))
    FlowRow(modifier = Modifier.padding(horizontal = Sp.s4, vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Row(Modifier.heightIn(min = Ctl.s).semantics { contentDescription = label; selected = voted }
            .pressable(scale = 0.95f) { live.queueRowOp(room, RoomOp.QueueVote(entry, !voted)) }
            .padding(horizontal = Sp.s3), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Icon(painterResource(if (voted) R.drawable.ic_heart_fill else R.drawable.ic_heart),
                contentDescription = null, tint = if (voted) Theme.accent else Theme.textSecondary,
                modifier = Modifier.size(IconSize.s))
            Text(count.toString(), style = TypeScale.small.style(), color = Theme.text)
        }
        if (edit && index > room.pos + 1 && count > 0) {
            RoomChip(t("Поставить следующим"), false, { live.queueRowOp(room, RoomOp.QueueMove(index, room.pos + 1)) })
        }
    }
}

@Composable
private fun SuggestionRow(suggestion: RoomSuggestion, track: Track?, edit: Boolean, live: RoomLive) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(LineGap)) {
            Text(
                RoomsLogic.suggestionTitle(suggestion, track),
                style = TypeScale.body.style(FontWeight.Medium),
                color = Theme.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                RoomsLogic.suggestionSubtitle(suggestion, track, live::nameOf),
                style = TypeScale.meta.style(),
                color = Theme.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (edit) RoomChip(t("В очередь"), on = false, onClick = { live.resolveSuggestion(suggestion, toQueue = true) })
        RoomRemoveButton(t("Не надо")) { live.resolveSuggestion(suggestion, toQueue = false) }
    }
}

@Composable
private fun QueueRow(row: RoomsLogic.QueueRow, index: Int, room: Room, live: RoomLive) {
    Row(
        Modifier
            .fillMaxWidth()
            .alpha(if (row.played) RoomsLogic.PLAYED_ALPHA else 1f)
            .background(if (row.current) Theme.accentSoft else Color.Transparent)
            .padding(horizontal = Sp.s4, vertical = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Row(
            Modifier.weight(1f).pressable(scale = 0.99f, enabled = row.canJump) { live.queueRowOp(room, RoomOp.Jump(index)) },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        ) {
            CoverImage(row.coverUrl, QueueCover, QueueCoverRadius)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(LineGap)) {
                Text(row.title, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(row.subtitle, style = TypeScale.meta.style(), color = Theme.textTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (row.canRemove) RoomRemoveButton(t("Убрать")) { live.queueRowOp(room, RoomOp.QueueRemove(index)) }
    }
}

@Composable
internal fun RoomBlendCard(room: Room, tracks: Map<String, Track>, live: RoomLive) {
    val p = room.blend
    val host = room.host == live.me
    val waiting by live.awaitingConfirmation.collectAsState()
    var now by remember(room) { mutableLongStateOf(live.now()) }
    LaunchedEffect(room) {
        while (host && room.playing && (p == null || p.stage == "preparing")) {
            delay(500)
            now = live.now()
        }
    }
    val a = room.queue.getOrNull(room.pos)
    val b = room.queue.getOrNull(room.pos + 1)
    val lengthA = p?.aEnd ?: tracks[a?.ref]?.durationMs?.toLong() ?: 0L
    val lengthB = p?.bEnd ?: tracks[b?.ref]?.durationMs?.toLong() ?: 0L
    val issue = when {
        !host || (p != null && p.stage != "preparing") -> null
        SonarApp.remoteFlags.isOff(FeatureFlags.BLEND) -> t("Сведение временно отключено. Ваша настройка сохранится.")
        !SonarDeep.mine(SonarApp.account.user).deep -> t("Для сведения в комнате нужен Deep у хоста.")
        room.speed != 1.0 -> t("Для сведения выбери скорость 1×.")
        lengthA <= 0 || lengthB <= 0 -> t("Загружаю…")
        lengthA - RoomCore.anchorPosition(room, now) < (p?.duration ?: RoomBlendCommand.DURATION) + 2_000 ||
            lengthB <= (p?.duration ?: RoomBlendCommand.DURATION) -> t("До конца трека слишком мало времени для сведения.")
        p != null && !room.playing -> t("Продолжи воспроизведение, чтобы подтвердить переход.")
        else -> null
    }
    SettingsSection(title = t("Сведение"), footer = issue) {
        if (p != null) RoomInfoRow(when (p.stage) {
            "armed" -> t("Переход согласован · {s} с", mapOf("s" to (p.duration / 1000.0).toString().removeSuffix(".0")))
            "preparing" -> t("Готовы к сведению · {n} из {total}",
                mapOf("n" to p.ready.size.toString(), "total" to room.members.size.toString()))
            else -> t("Не все устройства могут воспроизвести переход. Треки пойдут по очереди.")
        })
        if (host) {
            val command = when {
                p == null && a?.entryId != null && b?.entryId != null ->
                    RoomBlendCommand.Offer(a.entryId, b.entryId, lengthA, lengthB)
                p?.stage == "preparing" -> RoomBlendCommand.Start(p.id)
                else -> null
            }
            if (command != null) RoomActionRow(R.drawable.ic_wave,
                if (p == null) t("Подготовить сведение на 6 с") else t("Свести треки"),
                onClick = { live.hostBlend(room, command) },
                enabled = !waiting && issue == null && command.hostAction(room, now, true))
            if (p != null) RoomActionRow(R.drawable.ic_close, t("Без сведения"),
                onClick = { live.hostBlend(room, RoomBlendCommand.Cancel(p.id)) }, enabled = !waiting)
        }
    }
}

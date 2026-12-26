package com.folzy.sonar.features.social

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.rooms.RoomCore
import com.folzy.sonar.core.rooms.RoomLive
import com.folzy.sonar.core.rooms.RoomSeed
import com.folzy.sonar.core.rooms.RoomSeedChoice
import com.folzy.sonar.core.rooms.RoomSeedOrigin
import com.folzy.sonar.core.rooms.RoomSeedPreview
import com.folzy.sonar.features.settings.RowDivider
import com.folzy.sonar.playback.PlaybackCommands
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.launch

/** Один сценарий из Сообщества и личной переписки. В действующей комнате отправляем только приглашение. */
@Composable
internal fun RoomSeedAction(live: RoomLive, peer: String? = null, onOpenRooms: () -> Unit = {}) {
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val room by live.room.collectAsState()
    val busy by live.busy.collectAsState()
    val invites by live.invites.collectAsState()
    val scope = rememberCoroutineScope()
    var checking by remember(owner, peer) { mutableStateOf(false) }
    var show by remember(owner, peer) { mutableStateOf(false) }
    val active = room?.takeUnless { it.closed }
    val together = peer != null && (active?.isMember(peer) == true || invites.any { it.from == peer })
    RoomActionRow(
        icon = if (peer == null) R.drawable.ic_plus else R.drawable.ic_headphone,
        title = when {
            checking -> t("Загружаю…")
            peer == null -> t("Создать комнату")
            together -> t("Открыть комнату")
            active != null -> t("Позвать в комнату")
            else -> t("Слушать вместе")
        },
        enabled = !checking && !busy && !offline && live.usable,
        onClick = {
            if (peer == null) show = true
            else if (together) onOpenRooms()
            else {
                val clickedBy = owner
                scope.launch {
                    checking = true
                    try {
                        if (active == null && !live.load()) return@launch
                        if (clickedBy != SonarApp.account.ownerGeneration.value || !live.usable) return@launch
                        if (live.loadFailed.value || live.room.value?.takeUnless { it.closed }?.isMember(peer) == true ||
                            live.invites.value.any { it.from == peer }) onOpenRooms()
                        else show = true
                    } finally {
                        checking = false
                    }
                }
            }
        },
    )
    if (!show || offline || !live.usable) return
    if (peer != null && active != null) {
        val shownTo = owner
        ConfirmDialog(
            title = t("Слушать вместе"),
            message = t("Пригласить {name} в комнату?", mapOf("name" to peer)),
            confirmLabel = t("Пригласить"),
            onConfirm = {
                show = false
                if (shownTo == SonarApp.account.ownerGeneration.value && live.room.value?.id == active.id) {
                    live.inviteFriend(peer)
                }
            },
            onDismiss = { show = false },
        )
    } else if (active == null) {
        RoomSeedSheet(live, peer, onDismiss = { show = false }, onCreated = {
            show = false
            if (peer != null) onOpenRooms()
        })
    }
}

private fun seedOrigin() = RoomSeedOrigin.of(
    SonarApp.account.ownerGeneration.value, PlaybackCommands.roomGeneration, PlaybackService.state.value,
)

private fun preview() = RoomSeedPreview(seedOrigin(), PlaybackService.state.value, SonarApp.removedTracks.refs.value)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoomSeedSheet(live: RoomLive, peer: String?, onDismiss: () -> Unit, onCreated: () -> Unit) {
    val scope = rememberCoroutineScope()
    val busy by live.busy.collectAsState()
    val playback by PlaybackService.state.collectAsState()
    val removed by SonarApp.removedTracks.refs.collectAsState()
    var view by remember { mutableStateOf(preview()) }
    var choice by remember(view) { mutableStateOf(view.defaultChoice) }
    var pending by remember(view, choice) { mutableStateOf(live.retryFor(view, choice, listOfNotNull(peer))) }
    var failed by remember(view, choice) { mutableStateOf(pending != null) }
    var expired by remember(view, choice) { mutableStateOf(false) }
    val stale = view.origin != seedOrigin() || remember(view, removed) { view.tracks.any { it.ref in removed } }
    val selection = when (choice) {
        RoomSeedChoice.All -> view.tracks
        RoomSeedChoice.Current -> listOfNotNull(view.current)
        RoomSeedChoice.Empty -> emptyList()
    }
    val from = if (choice == RoomSeedChoice.All) view.pos.coerceAtLeast(0) else 0
    val position = pending?.positionMs ?: if (view.current != null) playback.positionMs else 0L
    val playing = pending?.playing ?: (view.current != null && playback.isPlaying)

    fun confirm() {
        if (busy) return
        if (stale || seedOrigin() != view.origin) {
            view = preview()
            return
        }
        val seed = pending ?: view.prepare(
            choice, PlaybackCommands.livePositionMs() ?: playback.positionMs, playback.isPlaying, listOfNotNull(peer),
        ).also { pending = it }
        scope.launch {
            failed = false
            expired = false
            val created = live.createFromQueue(seed, onClosed = {
                pending = null
                expired = true
            }) {
                val hidden = SonarApp.removedTracks.refs.value
                if (seed.refs.any { it in hidden }) null else seedOrigin()
            }
            if (created) onCreated() else failed = !expired
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            LazyColumn(Modifier.weight(1f, fill = false)) {
                item {
                    Text(t("Что добавить в комнату"), style = TypeScale.h2.style(), color = Theme.text,
                        modifier = Modifier.padding(horizontal = Sp.s4))
                    RoomInfoRow(listOfNotNull(t("Доступ по приглашению"), peer).joinToString(" · "))
                    if (view.skipped > 0) RoomInfoRow(t(
                        "Локальные и недоступные треки останутся на устройстве. Пропущено {n}.",
                        mapOf("n" to view.skipped.toString()),
                    ))
                    if (view.tracks.size > RoomCore.MAX_QUEUE) RoomInfoRow(t(
                        "В комнате поместится до {n} треков. Выбери другой вариант.",
                        mapOf("n" to RoomCore.MAX_QUEUE.toString()),
                    ))
                    if (!view.canSendAll && view.current == null) {
                        RoomInfoRow(t("Пустая комната"), icon = R.drawable.ic_queue)
                    } else {
                        if (view.canSendAll) SeedOption(t("Моя очередь") + " · " + tracksCount(view.tracks.size),
                            choice == RoomSeedChoice.All, !busy) { choice = RoomSeedChoice.All }
                        if (view.current != null && view.tracks.size > 1) SeedOption(t("Только этот трек"),
                            choice == RoomSeedChoice.Current, !busy) { choice = RoomSeedChoice.Current }
                        SeedOption(t("Пустая комната"), choice == RoomSeedChoice.Empty, !busy) { choice = RoomSeedChoice.Empty }
                    }
                    if (selection.isNotEmpty()) {
                        RowDivider()
                        if (view.current == null) RoomInfoRow(t("Текущий трек недоступен. Первый трек будет на паузе."))
                        val track = selection[from]
                        val status = if (playing) t("Сейчас играет") else t("На паузе")
                        RoomInfoRow("$status · ${RoomsLogic.clock(position)} · ${from + 1}. ${track.artist} — ${track.title}",
                            icon = R.drawable.ic_music)
                        if (selection.size > 1) RoomInfoRow(t("Состав очереди"))
                    }
                }
                if (selection.size > 1) itemsIndexed(selection) { index, track ->
                    RoomInfoRow("${index + 1}. ${track.artist} — ${track.title}",
                        icon = if (index == from) R.drawable.ic_play_circle else null)
                }
            }
            RowDivider()
            if (stale) RoomInfoRow(t("Очередь изменилась. Проверь её перед отправкой."))
            else if (expired) RoomInfoRow(t("Комната закрыта"))
            else if (failed) RoomInfoRow(t("Не удалось передать всю очередь. Попробуй ещё раз."))
            RoomActionRow(
                icon = if (stale || failed) R.drawable.ic_refresh else R.drawable.ic_plus,
                title = when {
                    busy -> t("Загружаю…")
                    stale -> t("Обновить")
                    failed -> t("Повторить")
                    peer != null -> t("Создать и пригласить {name}", mapOf("name" to peer))
                    else -> t("Создать комнату")
                },
                enabled = !busy, onClick = ::confirm,
            )
        }
    }
}

@Composable
private fun SeedOption(label: String, chosen: Boolean, enabled: Boolean, onClick: () -> Unit) {
    RoomActionRow(
        if (chosen) R.drawable.ic_check else R.drawable.ic_circle, label, onClick,
        modifier = Modifier.semantics { selected = chosen }, enabled = enabled,
    )
}

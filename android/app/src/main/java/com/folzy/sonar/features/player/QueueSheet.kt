package com.folzy.sonar.features.player

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import com.folzy.sonar.core.rooms.RoomContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.features.settings.ListAction
import com.folzy.sonar.features.settings.ListContext
import com.folzy.sonar.features.settings.ListSwipes
import com.folzy.sonar.features.settings.ListSwipeRow
import com.folzy.sonar.features.settings.listSwipes
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.QueueTime
import com.folzy.sonar.playback.RepeatMode
import com.folzy.sonar.playback.wave.WaveStore
import com.folzy.sonar.playback.blend.CrossfadeMath
import com.folzy.sonar.features.player.blend.rememberBlendPrefs
import com.folzy.sonar.features.player.blend.rememberBlendRemoteOff
import com.folzy.sonar.features.player.blend.rememberBlendDeepUser
import com.folzy.sonar.features.player.blend.BlendDeepLock
import com.folzy.sonar.playback.UpcomingRowTarget
import com.folzy.sonar.playback.QueueOrigins
import com.folzy.sonar.ui.components.LocalTrackMenu
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.TrackMenuOpener
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.components.TrackRowColors
import com.folzy.sonar.ui.theme.LocalTypeGrid
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeGrid
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Лист очереди — порт `QueueSheet` iPhone (`Features/Player/FullPlayerView.swift`): заголовок — откуда играет,
// разделы «Ранее» · «Сейчас играет» · «Далее», открыт на текущем треке. Тап по строке — играть с неё; у «Далее» ещё
// меню («Следующим», «В конец», «Убрать») и свайп — действие из «Жестов». «Сохранить очередь», «Авто похожие» и
// перемешивание в шапке листа iPhone — не в этом этапе. Менять в обоих местах: состав разделов, прозрачность «Ранее».

private const val HISTORY_COVER_ALPHA = 0.55f

/** В «Ранее» приглушены обложка и название. Исполнитель и время сохраняют контраст очереди. */
internal fun queueRowColors(light: Boolean, history: Boolean): TrackRowColors {
    val secondary = Color(PlayerSurfacePolicy.secondaryInk(light).argb)
    return if (history) TrackRowColors(secondary, title = secondary, coverAlpha = HISTORY_COVER_ALPHA)
    else TrackRowColors(secondary)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueueSheet(player: PlayerController, onDismiss: () -> Unit) {
    // состав очереди читаем один раз на открытие позиции, дальше — живое состояние (убрали трек — строка исчезла)
    // Прогресс трека не требует собирать ключи всех вхождений каждые полсекунды.
    val state by remember(player) { player.state.map { it.withoutPosition() }.distinctUntilChanged() }
        .collectAsState(player.state.value.withoutPosition())
    val swipes = listSwipes(ListContext.Queue)
    val origins = state.queueOrigins
    val tagged = origins.manual.isNotEmpty() || origins.automatic.isNotEmpty()
    fun title(label: String, position: Int): String =
        if (tagged) label + " · " + t(origins.labelAt(position)) else label
    val edit = rememberSaveable(
        state.queueLayoutEpoch, state.accountGeneration, state.pos, state.keepPartyHead,
        saver = Saver<QueueSelection, LongArray>(
            save = { if (it.choosing) QueueSelectionDraft.save(state, it.rows) else null },
            restore = { data ->
                QueueSelectionDraft.restore(state, data)?.let { restored ->
                    QueueSelection(state, player).apply { choosing = true; rows = restored }
                }
            },
        ),
    ) { QueueSelection(state, player) }
    val history = state.queue.take(state.pos.coerceAtLeast(0))
    val upcoming = state.upcoming
    val current = state.current
    val realMenu = LocalTrackMenu.current
    val dense = LocalTypeGrid.current.enabled
    val selectionMotion = rememberPlayerMotionAllowed()
    val colors = queueRowColors(Theme.tokens.light, history = false)
    val historyColors = queueRowColors(Theme.tokens.light, history = true)
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = QueueLogic.currentSectionIndex(history.size))
    val historyKeys = QueueLogic.keys(history.map { it.ref }, "h")
    val upcomingKeys = QueueLogic.keys(upcoming.map { it.ref }, "u:${state.queueLayoutEpoch}:${state.pos}:")

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetMaxWidth = 680.dp,
        containerColor = playerSurfaceTint(PlayerSurfaceRole.Queue),
        // Диалог иначе берёт системные значки из темы Android, даже при тёмной очереди Sonar.
        properties = ModalBottomSheetProperties(
            isAppearanceLightStatusBars = Theme.tokens.light,
            isAppearanceLightNavigationBars = Theme.tokens.light,
        ),
    ) {
        QueueRowAppearance {
        Column(Modifier.playerSurface(PlayerSurfaceRole.Queue, RectangleShape).safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = Sp.gutter), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = PlayerContext.label(state.contextLabel, t("Очередь")),
                    style = if (dense) TypeGrid.section else TypeScale.sub.style(),
                    color = Theme.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(vertical = Sp.s2),
                )
                if (!edit.choosing && !state.isRecap && !RoomContext.isRoom(state.context)) QueueShelfEntry(state)
            }
            if (current != null) RemainingQueueTime(player, state)
            if (!state.isRecap && !RoomContext.isRoom(state.context) && current != null) BatchTools(state, player, edit)
            val marker = Theme.accent
            val firstUpcoming = QueueLogic.currentSectionIndex(history.size) + 3
            LazyColumn(
                state = listState,
                modifier = Modifier.fillMaxWidth().then(queueDrag(edit, listState, firstUpcoming, state.pos + 1)),
                contentPadding = PaddingValues(horizontal = if (dense) Sp.s3 else 0.dp),
            ) {
                if (history.isNotEmpty()) {
                    item(key = "header-history") { SectionTitle(title(t("Ранее"), 0)) }
                    itemsIndexed(history, key = { index, _ -> historyKeys[index] }) { index, track ->
                        if (index > 0 && origins.startsGroup(index)) SectionTitle(t(origins.labelAt(index)))
                        if (edit.choosing) SelectableQueueRow(track, index, edit, dense, historyColors, selectionMotion)
                        else TrackRow(track, dense = dense, colors = historyColors,
                            actionSemantics = Modifier.semantics { stateDescription = queuePositionLabel(index, state.queue.size) },
                            onClick = { player.jumpToQueueRow(index, state.queueLayoutEpoch) })
                    }
                }
                if (current != null) {
                    item(key = "header-current") { SectionTitle(title(t("Сейчас играет"), state.pos)) }
                    item(key = "current") {
                        if (edit.choosing) SelectableQueueRow(current, state.pos, edit, dense, colors, selectionMotion, playing = true)
                        else TrackRow(current, onClick = {}, playing = true, dense = dense, colors = colors,
                            actionSemantics = Modifier.semantics { stateDescription = queuePositionLabel(state.pos, state.queue.size) })
                    }
                }
                if (upcoming.isNotEmpty()) {
                    item(key = "header-upcoming") { SectionTitle(title(t("Далее"), state.pos + 1)) }
                    itemsIndexed(upcoming, key = { index, _ -> upcomingKeys[index] }) { index, track ->
                        val position = state.pos + 1 + index
                        if (index > 0 && origins.startsGroup(position)) SectionTitle(t(origins.labelAt(position)))
                        if (edit.choosing) {
                            Box(Modifier.drawWithContent {
                                drawContent()
                                val y = when (edit.target) {
                                    position -> 0f
                                    edit.end -> if (position == edit.end - 1) size.height else return@drawWithContent
                                    else -> return@drawWithContent
                                }
                                drawLine(marker, Offset(0f, y), Offset(size.width, y), 4.dp.toPx())
                            }) {
                                SelectableQueueRow(track, position, edit, dense, colors, selectionMotion)
                            }
                        } else key(state.queueLayoutEpoch, state.pos, state.keepPartyHead && index == 0) {
                            UpcomingRow(
                                track = track,
                                colors = colors,
                                offset = index,
                                pinned = position in origins.pinned,
                                count = upcoming.size,
                                keepNext = state.keepPartyHead,
                                player = player,
                                pos = state.pos,
                                queueLayoutEpoch = state.queueLayoutEpoch,
                                openTrackMenu = realMenu,
                                swipes = swipes,
                                account = state.accountGeneration,
                            )
                        }
                    }
                }
            }
        }
        }
    }
}

@Composable
private fun QueueRowAppearance(content: @Composable () -> Unit) {
    CompositionLocalProvider(
        com.folzy.sonar.ui.components.LocalRowCovers provides com.folzy.sonar.features.settings.queueCovers(),
        content = content,
    )
}

internal fun queuePositionLabel(position: Int, total: Int): String =
    t("Трек {n} из {total}", mapOf("n" to (position + 1).toString(), "total" to total.toString()))

// Вспомогательные заголовки входят в тот же элемент списка. Индексы перехода и свайпа не смещаются.
internal fun QueueOrigins.labelAt(position: Int): String = when (position) {
    in manual -> "Добавлено вручную"
    in automatic -> "Похожее"
    else -> "Из списка"
}

internal fun QueueOrigins.startsGroup(position: Int): Boolean =
    position > 0 && labelAt(position) != labelAt(position - 1)

@Composable
private fun SectionTitle(text: String) {
    val dense = LocalTypeGrid.current.enabled
    Text(
        text = text,
        style = if (dense) TypeScale.body.style(FontWeight.Bold) else TypeScale.small.style(FontWeight.SemiBold),
        color = PlayerMatteSecondary,
        modifier = Modifier.semantics { heading() }
            .padding(horizontal = if (dense) 0.dp else Sp.gutter)
            .padding(top = if (dense) Sp.s2 else Sp.s4, bottom = Sp.s1),
    )
}

/** Строка «Далее»: тап — играть с неё, «⋯» и долгое нажатие — меню очереди, свайп — действие из «Жестов». */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UpcomingRow(
    track: Track,
    colors: TrackRowColors,
    offset: Int,
    pinned: Boolean,
    count: Int,
    keepNext: Boolean,
    player: PlayerController,
    pos: Int,
    queueLayoutEpoch: Long,
    openTrackMenu: TrackMenuOpener?,
    swipes: ListSwipes,
    account: Long,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val target = UpcomingRowTarget(QueueLogic.upcomingPos(pos, offset), queueLayoutEpoch)
    val rowMenu = remember { TrackMenuOpener { _, _ -> menuOpen = true } }
    val actions = queueMenuItems(track, offset, count, keepNext, target, player, openTrackMenu) { menuOpen = false }
    val bindings = swipes.map { action -> queueSwipe(action, offset, count, keepNext) }
    ListSwipeRow(bindings, target, perform = perform@{ action ->
        val live = player.state.value
        if (live.accountGeneration != account || live.pos != pos || live.keepPartyHead != keepNext ||
            live.isRecap || RoomContext.isRoom(live.context) ||
            target.offset(live.pos, live.queueLayoutEpoch, live.queue.size) != offset ||
            live.queue[target.position].ref != track.ref) return@perform false
        val first = pos + if (keepNext) 2 else 1
        val destination = when (action) {
            ListAction.Next -> first
            ListAction.End -> live.queue.size
            ListAction.Delete -> null
            ListAction.Like -> {
                com.folzy.sonar.SonarApp.library.toggleLike(track)
                return@perform true
            }
            ListAction.Off -> return@perform false
        }
        player.editUpcoming(com.folzy.sonar.playback.QueueBatch(target.epoch, account, setOf(target.position), destination))
        true
    }) {
        Box(Modifier.playerSurface(PlayerSurfaceRole.Queue, RectangleShape)) {
            val rank = queuePositionLabel(target.position, pos + 1 + count)
            val label = if (pinned) rank + " · " + t("Закреплённые треки") else rank
            if (pinned) Icon(painterResource(R.drawable.ic_pin_fill), contentDescription = null, tint = Theme.accent,
                modifier = Modifier.align(Alignment.CenterStart).padding(start = Sp.s1).size(16.dp))
            CompositionLocalProvider(LocalTrackMenu provides rowMenu) {
                TrackRow(
                    track,
                    colors = colors,
                    modifier = if (pinned) Modifier.padding(start = 22.dp) else Modifier,
                    dense = LocalTypeGrid.current.enabled,
                    onClick = { player.jumpToQueueRow(target.position, target.epoch) },
                    actionSemantics = Modifier.semantics {
                        stateDescription = label
                        customActions = actions.map { item ->
                            CustomAccessibilityAction(item.label) {
                                val live = player.state.value
                                if (target.offset(live.pos, live.queueLayoutEpoch, live.queue.size) == null) false
                                else { item.onClick(); true }
                            }
                        }
                    },
                )
            }
            PopupMenu(
                expanded = menuOpen,
                onDismiss = { menuOpen = false },
                items = actions,
            )
        }
    }
}

internal fun queueSwipe(action: ListAction, offset: Int, count: Int, keepNext: Boolean): ListAction {
    if (offset !in 0 until count) return ListAction.Off
    val allowed = QueueLogic.actions(offset, count, keepNext)
    return when (action) {
        ListAction.Next -> if (QueueAction.PlayNext in allowed) action else ListAction.Off
        ListAction.End -> if (QueueAction.ToEnd in allowed) action else ListAction.Off
        else -> if (allowed.isNotEmpty()) action else ListAction.Off
    }
}

private fun queueMenuItems(
    track: Track,
    offset: Int,
    count: Int,
    keepNext: Boolean,
    target: UpcomingRowTarget,
    player: PlayerController,
    openTrackMenu: TrackMenuOpener?,
    close: () -> Unit,
): List<MenuItem> {
    val items = QueueLogic.actions(offset, count, keepNext).map { action ->
        when (action) {
            QueueAction.PlayNext -> MenuItem(t("Следующим"), onClick = { close(); player.moveUpcoming(target, toEnd = false) })
            QueueAction.ToEnd -> MenuItem(t("В конец очереди"), onClick = { close(); player.moveUpcoming(target, toEnd = true) })
            QueueAction.Remove -> MenuItem(t("Убрать из очереди"), onClick = { close(); player.removeUpcoming(target) }, destructive = true)
        }
    }
    val more = openTrackMenu?.let { opener ->
        MenuItem(t("Меню трека"), onClick = {
            close()
            opener.openChecked(track, null, valid = {
                val live = player.state.value
                target.offset(live.pos, live.queueLayoutEpoch, live.queue.size) != null &&
                    live.queue.getOrNull(target.position)?.ref == track.ref
            }, origin = null)
        })
    }
    return if (more != null) items + more else items
}


@Composable
private fun RemainingQueueTime(player: PlayerController, state: PlaybackState) {
    val wave by WaveStore.state.collectAsState()
    val room = roomControls(state.context)
    val endless = (wave.active && !state.isRecap) || state.lyricsLoop != null ||
        (!RoomContext.isRoom(state.context) && state.repeat != RepeatMode.Off)
    val label = if (endless) t("Без ограничения по времени") else {
        val blend by player.blend.collectAsState()
        val prefs = rememberBlendPrefs().first
        val sound by player.sound.collectAsState()
        val heard by player.heardRate.collectAsState()
        val rate = room?.room?.rate ?: SoundSheetLogic.shownRate(sound, rateDrag = null, heard = heard)
        val enabled = CrossfadeMath.blendEnabled(prefs.enabled, com.folzy.sonar.SonarApp.blendParty.isActive,
            rememberBlendRemoteOff(), BlendDeepLock.locked(rememberBlendDeepUser()))
        val overlap = CrossfadeMath.overlapSec(prefs.crossfadeSec, enabled || blend.active)
        val first = state.current ?: return
        val second = state.queue.getOrNull(state.pos + 1)
        val plan = blend.current?.takeIf { it.from == first.ref && it.to == second?.ref }?.plan
            ?: blend.next?.takeIf { it.from == first.ref && it.to == second?.ref && enabled }?.plan
        val estimate = remember(state.queue, state.pos, state.durationMs, first, plan, rate, overlap) {
            val entry = plan?.takeIf { it.bars > 0 && it.inAtBar in 0..it.bars }?.let {
                val delay = (it.endAMs - it.outMs) * it.inAtBar / it.bars
                QueueTime.Entry((it.outMs + delay) / 1000, it.inMs / 1000)
            }
            val duration = if (state.durationMs > 0) state.durationMs else first.durationMs.toLong()
            val lengths = listOf(duration / 1000.0) + state.upcoming.map { it.durationMs / 1000.0 }
            QueueTime.estimate(lengths, rate, overlap, entry)
        }
        val position by remember(player) { player.state.map { it.positionMs }.distinctUntilChanged() }
            .collectAsState(player.state.value.positionMs)
        if (estimate == null) t("Длительность очереди неизвестна")
        else t("В очереди ≈ {time}", mapOf("time" to estimate.remaining(position)))
    }
    Text(label, style = TypeScale.meta.style(mono = true), color = Theme.textSecondary,
        modifier = Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s1))
}

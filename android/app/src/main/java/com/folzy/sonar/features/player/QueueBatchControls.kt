package com.folzy.sonar.features.player

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.QueueBatch
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.components.LocalTrackMenu
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.PopupMenu
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.components.TrackRowColors
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

internal class QueueSelection(private val state: PlaybackState, private val player: PlayerController) {
    val start = state.pos + if (state.keepPartyHead) 2 else 1
    val end = state.queue.size
    var choosing by mutableStateOf(false)
    var rows by mutableStateOf(emptySet<Int>())
    var pointer by mutableStateOf<Float?>(null)
    var target by mutableStateOf<Int?>(null)

    fun toggle(position: Int) {
        rows = if (position in rows) rows - position else rows + position
    }

    fun apply(at: Int?, picked: Set<Int> = rows) {
        player.editUpcoming(QueueBatch(state.queueLayoutEpoch, state.accountGeneration, picked, at))
        close()
    }

    fun pin(on: Boolean) {
        val batch = QueueBatch(state.queueLayoutEpoch, state.accountGeneration, rows)
        com.folzy.sonar.playback.PlaybackService.commands.pinUpcoming(batch, on, state.pos)
        close()
    }

    fun close() {
        choosing = false
        rows = emptySet()
        pointer = null
        target = null
    }
}

@Composable
internal fun BatchTools(state: PlaybackState, player: PlayerController, edit: QueueSelection) {
    var menu by remember(edit) { mutableStateOf(false) }
    var confirm by remember(edit) { mutableStateOf(false) }
    val all = edit.rows.size == edit.end - edit.start
    Row(Modifier.fillMaxWidth().padding(horizontal = Sp.s2), verticalAlignment = Alignment.CenterVertically) {
        if (!edit.choosing) {
            if (edit.start < edit.end) DialogButton(t("Выбрать треки"), { edit.choosing = true })
            if (state.canUndoQueue) DialogButton(t("Отменить"), {
                player.undoUpcoming(state.queueLayoutEpoch, state.accountGeneration)
            })
        } else {
            CircleButton(R.drawable.ic_close, t("Выйти из выбора"), edit::close, size = 44.dp)
            Text(t("Выбрано: {tracks}", mapOf("tracks" to tracksCount(edit.rows.size))),
                color = Theme.text, style = TypeScale.sub.style(), maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(horizontal = Sp.s2))
            Box {
                CircleButton(R.drawable.ic_more_h, t("Очередь"), { menu = true }, size = 44.dp)
                PopupMenu(expanded = menu, onDismiss = { menu = false }, items = buildList {
                    add(MenuItem(if (all) t("Снять выбор") else t("Выбрать все"), onClick = {
                        menu = false
                        edit.rows = if (all) emptySet() else (edit.start until edit.end).toSet()
                    }))
                    if (edit.rows.isNotEmpty() && !com.folzy.sonar.SonarApp.blendParty.isActive) {
                        val on = !state.queueOrigins.pinned.containsAll(edit.rows)
                        add(MenuItem(if (on) t("Закрепить перед перемешиванием") else t("Снять закрепление треков"),
                            onClick = { menu = false; edit.pin(on) }))
                    }
                    if (edit.rows.isNotEmpty() && !all) {
                        add(MenuItem(t("Следующими"), onClick = { menu = false; edit.apply(edit.start) }))
                        add(MenuItem(t("В конец очереди"), onClick = { menu = false; edit.apply(edit.end) }))
                        add(MenuItem(t("Убрать из очереди"), onClick = { menu = false; edit.apply(null) }, destructive = true))
                    }
                    add(MenuItem(t("Очистить очередь"), onClick = { menu = false; confirm = true }, destructive = true))
                })
            }
        }
    }
    if (confirm) ConfirmDialog(t("Очистить очередь?"), tracksCount(edit.end - edit.start), t("Очистить очередь"),
        onConfirm = { confirm = false; edit.apply(null, (edit.start until edit.end).toSet()) },
        onDismiss = { confirm = false }, destructive = true)
}

@Composable
internal fun SelectableQueueRow(track: Track, position: Int, edit: QueueSelection, dense: Boolean, colors: TrackRowColors) {
    val picked = position in edit.rows
    val toggle = { edit.toggle(position) }
    Row(Modifier.fillMaxWidth().background(if (picked) Theme.accentSoft else Theme.surface0), verticalAlignment = Alignment.CenterVertically) {
        CircleButton(if (picked) R.drawable.ic_check else R.drawable.ic_circle,
            "${track.title} · ${queuePositionLabel(position, edit.end)}", toggle, size = 44.dp, iconSize = 18.dp)
        CompositionLocalProvider(LocalTrackMenu provides null) {
            TrackRow(track, onClick = toggle, dense = dense, colors = colors, modifier = Modifier.weight(1f),
                actionSemantics = Modifier.semantics { selected = picked })
        }
        if (picked) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_drag), t("Переместить выделенные треки"), tint = Theme.textSecondary, modifier = Modifier.size(22.dp))
        }
    }
}

/** Жест живёт на списке, поэтому выгрузка исходной строки за краем экрана не прерывает перенос. */
@Composable
internal fun queueDrag(edit: QueueSelection, list: LazyListState, firstIndex: Int, firstPosition: Int): Modifier {
    if (!edit.choosing || edit.rows.isEmpty()) return Modifier
    val edge = with(LocalDensity.current) { 56.dp.toPx() }
    val active = edit.pointer != null
    fun boundary(y: Float): Int? {
        val info = list.layoutInfo
        val row = info.visibleItemsInfo.firstOrNull { it.offset + it.size > y } ?: info.visibleItemsInfo.lastOrNull() ?: return null
        val after = if (y >= row.offset + row.size * 0.5f) 1 else 0
        return (row.index - firstIndex + firstPosition + after).coerceIn(edit.start, edit.end)
    }
    LaunchedEffect(edit, active) {
        var last = withFrameNanos { it }
        while (edit.pointer != null) {
            val now = withFrameNanos { it }
            val y = edit.pointer ?: break
            val distance = y - list.layoutInfo.viewportEndOffset
            val rate = when {
                y < edge -> (y - edge) / edge
                distance > -edge -> (distance + edge) / edge
                else -> 0f
            }
            if (rate != 0f) list.scrollBy(rate.coerceIn(-1f, 1f) * edge * 15 * (now - last).coerceAtMost(50000000L) / 1e9f)
            last = now
            edit.target = boundary(y)
        }
    }
    return Modifier.pointerInput(edit, edit.rows) {
        awaitEachGesture {
            val down = awaitFirstDown(false, PointerEventPass.Initial)
            if (down.position.x < size.width - 52.dp.toPx()) return@awaitEachGesture
            val hit = list.layoutInfo.visibleItemsInfo.firstOrNull {
                down.position.y >= it.offset && down.position.y < it.offset + it.size
            } ?: return@awaitEachGesture
            if (hit.index - firstIndex + firstPosition !in edit.rows) return@awaitEachGesture
            down.consume()
            try {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val change = event.changes.singleOrNull { it.id == down.id } ?: break
                    if (change.isConsumed || event.changes.size > 1) break
                    change.consume()
                    if (!change.pressed) {
                        if (edit.pointer != null) boundary(change.position.y)?.let { edit.apply(it) }
                        break
                    }
                    if (edit.pointer != null || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) {
                        edit.pointer = change.position.y
                    }
                }
            } finally {
                edit.pointer = null
                edit.target = null
            }
        }
    }
}

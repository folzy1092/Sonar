package com.folzy.sonar.features.player

import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Toast
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.derivedStateOf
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
import com.folzy.sonar.ui.components.LocalCoverMotion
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

    val canEdit by derivedStateOf { QueueSelectionRules.editable(rows, start, end) }

    fun toggle(position: Int) {
        if (position !in 0 until end) return
        rows = if (position in rows) rows - position else rows + position
    }

    fun apply(at: Int?, picked: Set<Int> = rows) {
        if (!QueueSelectionRules.editable(picked, start, end)) return
        player.editUpcoming(QueueBatch(state.queueLayoutEpoch, state.accountGeneration, picked, at))
        close()
    }

    fun pin(on: Boolean) {
        if (!canEdit) return
        val batch = QueueBatch(state.queueLayoutEpoch, state.accountGeneration, rows)
        com.folzy.sonar.playback.PlaybackService.commands.pinUpcoming(batch, on, state.pos)
        close()
    }

    fun titles(): String? {
        val live = player.state.value
        if (live.accountGeneration != state.accountGeneration ||
            live.accountGeneration != com.folzy.sonar.playback.PlaybackCommands.accountGeneration ||
            live.queueLayoutEpoch != state.queueLayoutEpoch ||
            live.pos != state.pos || live.keepPartyHead != state.keepPartyHead) return null
        return QueueSelectionRules.titles(rows, live.queue.size) { i -> live.queue[i].let { it.artist to it.title } }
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
    val context = LocalContext.current
    val all = edit.rows.size == edit.end
    Row(Modifier.fillMaxWidth().padding(horizontal = Sp.s2), verticalAlignment = Alignment.CenterVertically) {
        if (!edit.choosing) {
            if (edit.end > 0) DialogButton(t("Выбрать треки"), { edit.choosing = true })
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
                        edit.rows = if (all) emptySet() else (0 until edit.end).toSet()
                    }))
                    if (edit.rows.isNotEmpty()) add(MenuItem(t("Скопировать названия"), onClick = {
                        menu = false
                        val labels = edit.titles()
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                        val copied = labels != null && clipboard != null && try {
                            clipboard.setPrimaryClip(ClipData.newPlainText("Sonar", labels))
                            true
                        } catch (_: RuntimeException) { false }
                        if (!copied || android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(context,
                            if (copied) t("Скопировано") else t("Не получилось"), Toast.LENGTH_SHORT).show()
                    }))
                    if (edit.rows.isNotEmpty() && !com.folzy.sonar.SonarApp.blendParty.isActive) {
                        val on = !state.queueOrigins.pinned.containsAll(edit.rows)
                        add(MenuItem(if (on) t("Закрепить перед перемешиванием") else t("Снять закрепление треков"),
                            onClick = { menu = false; edit.pin(on) }, enabled = edit.canEdit))
                    }
                    if (edit.rows.isNotEmpty()) {
                        add(MenuItem(t("Следующими"), onClick = { menu = false; edit.apply(edit.start) }, enabled = edit.canEdit))
                        add(MenuItem(t("В конец очереди"), onClick = { menu = false; edit.apply(edit.end) }, enabled = edit.canEdit))
                        add(MenuItem(t("Убрать из очереди"), onClick = {
                            menu = false
                            if (edit.rows.size == edit.end - edit.start) confirm = true else edit.apply(null)
                        }, destructive = true, enabled = edit.canEdit))
                    }
                    if (edit.start < edit.end && (edit.rows.isEmpty() || edit.canEdit)) add(MenuItem(t("Очистить очередь"), onClick = { menu = false; confirm = true }, destructive = true))
                })
            }
        }
    }
    if (edit.choosing && edit.rows.isNotEmpty() && !edit.canEdit) {
        Text(t("Перемещать, убирать и закреплять можно только треки из «Далее», кроме подготовленного перехода."),
            color = Theme.textSecondary, style = TypeScale.small.style(),
            modifier = Modifier.padding(horizontal = Sp.s2))
    }
    if (confirm) ConfirmDialog(t("Очистить очередь?"), tracksCount(edit.end - edit.start), t("Очистить очередь"),
        onConfirm = { confirm = false; edit.apply(null, (edit.start until edit.end).toSet()) },
        onDismiss = { confirm = false }, destructive = true)
}

@Composable
internal fun SelectableQueueRow(track: Track, position: Int, edit: QueueSelection, dense: Boolean, colors: TrackRowColors, motion: Boolean, playing: Boolean = false) {
    val picked = position in edit.rows
    val toggle = { edit.toggle(position) }
    val target = if (picked) Theme.accentSoft else Theme.surface0
    val tint = if (motion) animateColorAsState(target, tween(140), label = "queue-selection").value else target
    Row(Modifier.fillMaxWidth().background(tint), verticalAlignment = Alignment.CenterVertically) {
        CircleButton(if (picked) R.drawable.ic_check else R.drawable.ic_circle,
            "${track.title} · ${queuePositionLabel(position, edit.end)}", toggle, size = 44.dp, iconSize = 18.dp)
        CompositionLocalProvider(LocalTrackMenu provides null, LocalCoverMotion provides null) {
            TrackRow(track, onClick = toggle, playing = playing, dense = dense, colors = colors, modifier = Modifier.weight(1f),
                actionSemantics = Modifier.semantics { selected = picked })
        }
        if (picked && edit.canEdit) Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_drag), t("Переместить выделенные треки"), tint = Theme.textSecondary, modifier = Modifier.size(22.dp))
        }
    }
}

/** Жест живёт на списке, поэтому выгрузка исходной строки за краем экрана не прерывает перенос. */
@Composable
internal fun queueDrag(edit: QueueSelection, list: LazyListState, firstIndex: Int, firstPosition: Int): Modifier {
    if (!edit.choosing || !edit.canEdit) return Modifier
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

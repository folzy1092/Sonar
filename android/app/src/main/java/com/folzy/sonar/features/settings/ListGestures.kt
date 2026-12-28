package com.folzy.sonar.features.settings

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.core.share.LocalSettings
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.PlaylistOrigin
import com.folzy.sonar.ui.theme.Theme
import kotlin.math.abs

internal val LocalListPlayer = staticCompositionLocalOf<PlayerController?> { null }

internal enum class ListAction(val raw: String, val label: String, val icon: Int) {
    Off("off", "Выключено", R.drawable.ic_finger_tap),
    Next("play_next", "Следующим", R.drawable.ic_list_check),
    End("enqueue", "В конец очереди", R.drawable.ic_queue),
    Like("like", "Нравится", R.drawable.ic_heart),
    Delete("delete", "Удалить", R.drawable.ic_trash);

    fun library(locked: Boolean, removable: Boolean): ListAction = when {
        this == Delete -> if (removable) Delete else Off
        locked -> Off
        else -> this
    }
}

internal enum class ListContext(val prefix: String, val label: String, val fallback: ListAction) {
    Library("gestures.library", "Медиатека", ListAction.Next),
    Queue("gestures.queue", "Очередь", ListAction.Delete);

    fun read(raw: String?) = ListAction.entries.firstOrNull { it.raw == raw } ?: fallback
}

internal data class ListSwipes(val left: ListAction, val right: ListAction) {
    fun map(transform: (ListAction) -> ListAction) = ListSwipes(transform(left), transform(right))
    fun horizontal(dx: Float, dy: Float) = dx.isFinite() && dy.isFinite() && abs(dx) > abs(dy) * 1.2f
    fun direction(dx: Float, dy: Float): ListAction =
        if (!horizontal(dx, dy)) ListAction.Off else if (dx < 0f) left else right
    fun release(dx: Float, dy: Float, threshold: Float): ListAction =
        if (abs(dx) < threshold) ListAction.Off else direction(dx, dy)
}

@Composable
internal fun listSwipes(scope: ListContext): ListSwipes {
    val layer by LocalSettings.values.collectAsState()
    @Composable fun read(key: String): ListAction {
        val base = observe(key) { it.getString(key, null) }
        return scope.read(layer[key] as? String ?: base)
    }
    return ListSwipes(read(scope.prefix + ".left"), read(scope.prefix + ".right"))
}

@Composable internal fun LibrarySwipeOptions() = ListSwipeOptions(ListContext.Library)
@Composable internal fun QueueSwipeOptions() = ListSwipeOptions(ListContext.Queue)

@Composable
private fun ListSwipeOptions(scope: ListContext) {
    val context = LocalContext.current
    val bindings = listSwipes(scope)
    var choosingLeft by remember { mutableStateOf<Boolean?>(null) }
    SettingsSection(t(scope.label)) {
        LinkRow(R.drawable.ic_finger_tap, t("Свайп влево"), t(bindings.left.label), { choosingLeft = true })
        RowDivider()
        LinkRow(R.drawable.ic_finger_tap, t("Свайп вправо"), t(bindings.right.label), { choosingLeft = false })
    }
    choosingLeft?.let { left ->
        val key = scope.prefix + if (left) ".left" else ".right"
        MobileChoiceSheet(if (left) t("Свайп влево") else t("Свайп вправо"),
            ListAction.entries.map { it.raw to t(it.label) }, (if (left) bindings.left else bindings.right).raw,
            { choosingLeft = null }) { raw ->
            LocalSettings.drop(key)
            context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(key, raw).apply()
        }
    }
}

@Composable
internal fun LibrarySwipeRow(
    bindings: ListSwipes,
    track: Track,
    index: Int,
    valid: (() -> Boolean)? = null,
    locked: Boolean = false,
    origin: (() -> PlaylistOrigin?)? = null,
    remove: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    val player = LocalListPlayer.current
    val available = bindings.map { it.library(locked, remove != null) }
    ListSwipeRow(available, track.ref to index, perform = perform@{ action ->
        if (valid?.invoke() == false) return@perform false
        when (action) {
            ListAction.Off -> return@perform false
            ListAction.Delete -> remove?.invoke() ?: return@perform false
            ListAction.Like -> SonarApp.library.toggleLike(track)
            ListAction.Next, ListAction.End -> {
                val live = player?.state?.value ?: return@perform false
                if (live.isRecap || RoomContext.isRoom(live.context) || !track.available ||
                    SonarApp.removedTracks.isMarked(track.ref) ||
                    (OfflineFlag.isOn && !SonarApp.offline.isAvailable(track.ref))) return@perform false
                val next = action == ListAction.Next
                if (origin != null) player.enqueueFromPlaylist(track, next, origin() ?: return@perform false)
                else if (next) player.playNext(track) else player.addToQueue(track)
            }
        }
        true
    }, content = content)
}

/** Запоминаем вхождение при касании. Скролл, долгое нажатие и второй палец не выполняют действие. */
@Composable
internal fun ListSwipeRow(
    bindings: ListSwipes,
    identity: Any,
    perform: (ListAction) -> Boolean,
    content: @Composable () -> Unit,
) {
    if (bindings.left == ListAction.Off && bindings.right == ListAction.Off) {
        content()
        return
    }
    val haptic = LocalHapticFeedback.current
    val current by rememberUpdatedState(perform)
    var shift by remember(identity, bindings) { mutableFloatStateOf(0f) }
    Box(Modifier.fillMaxWidth().clipToBounds().pointerInput(identity, bindings) {
        val threshold = 70.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val send = current
            val owner = SonarApp.account.ownerGeneration.value
            var horizontal = false
            try {
                while (true) {
                    val change = awaitPointerEvent().changes.singleOrNull() ?: break
                    if (change.id != down.id || change.isConsumed) break
                    val delta = change.position - down.position
                    val action = bindings.direction(delta.x, delta.y)
                    if (!horizontal) {
                        if (change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) break
                        if (delta.getDistance() <= viewConfiguration.touchSlop) {
                            if (!change.pressed) break
                            continue
                        }
                        if (!bindings.horizontal(delta.x, delta.y)) break
                        horizontal = true
                    }
                    change.consume()
                    shift = if (action == ListAction.Off) 0f else delta.x.coerceIn(-threshold, threshold)
                    if (!change.pressed) {
                        val released = bindings.release(delta.x, delta.y, threshold)
                        if (released != ListAction.Off && owner == SonarApp.account.ownerGeneration.value && send(released)) {
                            haptic.performHapticFeedback(HapticFeedbackType.SegmentTick)
                        }
                        break
                    }
                }
            } finally {
                shift = 0f
            }
        }
    }) {
        if (shift != 0f) {
            val action = if (shift < 0) bindings.left else bindings.right
            Box(Modifier.matchParentSize().clipToBounds()) {
                Box(Modifier.align(if (shift < 0) Alignment.CenterEnd else Alignment.CenterStart)
                    .fillMaxHeight().width(70.dp).graphicsLayer {
                        translationX = if (shift < 0) size.width + shift else shift - size.width
                    }.background(if (action == ListAction.Delete) Theme.danger else Theme.accent),
                    contentAlignment = Alignment.Center) {
                    Icon(painterResource(action.icon), t(action.label), tint = Theme.background, modifier = Modifier.size(22.dp))
                }
            }
        }
        Box(Modifier.graphicsLayer { translationX = shift }) { content() }
    }
}

package com.folzy.sonar.app.root

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.rooms.RoomLive
import com.folzy.sonar.core.rooms.RoomToast
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.delay

// Тост комнат на корне — порт `RoomLive.sayHook` → `router.say(...)` iPhone (`SonarApp.installRoomHooks`): «{имя} зовёт тебя
// в комнату» с кнопкой «Войти», ошибки комнат. Висит `RoomLive.TOAST_MS`, уходит сам, по кнопке или по тапу на тело. Вид — как плашка
// «Отменить» (`UndoBar`) и «Открыть» / «Ещё копия» (`NoticeBar`) на экранах списков, только с любым числом кнопок.

/** Высота плашки с одной строкой текста; длинный текст растягивает её на две. */
private val BarMinHeight = Ctl.l

private val BarShape = RoundedCornerShape(BarMinHeight / 2)
private const val MAX_TEXT_LINES = 2

/**
 * Показывает последний тост комнат, пока [visible]. Таймер [RoomLive.TOAST_MS] идёт, только пока тост виден: под полным
 * плеером приглашение не гаснет втихую, а показывается и отсчитывает заново, когда плеер закрыт (на iPhone `router.say` рисуется
 * поверх плеера; здесь плеер занимает весь экран и тост закрыл бы его кнопки). Слушает только поток тостов — `SonarApp.rooms` не создаёт.
 */
@Composable
fun RoomToastHost(visible: Boolean, modifier: Modifier = Modifier) {
    val toast by SonarApp.roomToasts.collectAsState()
    val current = toast
    // при уходе тоста значение в потоке уже `null`: рисуем последнее, пока идёт анимация выхода
    val shown = remember { mutableStateOf<RoomToast?>(null) }
    if (current != null) shown.value = current
    LaunchedEffect(current?.id, visible) {
        val id = current?.id ?: return@LaunchedEffect
        if (!visible) return@LaunchedEffect
        delay(RoomLive.TOAST_MS)
        SonarApp.dismissRoomToast(id)
    }
    AnimatedVisibility(
        visible = visible && current != null,
        modifier = modifier,
        enter = fadeIn() + slideInVertically { it / 2 },
        exit = fadeOut() + slideOutVertically { it / 2 },
    ) {
        // как только тост закрыт (в потоке `null`), кнопки на уезжающей плашке уже не нажимаются
        shown.value?.let { RoomToastBar(it, enabled = current?.id == it.id, onDismiss = { SonarApp.dismissRoomToast(it.id) }) }
    }
}

@Composable
private fun RoomToastBar(toast: RoomToast, enabled: Boolean, onDismiss: () -> Unit) {
    // первое нажатие (кнопка или тело) гасит остальные: двойной тап не запускает действие дважды
    var handled by remember(toast.id) { mutableStateOf(false) }
    val active = enabled && !handled
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = BarMinHeight)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .background(Theme.raisedHigh, BarShape)
            .pressable(scale = 1f, enabled = active, role = null) {
                handled = true
                onDismiss()
            }
            .padding(start = Sp.s4, end = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = toast.text,
            style = TypeScale.small.style(),
            color = Theme.text,
            maxLines = MAX_TEXT_LINES,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(vertical = Sp.s2),
        )
        for (action in toast.actions) {
            Box(
                Modifier
                    .height(Ctl.m)
                    .pressable(scale = 0.95f, enabled = active) {
                        handled = true
                        action.run()
                        onDismiss()
                    }
                    .padding(horizontal = Sp.s3),
                contentAlignment = Alignment.Center,
            ) {
                Text(text = action.label, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accent, maxLines = 1)
            }
        }
    }
}

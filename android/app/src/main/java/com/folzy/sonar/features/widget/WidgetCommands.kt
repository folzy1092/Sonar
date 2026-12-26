package com.folzy.sonar.features.widget

import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.updateAll
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.rooms.RoomCommand
import com.folzy.sonar.core.rooms.RoomContext
import com.folzy.sonar.playback.AppLocalSources
import com.folzy.sonar.playback.PlaybackPlan
import com.folzy.sonar.playback.PlaybackState
import com.folzy.sonar.playback.PreviousAction as QueuePrevious
import com.folzy.sonar.playback.QueueMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Кнопки управления на виджете: те же команды плееру, что у приложения и уведомления (`PlaybackCommands`), своей логики нет.
// Колбэк идёт в процессе приложения. Если процесс начался с этого касания (виджет остался от прошлого запуска, сервис не
// поднят), играть нечем: команда не отправляется, а виджет перерисовывается «спящим» — не ждёт сервис вечно.

/** Что нажали на виджете. */
enum class WidgetCommand { Previous, Toggle, Next }

/** Можно ли слать команду: есть что играть. */
internal fun WidgetCommand.applicable(view: WidgetView): Boolean = view.hasControls

internal val widgetActionKey = ActionParameters.Key<String>("playback")

/** Команда относится к нарисованному вхождению. Пауза доступна и после потери сети. */
internal fun WidgetCommand.select(
    state: PlaybackState, ticket: String?, offline: Boolean, isLocal: (String) -> Boolean,
): RoomCommand? {
    val view = WidgetView.from(state)
    if (!applicable(view) || ticket != view.actionKey) return null
    val command = when (this) {
        WidgetCommand.Previous -> RoomCommand.Previous
        WidgetCommand.Toggle -> RoomCommand.Toggle
        WidgetCommand.Next -> RoomCommand.Next
    }
    if (this == WidgetCommand.Toggle && state.isPlaying) return command
    // Навигацию по общей очереди проверяет комната. На телефоне открыт только один её трек.
    if (RoomContext.isRoom(state.context)) return if (offline) null else command
    val target = when (this) {
        WidgetCommand.Previous -> when (val action = PlaybackPlan.previous(state.positionMs, state.pos, state.queue.size, state.repeat)) {
            QueuePrevious.Restart -> state.current
            is QueuePrevious.GoTo -> state.queue.getOrNull(action.pos)
        }
        WidgetCommand.Toggle -> state.current
        WidgetCommand.Next -> QueueMath.nextPos(state.pos, state.queue.size, state.repeat, manual = true)
            ?.let(state.queue::getOrNull)
    } ?: return null
    return command.takeIf { target.available && (!offline || isLocal(target.ref)) }
}

private suspend fun run(context: Context, command: WidgetCommand, parameters: ActionParameters) {
    val ticket = parameters[widgetActionKey]
    val accepted = withContext(Dispatchers.Main.immediate) {
        PlaybackService.commands.widgetCommand { state ->
            command.select(state, ticket, OfflineFlag.isOn, AppLocalSources::isLocal)
        }
    }
    if (!accepted) SonarWidget().updateAll(context)
}

class PreviousAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        run(context, WidgetCommand.Previous, parameters)
}

class ToggleAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        run(context, WidgetCommand.Toggle, parameters)
}

class NextAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        run(context, WidgetCommand.Next, parameters)
}

package com.folzy.sonar.features.widget

import android.content.Context
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.updateAll
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.core.rooms.RoomControl

// Кнопки управления на виджете: те же команды плееру, что у приложения и уведомления (`PlaybackCommands`), своей логики нет.
// Колбэк идёт в процессе приложения. Если процесс начался с этого касания (виджет остался от прошлого запуска, сервис не
// поднят), играть нечем: команда не отправляется, а виджет перерисовывается «спящим» — не ждёт сервис вечно.

/** Что нажали на виджете. */
enum class WidgetCommand { Previous, Toggle, Next }

/** Можно ли слать команду: есть что играть. */
internal fun WidgetCommand.applicable(view: WidgetView): Boolean = view.hasControls

private suspend fun run(context: Context, command: WidgetCommand) {
    val view = WidgetView.from(PlaybackService.state.value)
    if (!command.applicable(view)) {
        SonarWidget().updateAll(context)
        return
    }
    val commands = PlaybackService.commands
    when (command) {
        WidgetCommand.Previous -> commands.previous(RoomControl.Widget)
        WidgetCommand.Toggle -> commands.toggle(RoomControl.Widget)
        WidgetCommand.Next -> commands.next(RoomControl.Widget)
    }
}

class PreviousAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        run(context, WidgetCommand.Previous)
}

class ToggleAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        run(context, WidgetCommand.Toggle)
}

class NextAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) =
        run(context, WidgetCommand.Next)
}

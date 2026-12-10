package com.folzy.sonar.features.widget

import android.content.Context
import androidx.glance.appwidget.updateAll
import com.folzy.sonar.playback.PlaybackService
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Будит виджет «Домой», когда у плеера сменился трек или пауза / игра: живая сессия Glance и так читает состояние сама
 * (`SonarWidget.provideGlance`), а `updateAll` нужен, чтобы запустить сессию, когда её нет. Нет ни одного виджета — ничего не делает. [connect] можно звать сколько угодно раз: подписка одна на процесс.
 */
object WidgetUpdater {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val connected = AtomicBoolean(false)

    fun connect(context: Context) {
        if (!connected.compareAndSet(false, true)) return
        val app = context.applicationContext
        scope.launch {
            PlaybackService.state
                .map(WidgetView::from)
                .distinctUntilChanged()
                .collect {
                    // сбой одного обновления (виджет снят, сессия закрылась) не должен обрывать подписку
                    runCatching { SonarWidget().updateAll(app) }
                }
        }
    }
}

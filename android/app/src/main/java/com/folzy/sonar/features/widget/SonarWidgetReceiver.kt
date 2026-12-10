package com.folzy.sonar.features.widget

import android.content.Context
import android.content.Intent
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver

/** Приёмник виджета «Домой» (`res/xml/sonar_widget_info.xml`). Первый же сигнал системы подключает подписку на плеер. */
class SonarWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = SonarWidget()

    override fun onReceive(context: Context, intent: Intent) {
        WidgetUpdater.connect(context)
        super.onReceive(context, intent)
    }
}

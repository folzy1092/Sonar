package com.folzy.sonar.features.menus

import android.content.Context
import android.media.MediaRouter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.playback.AudioSignal
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

@Composable
internal fun AudioSignalRow(ref: String, quality: String?, signal: AudioSignal?) {
    var expanded by remember(ref) { mutableStateOf(false) }
    SheetMenuRow(
        icon = R.drawable.ic_equalizer, title = t("Качество аудио"), subtitle = quality,
        onClick = { expanded = !expanded },
    )
    if (!expanded) return
    if (signal == null) {
        Text(t("Сведения появятся после начала воспроизведения"), style = TypeScale.sub.style(), color = Theme.textSecondary)
        return
    }
    val output = systemOutput(LocalContext.current)
    val missing = t("Нет данных")
    val name = signal.service?.let { t(ServiceRegistry.info(it).name) }
    val origin = ServiceRegistry.serviceOf(ref)
    val effects = buildList {
        if (signal.eq) add(t("Эквалайзер"))
        if (signal.pitch) add(t("Тональность"))
        if (signal.blend) add("Blend")
    }
    val rows = buildList {
        add(t("Источник звука") to if (signal.local) t("Файл на устройстве") else name ?: missing)
        if (!signal.local && name != null && origin != null && signal.service != origin) {
            add(t("Резервный сервис") to (t(ServiceRegistry.info(origin).name) + " → " + name))
        }
        signal.requestedKbps?.let { add(t("Запрошенное качество") to if (it == 1411) t("Максимальное") else "$it kbps") }
        signal.high?.let { add(t("Запрошенное качество") to if (it) t("Высокое") else t("YouTube::Обычное")) }
        add(t("Формат потока") to listOfNotNull(quality, "HLS".takeIf { signal.hls }).joinToString(" · ").ifEmpty { missing })
        add(t("Контейнер") to (signal.container ?: missing))
        add(t("Частота источника") to (signal.sampleRate?.let { t("{f} Гц", mapOf("f" to it.toString())) } ?: missing))
        add(t("Скорость") to (signal.rate?.let { "$it×" } ?: missing))
        add(t("Обработка звука") to effects.joinToString(" · ").ifEmpty { t("Без эффектов") })
        add(t("Устройство вывода") to output)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = Sp.s3)) {
        for ((label, value) in rows) {
            Text(label, style = TypeScale.small.style(), color = Theme.textSecondary)
            Text(value, style = TypeScale.sub.style(), color = Theme.text, modifier = Modifier.padding(bottom = Sp.s2))
        }
    }
}

private fun systemOutput(context: Context): String {
    val route = context.getSystemService(MediaRouter::class.java)?.getSelectedRoute(MediaRouter.ROUTE_TYPE_LIVE_AUDIO)
    return when (route?.deviceType) {
        MediaRouter.RouteInfo.DEVICE_TYPE_BLUETOOTH -> "Bluetooth"
        MediaRouter.RouteInfo.DEVICE_TYPE_SPEAKER -> t("Динамик")
        else -> t("Системный выход")
    }
}

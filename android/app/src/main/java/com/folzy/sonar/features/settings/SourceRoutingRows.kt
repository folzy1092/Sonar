package com.folzy.sonar.features.settings

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.playback.wave.WaveSources
import com.folzy.sonar.core.providers.FallbackPlan
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

@Composable
internal fun SourceRoutingRows() {
    val app = LocalContext.current.applicationContext as SonarApp
    val prefs = remember(app) { app.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var via by remember(prefs) { mutableStateOf(prefs.getBoolean("audio.sc_via_yandex", false)) }
    var enabled by remember(prefs) { mutableStateOf(prefs.getBoolean(FallbackPlan.ENABLED_KEY, true)) }
    var order by remember(prefs) { mutableStateOf(FallbackPlan.order(prefs.getString(FallbackPlan.ORDER_KEY, null))) }
    SettingsSection(title = null, footer = t("Если тот же трек есть на Яндексе (исполнитель, название и длительность совпадают), играть его оттуда, в качестве выше. Иначе SoundCloud.")) {
        ToggleRow(R.drawable.ic_soundcloud, t("SoundCloud в качестве Яндекса"), null, via, onChange = {
            via = it
            prefs.edit().putBoolean("audio.sc_via_yandex", it).apply()
            app.refreshSourceRouting()
        })
    }
    SettingsSection(t("Резервный сервис"), footer = t("Яндекс Музыка ищется, только если подключена.")) {
        ToggleRow(R.drawable.ic_transfer, t("Резервный сервис"),
            t("Трек недоступен, есть только отрывок или нужна подписка. Sonar найдёт его в другом сервисе (исполнитель, название и длительность совпадают) и скажет, откуда играет."),
            enabled, onChange = {
                enabled = it
                prefs.edit().putBoolean(FallbackPlan.ENABLED_KEY, it).apply()
                app.refreshSourceRouting()
            })
        InfoRow(R.drawable.ic_list_check, t("Порядок резервных сервисов"), null)
        order.forEachIndexed { index, id ->
            val name = t(ServiceRegistry.info(id).name)
            Row(Modifier.fillMaxWidth().padding(horizontal = Sp.s4), verticalAlignment = Alignment.CenterVertically) {
                Text("${index + 1}. $name", Modifier.weight(1f), style = TypeScale.body.style(), color = if (enabled) Theme.text else Theme.textSecondary)
                for (by in listOf(-1, 1)) {
                    val available = enabled && index + by in order.indices
                    IconButton(enabled = available, onClick = {
                        order = FallbackPlan.moved(order, index, by)
                        prefs.edit().putString(FallbackPlan.ORDER_KEY, FallbackPlan.encode(order)).apply()
                        app.refreshSourceRouting()
                    }) {
                        Icon(painterResource(if (by < 0) R.drawable.ic_arrow_up else R.drawable.ic_arrow_down),
                            name + " · " + t(if (by < 0) "Выше" else "Ниже"), Modifier.size(20.dp),
                            tint = if (available) Theme.text else Theme.textTertiary)
                    }
                }
            }
        }
    }
}

@Composable
internal fun AdditionPosition() {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    var end by remember(prefs) { mutableStateOf(prefs.getString("general.add_position", "start") == "end") }
    SettingsSection(t("Добавление")) {
        Segments(listOf(false to t("В начало"), true to t("В конец")), end, {
            end = it
            prefs.edit().putString("general.add_position", if (it) "end" else "start").apply()
        })
    }
}

@Composable
internal fun HomePlatformRow() {
    val context = LocalContext.current
    val current by WaveSources.platform.collectAsState()
    val selected = current?.let { ServiceRegistry.info(it).key } ?: "any"
    SettingsSection(t("Платформа"), footer = t("Откуда главная берёт Sonar Mix и рекомендации")) {
        Segments(listOf("any" to t("Любой сервис"), "soundcloud" to "SoundCloud", "yandex" to t("Яндекс")), selected, {
            context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString(WaveSources.PLATFORM_KEY, it).apply()
            WaveSources.configure(it)
        })
    }
}

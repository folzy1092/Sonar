package com.folzy.sonar.features.settings

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import java.util.UUID

// Экран «Сервисы» (`ServicesView.swift`): SoundCloud, Яндекс Музыка, YouTube Music и Spotify — подключить, отключить, войти заново.
// Шапку и «Назад» рисует навигация. «Качество» и проверка сервисов — позже (A2).
// Ключи лежат только в хранилище секретов этого телефона. Сеть — только через `Http`; окна входа SoundCloud, YouTube и Spotify (WebView)
// в офлайне не открываем, весь экран тогда светлее и недоступен — как на iPhone.

private const val DEVICE_ID_PREFS = "sonar.services"
private const val DEVICE_ID_KEY = "sonar.device_id"
private val ScreenTopGap = Sp.s3

/** Постоянный id этого телефона для входа по коду; хранится в обычных настройках приложения (это не секрет). */
private fun deviceId(context: Context): String {
    val prefs = context.applicationContext.getSharedPreferences(DEVICE_ID_PREFS, Context.MODE_PRIVATE)
    return DeviceId.loadOrCreate(
        read = { prefs.getString(DEVICE_ID_KEY, null) },
        write = { prefs.edit().putString(DEVICE_ID_KEY, it).apply() },
        create = { UUID.randomUUID().toString().lowercase() },
    )
}

/**
 * Контроллер экрана «Сервисы» и его scope живут выше навигации (в корне), а не в самом экране: `NavHost` держит в композиции
 * только верхнюю страницу, и со сменой вкладки или push поверх экрана вход в Яндекс по коду и «Проверяю…» оборвались бы.
 */
@Composable
fun rememberServicesController(): ServicesController {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    return remember {
        ServicesController(
            scope = scope,
            backend = MusicServices(SonarApp.music),
            isOffline = { OfflineFlag.isOn },
            deviceId = { deviceId(context) },
            starterEvent = {
                val store = SonarApp.starterArtists
                val origin = store.session()
                val event: (String, Boolean) -> Unit = { service, connected -> store.changed(origin, service, connected) }
                event
            },
        )
    }
}

@Composable
fun ServicesScreen(controller: ServicesController, contentPadding: PaddingValues, modifier: Modifier = Modifier) {
    val status by SonarApp.music.status.collectAsState()
    val state by controller.state.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    var confirmDisconnect by remember { mutableStateOf<ServiceID?>(null) }

    LaunchedEffect(offline) { if (!offline) controller.refresh() }
    // вход по коду переживает уход с экрана: отменяется кнопкой «Отмена» или заканчивается сам

    val direction = LocalLayoutDirection.current
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Theme.gutter + contentPadding.calculateStartPadding(direction),
            end = Theme.gutter + contentPadding.calculateEndPadding(direction),
            top = ScreenTopGap + contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s5),
    ) {
        // окна входа идут в сеть мимо сторожа — в офлайне сервисы не трогаем
        if (offline) {
            item { HintCard(R.drawable.ic_cloud_off, t("Сервисы подключаются только с сетью.")) }
        }
        item {
            SoundCloudSection(
                card = serviceCard(status.soundCloud, state.soundCloudStale),
                state = state,
                controller = controller,
                locked = offline,
                onDisconnect = { confirmDisconnect = ServiceID.Sc },
                modifier = Modifier.dimmed(offline),
            )
        }
        item {
            YandexSection(
                card = serviceCard(status.yandex),
                state = state,
                controller = controller,
                locked = offline,
                onDisconnect = { confirmDisconnect = ServiceID.Ym },
                modifier = Modifier.dimmed(offline),
            )
        }
        item {
            YouTubeSection(
                card = serviceCard(status.youtube),
                state = state,
                controller = controller,
                locked = offline,
                onDisconnect = { confirmDisconnect = ServiceID.Yt },
                modifier = Modifier.dimmed(offline),
            )
        }
        item {
            SpotifySection(
                card = serviceCard(status.spotify, withPremium = true),
                state = state,
                controller = controller,
                locked = offline,
                onDisconnect = { confirmDisconnect = ServiceID.Sp },
                modifier = Modifier.dimmed(offline),
            )
        }
        state.error?.let { message ->
            item { ErrorLine(message) }
        }
    }

    if (state.soundCloudLoginOpen) {
        SoundCloudLoginDialog(
            ignore = state.staleToken,
            onToken = controller::soundCloudTokenReceived,
            onDismiss = controller::closeSoundCloudLogin,
        )
    }
    if (state.youTubeLoginOpen) {
        YouTubeLoginDialog(onCookie = controller::youTubeCookieReceived, onDismiss = controller::closeYouTubeLogin)
    }
    if (state.spotifyLoginOpen) {
        SpotifyLoginDialog(onSpDc = controller::spotifyKeyReceived, onDismiss = controller::closeSpotifyLogin)
    }
    confirmDisconnect?.let { id ->
        DisconnectDialog(
            serviceName = ServiceRegistry.info(id).name,
            onConfirm = {
                confirmDisconnect = null
                controller.disconnect(id)
            },
            onDismiss = { confirmDisconnect = null },
        )
    }
}

@Composable
private fun ErrorLine(message: String) {
    Row(
        Modifier.padding(horizontal = Sp.s1),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        Icon(painterResource(R.drawable.ic_info), contentDescription = null, tint = Theme.danger, modifier = Modifier.size(18.dp))
        Text(message, style = TypeScale.small.style(), color = Theme.danger)
    }
}

/** «Отключить» с подтверждением: вход на этом телефоне сотрётся, подключить снова можно в любой момент. */
@Composable
internal fun DisconnectDialog(serviceName: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Theme.raised,
        titleContentColor = Theme.text,
        textContentColor = Theme.textSecondary,
        title = { Text(t("Отключить {name}?", mapOf("name" to t(serviceName)))) },
        text = { Text(t("Sonar забудет вход на этом телефоне. Подключить снова можно в любой момент.")) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(t("Отключить"), color = Theme.danger) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(t("Отмена"), color = Theme.accent) }
        },
    )
}

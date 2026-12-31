package com.folzy.sonar.features.settings

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil3.compose.AsyncImage
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.providers.YandexLogin
import com.folzy.sonar.ui.components.CoverLoader
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Карточки SoundCloud, Яндекса, YouTube Music и Spotify на экране «Сервисы» — `ServicesView.swift` (разделы SoundCloud, Яндекс Музыка, YouTube Music) и `SpotifyServiceSection.swift`.

private val AvatarSide = 36.dp
private val CODE_SIZE = 34.sp

@Composable
internal fun SoundCloudSection(
    card: ServiceCard,
    state: ServicesState,
    controller: ServicesController,
    /** Офлайн: всё выключено (как `.disabled(offline.isOn)` на iPhone). */
    locked: Boolean,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val busy = state.anyBusy || locked
    SettingsSection(
        title = t("SoundCloud"),
        modifier = modifier,
        footer = if (card == ServiceCard.SignedOut) {
            t("Без своих ключей поиск и открытые треки работают на публичном client_id с сайта. OAuth-токен нужен для лайков, плейлистов и закрытых треков.")
        } else {
            null
        },
    ) {
        when (card) {
            is ServiceCard.Connected -> {
                ConnectedBlock(card, busy, onDisconnect, onSwitch = { controller.switchAccount(Service.Soundcloud) })
                if (card.stale) {
                    RowDivider()
                    ActionRow(t("Войти заново"), onClick = controller::openSoundCloudLogin, enabled = !busy)
                }
            }
            ServiceCard.SignedOut -> {
                ActionRow(t("Войти в SoundCloud"), onClick = controller::openSoundCloudLogin, enabled = !busy)
                RowDivider()
                ManualSoundCloudFields(state, controller, locked)
            }
        }
    }
}

/** Поля существуют только у отключенной карточки и не попадают в сохраненное состояние. */
@Composable
private fun ManualSoundCloudFields(state: ServicesState, controller: ServicesController, locked: Boolean) {
    var clientId by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var pasteFailed by remember { mutableStateOf(false) }
    val checking = state.busy == Service.Soundcloud
    val editable = !locked && !checking
    val context = LocalContext.current
    fun edited() {
        pasteFailed = false
        controller.clearManualSoundCloudError()
    }
    FieldRow(clientId, { edited(); clientId = it }, placeholder = t("client_id (обязательно)"), enabled = editable)
    RowDivider()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        FieldRow(
            token, { edited(); token = it }, placeholder = t("OAuth-токен (необязательно)"),
            modifier = Modifier.weight(1f), secret = true, enabled = editable,
        )
        TextButton(
            enabled = editable,
            onClick = {
                // Только явный тап; не читаем URI/Intent, не заглядываем в буфер при входе на экран.
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val text = try {
                    clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
                } catch (_: SecurityException) {
                    null
                }
                edited()
                if (text.isNullOrBlank()) pasteFailed = true else token = text.trim()
            },
        ) { Text(t("Вставить токен"), color = if (editable) Theme.accent else Theme.textTertiary) }
    }
    RowDivider()
    ConnectRow(checking, !state.anyBusy && !locked) {
        pasteFailed = false
        controller.connectSoundCloud(clientId, token)
    }
    val message = when {
        pasteFailed -> t("В буфере обмена нет текста для вставки.")
        state.anyBusy && !checking -> t("Дождись завершения другого подключения.")
        else -> state.manualSoundCloudError
    }
    if (message != null) {
        Text(message, style = TypeScale.small.style(), color = Theme.textSecondary,
            modifier = Modifier.padding(horizontal = Sp.s4, vertical = Sp.s2)
                .semantics { liveRegion = LiveRegionMode.Polite })
    }
}

@Composable
internal fun YandexSection(
    card: ServiceCard,
    state: ServicesState,
    controller: ServicesController,
    /** Офлайн: всё выключено (как `.disabled(offline.isOn)` на iPhone). */
    locked: Boolean,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var token by remember { mutableStateOf("") }
    val busy = state.anyBusy || locked
    val step = state.yandex
    val prefs = LocalContext.current.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val censorTracks = mobileFlag("service.yandex.censor_tracks", false)
    SettingsSection(
        title = t("Яндекс Музыка"),
        modifier = modifier,
        footer = if (card == ServiceCard.SignedOut) {
            t("«Войти через Яндекс» покажет код и откроет ya.ru/device. Подтверди вход там, Sonar заберёт токен сам. Или вставь токен y0_… вручную.")
        } else {
            null
        },
    ) {
        when {
            card is ServiceCard.Connected ->
                ConnectedBlock(card, busy, onDisconnect, onSwitch = { controller.switchAccount(Service.Yandex) })
            step is YandexStep.Code -> YandexCodeView(step.code, onCancel = controller::cancelYandexLogin)
            else -> {
                ActionRow(t("Войти через Яндекс"), onClick = controller::startYandexLogin, enabled = !busy)
                RowDivider()
                FieldRow(token, { token = it }, placeholder = t("Токен y0_…"), secret = true, enabled = !busy)
                RowDivider()
                ConnectRow(
                    checking = state.busy == Service.Yandex,
                    enabled = token.isNotEmpty() && !busy,
                    onClick = { controller.connectYandex(token) },
                )
            }
        }
        RowDivider()
        ToggleRow(R.drawable.ic_info, t("Цензурить треки"),
            t("Предпочитать отмеченную чистую версию Яндекса при воспроизведении из сети."), censorTracks,
            onChange = { prefs.edit().putBoolean("service.yandex.censor_tracks", it).apply() }, enabled = !locked)
    }
}

@Composable
internal fun YouTubeSection(
    card: ServiceCard,
    state: ServicesState,
    controller: ServicesController,
    /** Офлайн: всё выключено (как `.disabled(offline.isOn)` на iPhone). */
    locked: Boolean,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // cookie — только в памяти экрана, в сохранённое состояние не попадает; подключилось — поле очищаем
    var cookie by remember { mutableStateOf("") }
    LaunchedEffect(card is ServiceCard.Connected) { if (card is ServiceCard.Connected) cookie = "" }
    val busy = state.anyBusy || locked
    SettingsSection(
        title = t("YouTube Music"),
        modifier = modifier,
        footer = if (card == ServiceCard.SignedOut) {
            t("Без входа работают поиск, исполнители, альбомы и прослушивание. Вход нужен для «Лайков» и твоих плейлистов. Если Google не пустит во встроенный браузер, вставь cookie music.youtube.com вручную.")
        } else {
            null
        },
    ) {
        when (card) {
            is ServiceCard.Connected ->
                ConnectedBlock(card, busy, onDisconnect, onSwitch = { controller.switchAccount(Service.Youtube) })
            ServiceCard.SignedOut -> {
                ActionRow(t("Войти в YouTube Music"), onClick = controller::openYouTubeLogin, enabled = !busy)
                RowDivider()
                FieldRow(cookie, { cookie = it }, placeholder = t("Cookie music.youtube.com"), secret = true, enabled = !busy)
                RowDivider()
                ConnectRow(
                    checking = state.busy == Service.Youtube,
                    enabled = cookie.isNotEmpty() && !busy,
                    onClick = { controller.connectYouTube(cookie) },
                )
            }
        }
    }
}

/**
 * Spotify: вход окном accounts.spotify.com или ключ `sp_dc` руками (порт `SpotifyServiceSection.swift`). Spotify не в `Service`,
 * поэтому «Отключить» и «Другой аккаунт» идут своими действиями контроллера.
 */
@Composable
internal fun SpotifySection(
    card: ServiceCard,
    state: ServicesState,
    controller: ServicesController,
    /** Офлайн: всё выключено (как `.disabled(offline.isOn)` на iPhone). */
    locked: Boolean,
    onDisconnect: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // ключ — только в памяти экрана, в сохранённое состояние не попадает
    var spDc by remember { mutableStateOf("") }
    // подключилось — поле очищаем; не вышло — ключ остаётся, можно поправить
    val connected = card is ServiceCard.Connected
    LaunchedEffect(connected) { if (connected) spDc = "" }
    val busy = state.anyBusy || locked
    SettingsSection(
        title = t("Spotify"),
        modifier = modifier,
        footer = t("Лайки, плейлисты и поиск Spotify работают здесь, но сам трек на телефоне сыграет резервный сервис. На ПК с Premium Spotify играет сам."),
    ) {
        when (card) {
            is ServiceCard.Connected -> {
                ConnectedRow(card, busy, onDisconnect)
                RowDivider()
                ActionRow(t("Другой аккаунт"), onClick = controller::switchSpotifyAccount, enabled = !busy)
            }
            ServiceCard.SignedOut -> {
                // подписка Sonar-у не нужна: звук берётся из других сервисов (на ПК — то же в «Сервисах»)
                Text(
                    t("Premium не нужен: звук берётся из других сервисов"),
                    style = TypeScale.small.style(),
                    color = Theme.textSecondary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Sp.s4, vertical = Sp.s3),
                )
                RowDivider()
                ActionRow(t("Войти в Spotify"), onClick = controller::openSpotifyLogin, enabled = !busy)
                RowDivider()
                FieldRow(spDc, { spDc = it }, placeholder = t("Ключ sp_dc"), secret = true, enabled = !busy)
                RowDivider()
                ConnectRow(
                    checking = state.spotifyBusy,
                    enabled = spDc.isNotEmpty() && !busy,
                    onClick = { controller.connectSpotify(spDc) },
                )
            }
        }
    }
}

@Composable
private fun ConnectRow(checking: Boolean, enabled: Boolean, onClick: () -> Unit) {
    ActionRow(
        title = if (checking) t("Проверяю…") else t("Подключить"),
        onClick = onClick,
        enabled = enabled,
        busy = checking,
    )
}

/** Подключённый сервис: строка с аккаунтом и «Другой аккаунт». */
@Composable
private fun ConnectedBlock(card: ServiceCard.Connected, busy: Boolean, onDisconnect: () -> Unit, onSwitch: () -> Unit) {
    ConnectedRow(card, busy, onDisconnect)
    RowDivider()
    ActionRow(t("Другой аккаунт"), onClick = onSwitch, enabled = !busy)
}

@Composable
private fun ConnectedRow(card: ServiceCard.Connected, busy: Boolean, onDisconnect: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Avatar(card.avatarUrl)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = card.name ?: t("Подключено"),
                style = TypeScale.body.style(FontWeight.Medium),
                color = Theme.text,
                maxLines = 1,
            )
            Text(
                text = when {
                    card.stale -> t("Вход устарел")
                    card.premium -> t("Подключено · Premium")
                    else -> t("Подключено")
                },
                style = TypeScale.small.style(),
                color = if (card.stale) Theme.danger else Theme.success,
            )
        }
        Text(
            text = t("Отключить"),
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = if (busy) Theme.textTertiary else Theme.danger,
            modifier = Modifier
                .clip(CircleShape)
                .clickable(enabled = !busy, onClick = onDisconnect)
                .padding(horizontal = Sp.s2, vertical = Sp.s3),
        )
    }
}

/** Аватар аккаунта: картинка, пока не загрузилась или её нет — значок человека. Картинки идут общим клиентом (сторож офлайна). */
@Composable
private fun Avatar(url: String?) {
    val loader = CoverLoader.get(LocalContext.current)
    Box(
        Modifier
            .size(AvatarSide)
            .clip(CircleShape)
            .background(Theme.raised),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(R.drawable.ic_user), contentDescription = null, tint = Theme.placeholderInk, modifier = Modifier.size(20.dp))
        if (url != null) {
            AsyncImage(model = url, contentDescription = null, imageLoader = loader, modifier = Modifier.size(AvatarSide))
        }
    }
}

/** Вход в Яндекс по коду: код крупно, «Скопировать», «Открыть», «Жду подтверждения…», «Отмена». */
@Composable
private fun YandexCodeView(code: YandexLogin.DeviceCode, onCancel: () -> Unit) {
    val context = LocalContext.current
    Column(
        Modifier
            .fillMaxWidth()
            .padding(Sp.s4),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Text(t("Введи код на ya.ru/device"), style = TypeScale.small.style(), color = Theme.textSecondary)
        SelectionContainer {
            Text(
                text = code.userCode,
                style = TypeScale.display.style(FontWeight.ExtraBold).copy(fontFamily = FontFamily.Monospace, fontSize = CODE_SIZE),
                color = Theme.text,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
            PillButton(t("Скопировать"), R.drawable.ic_copy) { copyCode(context, code.userCode) }
            PillButton(t("Открыть"), R.drawable.ic_external_link) { openInBrowser(context, YandexCodeLink.openUrl(code.url)) }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        ) {
            CircularProgressIndicator(color = Theme.textSecondary, strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
            Text(t("Жду подтверждения…"), style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.weight(1f))
            Text(
                text = t("Отмена"),
                style = TypeScale.small.style(FontWeight.SemiBold),
                color = Theme.danger,
                modifier = Modifier
                    .clip(CircleShape)
                    .clickable(onClick = onCancel)
                    .padding(horizontal = Sp.s2, vertical = Sp.s3),
            )
        }
    }
}

@Composable
private fun PillButton(title: String, @DrawableRes icon: Int, onClick: () -> Unit) {
    Row(
        Modifier
            .clip(CircleShape)
            .background(Theme.raised)
            .clickable(onClick = onClick)
            .heightIn(min = 40.dp)
            .padding(horizontal = Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = Theme.text, modifier = Modifier.size(18.dp))
        Text(title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text)
    }
}

private fun copyCode(context: Context, code: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("", code))
}

private fun openInBrowser(context: Context, url: String) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        // браузера нет — код остаётся на экране, адрес можно ввести руками
    }
}

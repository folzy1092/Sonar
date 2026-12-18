package com.folzy.sonar.features.onboarding

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceInfo
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.onboarding.OnboardingStore
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.features.account.AuthPrimaryButton
import com.folzy.sonar.features.account.AuthSecondaryButton
import com.folzy.sonar.features.library.ServiceBadge
import com.folzy.sonar.features.settings.DisconnectDialog
import com.folzy.sonar.features.settings.ServicesController
import com.folzy.sonar.features.settings.ServicesState
import com.folzy.sonar.features.settings.SoundCloudLoginDialog
import com.folzy.sonar.features.settings.SoundCloudSection
import com.folzy.sonar.features.settings.SpotifyLoginDialog
import com.folzy.sonar.features.settings.SpotifySection
import com.folzy.sonar.features.settings.YandexSection
import com.folzy.sonar.features.settings.YouTubeLoginDialog
import com.folzy.sonar.features.settings.YouTubeSection
import com.folzy.sonar.features.settings.rememberServicesController
import com.folzy.sonar.features.settings.serviceCard
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Шаг 2 первого запуска (docs/ONBOARDING.md §2) — порт `OnboardingServiceStep.swift`: первый сервис. Карточки по реестру (сервис
// без входа на Android в списке нет — SoundCloud, Яндекс Музыка, YouTube Music и Spotify); тап открывает те же окна входа, что в «Сервисах»
// (`SoundCloudSection`, `YandexSection`, `YouTubeSection`, `SpotifySection`, окна SoundCloud, YouTube и Spotify, вход Яндекса по коду) — логику входа здесь не повторяем. Пока ни один
// не подключён, «Дальше» нет. Подключили (или вход приехал с другого устройства) — карточки сворачиваются в строку «Подключено:
// …», рядом «Дальше» и «Подключить ещё». «Позже» — только старому аккаунту. «Слушать офлайн без входа» — у всех.

private val CardBadge = Ctl.m
private val CardPadding = Sp.s4
private val CardTextGap = Sp.s1

@Composable
fun OnboardingServiceStep(store: OnboardingStore, modifier: Modifier = Modifier) {
    val state by store.state.collectAsState()
    val controller = rememberServicesController()
    var sheet by remember { mutableStateOf<ServiceID?>(null) }
    // человек сам подключил сервис на этом шаге (иначе вход пришёл с сервера: «Уже подключено»)
    var touched by remember { mutableStateOf(false) }
    // «Подключить ещё»: карточки снова на экране и больше не сворачиваются
    var more by remember { mutableStateOf(false) }
    val connected = OnboardingFlowLogic.connectedInOrder(state.connectedServices)
    val view = OnboardingFlowLogic.serviceView(state.canContinue, more, state.createdHere)

    // число подключённых выросло, пока открыто окно входа, — подключил сам; стор перечитывает сервисы по смене статуса
    var previous by remember { mutableIntStateOf(connected.size) }
    LaunchedEffect(connected.size) {
        if (connected.size > previous && sheet?.let { it in connected } == true) { touched = true; sheet = null }
        previous = connected.size
    }

    Column(modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier
                    .widthIn(max = ContentMaxWidth)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = Sp.s5)
                    .padding(top = StepTop, bottom = Sp.s4),
                verticalArrangement = Arrangement.spacedBy(Sp.s5),
            ) {
                Header(view.summary)
                if (view.summary) {
                    val names = connected.joinToString(", ") { t(ServiceRegistry.info(it).name) }
                    SummaryCard(t(OnboardingFlowLogic.summaryKey(touched), mapOf("names" to names)))
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                        OnboardingFlowLogic.cards().forEach { info ->
                            ServiceCardRow(info, isConnected = info.id in connected, onClick = { sheet = info.id })
                        }
                    }
                }
            }
        }
        Footer(store, view, onMore = { more = true })
    }

    sheet?.let { ConnectSheet(it, controller, onDismiss = { sheet = null }) }
}

@Composable
private fun Header(summary: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
        Text(t(OnboardingFlowLogic.serviceTitle(summary)), style = TypeScale.display.style(), color = Theme.text)
        Text(t("Нужен хотя бы один. Остальные можно добавить позже в настройках."), style = TypeScale.body.style(), color = Theme.textSecondary)
    }
}

@Composable
private fun ServiceCardRow(info: ServiceInfo, isConnected: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Theme.cardRadius)
    Row(
        Modifier
            .fillMaxWidth()
            .pressable(onClick = onClick)
            .background(Theme.card, shape)
            .border(Line.hair, Theme.line, shape)
            .padding(CardPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(CardPadding),
    ) {
        ServiceBadge(info.id, CardBadge)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(CardTextGap)) {
            Text(t(info.name), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1)
            if (isConnected) Text(t("Подключено"), style = TypeScale.meta.style(), color = Theme.success)
        }
        Icon(
            painterResource(if (isConnected) R.drawable.ic_check else R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = if (isConnected) Theme.success else Theme.textTertiary,
            modifier = Modifier.size(IconSize.m),
        )
    }
}

@Composable
private fun SummaryCard(text: String) {
    val shape = RoundedCornerShape(Theme.cardRadius)
    Row(
        Modifier
            .fillMaxWidth()
            .background(Theme.card, shape)
            .border(Line.hair, Theme.line, shape)
            .padding(Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = Theme.success, modifier = Modifier.size(IconSize.m))
        Text(text, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, modifier = Modifier.weight(1f))
    }
}

/** Кнопки внизу, под большим пальцем: «Дальше» (и «Подключить ещё» на свёрнутом виде), «Позже», офлайн. */
@Composable
private fun Footer(store: OnboardingStore, view: ServiceStepView, onMore: () -> Unit) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        Column(
            Modifier
                .widthIn(max = ContentMaxWidth)
                .fillMaxWidth()
                .padding(horizontal = Sp.s5)
                .padding(top = Sp.s2, bottom = Sp.s4),
            verticalArrangement = Arrangement.spacedBy(Sp.s3),
        ) {
            if (stateMarkerPending()) OnboardingTextLink(t("Пропустить всё"), onClick = {
                SonarApp.starterArtists.skipAll()
                store.finish()
            })
            if (view.showNext) AuthPrimaryButton(t("Дальше"), onClick = store::finishService)
            if (view.showConnectMore) AuthSecondaryButton(t("Подключить ещё"), onClick = onMore)
            if (view.showHint) {
                Text(
                    t("Кнопка «Дальше» появится, когда подключишь первый сервис."),
                    style = TypeScale.small.style(),
                    color = Theme.textTertiary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                if (view.showLater) OnboardingTextLink(t("Позже"), onClick = store::postpone, modifier = Modifier.weight(1f))
                OnboardingTextLink(t("Слушать офлайн без входа"), onClick = ::listenOffline, modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable private fun stateMarkerPending(): Boolean {
    val gate by SonarApp.starterArtists.state.collectAsState()
    return gate?.uid == SonarApp.account.user?.id && gate?.decision?.status == "pending"
}

/** Окно входа сервиса: те же карточки и окна, что на экране «Сервисы». */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ConnectSheet(id: ServiceID, controller: ServicesController, onDismiss: () -> Unit) {
    val status by SonarApp.music.status.collectAsState()
    val state by controller.state.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    var confirmDisconnect by remember { mutableStateOf(false) }
    LaunchedEffect(offline) { if (!offline) controller.refresh() }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Theme.background,
    ) {
        Column(
            Modifier
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Sp.gutter)
                .padding(bottom = Sp.s5),
            verticalArrangement = Arrangement.spacedBy(Sp.s3),
        ) {
            ConnectBody(id, status, state, controller, locked = offline, onDisconnect = { confirmDisconnect = true })
        }
    }
    ConnectDialogs(id, state, controller, confirmDisconnect, onConfirmClosed = { confirmDisconnect = false })
}

/** Содержимое окна входа: секция сервиса и ошибка под ней. */
@Composable
private fun ColumnScope.ConnectBody(
    id: ServiceID,
    status: MusicCore.Status,
    state: ServicesState,
    controller: ServicesController,
    locked: Boolean,
    onDisconnect: () -> Unit,
) {
    when (id) {
        ServiceID.Sc -> SoundCloudSection(
            card = serviceCard(status.soundCloud, state.soundCloudStale),
            state = state,
            controller = controller,
            locked = locked,
            onDisconnect = onDisconnect,
        )
        ServiceID.Ym -> YandexSection(
            card = serviceCard(status.yandex),
            state = state,
            controller = controller,
            locked = locked,
            onDisconnect = onDisconnect,
        )
        ServiceID.Yt -> YouTubeSection(
            card = serviceCard(status.youtube),
            state = state,
            controller = controller,
            locked = locked,
            onDisconnect = onDisconnect,
        )
        ServiceID.Sp -> SpotifySection(
            card = serviceCard(status.spotify, withPremium = true),
            state = state,
            controller = controller,
            locked = locked,
            onDisconnect = onDisconnect,
        )
        // карточек без входа в списке нет (`OnboardingFlowLogic.cards`)
        ServiceID.Vk, ServiceID.Local -> Unit
    }
    state.error?.let { Text(it, style = TypeScale.small.style(), color = Theme.danger) }
}

/** Окна поверх листа: вход в SoundCloud, YouTube Music и Spotify, подтверждение «Отключить». */
@Composable
private fun ConnectDialogs(
    id: ServiceID,
    state: ServicesState,
    controller: ServicesController,
    confirmDisconnect: Boolean,
    onConfirmClosed: () -> Unit,
) {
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
    if (confirmDisconnect) {
        DisconnectDialog(
            serviceName = ServiceRegistry.info(id).name,
            onConfirm = {
                onConfirmClosed()
                controller.disconnect(id)
            },
            onDismiss = onConfirmClosed,
        )
    }
}

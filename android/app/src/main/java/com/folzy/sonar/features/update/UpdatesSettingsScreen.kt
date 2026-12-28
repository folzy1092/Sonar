package com.folzy.sonar.features.update

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.update.UpdateChannels
import com.folzy.sonar.core.update.UpdateCounts
import com.folzy.sonar.core.update.UpdateStatus
import com.folzy.sonar.features.settings.LinkRow
import com.folzy.sonar.features.settings.SettingsSection
import com.folzy.sonar.features.settings.ToggleRow
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Line
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.launch

// Профиль → «Обновления» (`UpdatesSettingsView.swift` iPhone, вкладка «Обновления» на ПК): версия и статус, «Проверять
// автоматически», канал (только тем, кому сервер открыл больше одного — `build_channels`), «Что нового» по последним
// выпускам канала; под каналом — откуда берутся его сборки. Сертификата и архива IPA на Android нет: ставится APK через системный установщик.

// 52 — плитка под значок: токена такого размера нет (Ctl.l = 48, разница 4dp)
private val IconBadge = 52.dp
// Радиусы и размеры — не отступы, `Sp` не подставлять: значок 14 как на iPhone, плитка канала 16 (на iPhone плиток нет).
private val IconBadgeRadius = 14.dp
private val TileRadius = 16.dp
private val TileIcon = 22.dp
private val TileSelectedBorder = 1.5.dp

/** Ссылка из настроек на экран «Обновления»: справа — установленная версия, а если есть новее — «Доступно». */
@Composable
internal fun UpdatesLinkRow(onClick: () -> Unit) {
    val status by SonarApp.updates.status.collectAsState()
    val hasUpdate = status is UpdateStatus.Available
    LinkRow(
        icon = R.drawable.ic_download,
        title = t("Обновления"),
        value = if (hasUpdate) t("Доступно") else installedLabel(),
        onClick = onClick,
    )
}

@Composable
fun UpdatesSettingsScreen(onOpenUpdate: () -> Unit, contentPadding: PaddingValues, modifier: Modifier = Modifier, section: Int = 0) {
    val checker = SonarApp.updates
    val prefs = SonarApp.updatePrefs
    val status by checker.status.collectAsState()
    val stage by SonarApp.installer.stage.collectAsState()
    val archive by checker.archive.collectAsState()
    val accountState by SonarApp.account.state.collectAsState()
    val cachedChannels by SonarApp.buildChannels.channels.collectAsState()
    // последний известный список (`/me`): «Только мне» не пропадает, пока сервер лежит
    val allowed = cachedChannels ?: (accountState as? AccountState.SignedIn)?.user?.buildChannels
    var autoCheck by remember { mutableStateOf(prefs.autoCheck) }
    var channelSetting by remember { mutableStateOf(prefs.channel) }
    val scope = rememberCoroutineScope()
    val release = (status as? UpdateStatus.Available)?.release
    val installerRow = UpdateUiLogic.stageRow(stage)

    val reviewed = channelSetting == UpdateChannels.REVIEWED
    val offline by com.folzy.sonar.core.net.OfflineFlag.state.collectAsState()
    var eligibility by remember(accountState, offline) { mutableStateOf<Boolean?>(null) }
    var checking by remember(accountState, offline) { mutableStateOf(!offline) }
    LaunchedEffect(accountState, offline) {
        if (!offline) eligibility = checker.reviewedCapability()
        checking = false
    }
    val offeredReviewed = eligibility == true
    fun select(setting: String) {
        if (setting == channelSetting) return
        prefs.setChannel(setting)
        channelSetting = setting
        checker.invalidateSource()
    }
    val effectiveChannel = if (reviewed) UpdateChannels.REVIEWED else UpdateChannels.channel(channelSetting, allowed)
    var openedChannel by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(effectiveChannel, channelSetting) {
        if (openedChannel != null || checker.status.value == null) checker.check()
        openedChannel = effectiveChannel
        checker.loadArchive()
    }
    LazyColumn(
        state = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = when (section) {
            3 -> 3 + (if (UpdateChannels.showsPicker(allowed)) 1 else 0)
            4 -> 3 + (if (UpdateChannels.showsPicker(allowed)) 1 else 0) + (if (offeredReviewed || reviewed) 1 else 0)
            else -> section
        }),
        modifier = modifier.fillMaxSize(),
        contentPadding = updateListPadding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(Sp.s5),
    ) {
        item { AppHeader() }
        item {
            when {
                installerRow != null || release != null -> AvailableCard(
                    title = installerRow?.title ?: t("Доступно обновление"),
                    subtitle = installerRow?.detail?.takeIf { it.isNotEmpty() }
                        ?: release?.let { if (it.manifest.hasRangeNotes) it.label else "${it.label} · ${UpdateCounts.of(it).text()}" }.orEmpty(),
                    onClick = onOpenUpdate,
                )
                else -> StatusBlock()
            }
        }
        item {
            SettingsSection(title = t("Автообновление")) {
                ToggleRow(
                    icon = R.drawable.ic_refresh,
                    title = t("Проверять автоматически"),
                    subtitle = t("При запуске и раз в 6 часов"),
                    checked = autoCheck,
                    onChange = {
                        autoCheck = it
                        prefs.setAutoCheck(it)
                    },
                )
            }
        }
        if (UpdateChannels.showsPicker(allowed)) {
            item {
                ChannelPicker(
                    allowed = allowed,
                    current = effectiveChannel,
                    onSelect = { channel -> select(UpdateChannels.setting(channel)) },
                )
            }
        }
        if (offeredReviewed || reviewed || section == 3) item {
            SettingsSection(title = t("Бета для подписчиков")) {
                if (!offeredReviewed && !reviewed) {
                    val reason = when {
                        offline -> "Недоступно в офлайне"
                        checking -> "Загрузка…"
                        eligibility == false -> "Бета недоступна для этого аккаунта"
                        else -> "Не удалось проверить доступ к бете. Попробуй позже."
                    }
                    com.folzy.sonar.features.settings.InfoRow(R.drawable.ic_sparkles,
                        t("Получать проверенные бета-версии"), t(reason))
                } else ToggleRow(icon = R.drawable.ic_sparkles, title = t("Получать проверенные бета-версии"),
                    subtitle = t("Только на этом устройстве. Именные тестовые сборки сюда не попадают."),
                    checked = reviewed, onChange = { on -> select(if (on) UpdateChannels.REVIEWED else "stable") })
            }
        }
        item { Text(t("Что нового"), style = TypeScale.small.style(FontWeight.Medium), color = Theme.textSecondary, modifier = Modifier.padding(start = Sp.s1)) }
        val currentArchive = archive.takeIf { it.channel == effectiveChannel }
        val entries = currentArchive?.entries
        val problem = currentArchive?.problem
        if (problem != null) item {
            LinkRow(icon = R.drawable.ic_refresh, title = t(problem), value = t("Повторить"), onClick = {
                scope.launch { checker.loadArchive() }
            })
        }
        when {
            entries == null -> if (problem == null) item { Loading() } else Unit
            entries.isEmpty() && problem == null -> item {
                Text(t("Пока пусто: сборки появятся здесь, когда их объявят."), style = TypeScale.body.style(), color = Theme.textSecondary)
            }
            else -> items(entries, key = { it.build }) { entry -> ReleaseCard(entry, installed = entry.build == checker.installedBuild) }
        }
    }
}

/** Значок, «Sonar 0.1.0 (12)» и платформа. */
@Composable
private fun AppHeader() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Box(Modifier.size(IconBadge).background(Theme.accent, RoundedCornerShape(IconBadgeRadius)), contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_wave), contentDescription = null, tint = Theme.accentInk, modifier = Modifier.size(28.dp)) // 28: между IconSize.l (24) и Ctl.s (32), токена нет
        }
        Column(verticalArrangement = Arrangement.spacedBy(3.dp)) { // 3 — как на iPhone
            Text("Sonar ${installedLabel()}", style = TypeScale.sub.style(FontWeight.Bold, mono = true), color = Theme.text)
            Text(t("для Android"), style = TypeScale.meta.style(), color = Theme.textSecondary)
        }
    }
}

/** Плашка «Доступно обновление» (или идущей установки) → экран «Обновление». */
@Composable
private fun AvailableCard(title: String, subtitle: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(Theme.cardRadius)
    Row(
        Modifier
            .fillMaxWidth()
            .pressable(scale = 0.99f, onClick = onClick)
            .background(Theme.accent.copy(alpha = 0.14f), shape)
            .border(BorderStroke(Line.hair, Theme.accent.copy(alpha = 0.5f)), shape)
            .padding(Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
            if (subtitle.isNotEmpty()) Text(subtitle, style = TypeScale.meta.style(), color = Theme.textSecondary)
        }
        Icon(painterResource(R.drawable.ic_chevron_right), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(IconSize.l))
    }
}

/** Плитки канала: «Для всех», «Бета», «Только мне»; выбранной считается понижённая до прав. */
@Composable
private fun ChannelPicker(allowed: List<String>?, current: String, onSelect: (String) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(t("Канал"), style = TypeScale.small.style(FontWeight.Medium), color = Theme.textSecondary, modifier = Modifier.padding(start = Sp.s1))
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            UpdateUiLogic.channelTiles(allowed).forEach { channel ->
                ChannelTile(channel, selected = channel == current, onClick = { onSelect(channel) }, modifier = Modifier.weight(1f))
            }
        }
        if (current != UpdateChannels.REVIEWED) Text(UpdateUiLogic.sourceLine(current), style = TypeScale.meta.style(), color = Theme.textSecondary, modifier = Modifier.padding(start = Sp.s1))
    }
}

@Composable
private fun ChannelTile(channel: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val look = UpdateUiLogic.channelLook(channel)
    val icon = when (channel) {
        "dev" -> R.drawable.ic_bolt
        "beta" -> R.drawable.ic_sparkles
        else -> R.drawable.ic_shield
    }
    val shape = RoundedCornerShape(TileRadius)
    val border = if (selected) Theme.accent else Theme.line
    Column(
        modifier
            .pressable(scale = 0.97f, onClick = onClick)
            .background(if (selected) Theme.accent.copy(alpha = 0.14f) else Theme.card, shape)
            .border(BorderStroke(if (selected) TileSelectedBorder else Line.hair, border), shape)
            .padding(Sp.s3),
        verticalArrangement = Arrangement.spacedBy(Sp.s1),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = if (selected) Theme.accent else Theme.textSecondary, modifier = Modifier.size(TileIcon))
        Text(look.title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text)
        Text(look.subtitle, style = TypeScale.meta.style(), color = Theme.textSecondary)
    }
}

@Composable
private fun Loading() {
    Box(Modifier.fillMaxWidth().padding(top = Sp.s5), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(color = Theme.textSecondary, strokeWidth = Line.strong, modifier = Modifier.size(IconSize.l))
    }
}

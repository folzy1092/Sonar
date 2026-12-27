package com.folzy.sonar.features.settings

import com.folzy.sonar.core.share.LocalSettings

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import com.folzy.sonar.Action
import com.folzy.sonar.Actions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.features.update.UpdatesLinkRow
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.home.ReleaseNotifier
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.library.LibraryDensitySheet
import com.folzy.sonar.features.library.label
import com.folzy.sonar.features.player.EqualizerLogic
import com.folzy.sonar.features.player.EqualizerSheet
import com.folzy.sonar.features.player.EqualizerUserPresets
import com.folzy.sonar.features.player.SleepButtonSetting
import com.folzy.sonar.features.player.WaveformSetting
import com.folzy.sonar.features.player.PlayerMaterial
import com.folzy.sonar.features.player.PlayerSurfacePreferences
import com.folzy.sonar.features.player.PlayerSurfaceSpec
import com.folzy.sonar.features.player.blend.BlendSliderRow
import com.folzy.sonar.features.player.blend.TransitionSection
import com.folzy.sonar.playback.RestoreMode
import com.folzy.sonar.playback.SharedPrefsSoundStore
import com.folzy.sonar.playback.SoundPrefs
import com.folzy.sonar.ui.theme.LocalLibraryDensity
import com.folzy.sonar.ui.theme.LocalTypeGrid
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Корень вкладки «Профиль» → настройки (iOS — `ProfileView.swift`: шапка, поиск по настройкам, разделы). Пока здесь аккаунт
// (вход / выход, безопасность, устройства) и «Статистика» (раздел «Аккаунт» iPhone), «Сервисы», «Звук» (строка
// «Эквалайзер» со сводкой, как в «Аудио» iPhone — `AudioSettingsView.swift`), «Вкус» (раздел «Плеер» iPhone) и
// «Отправить журнал», «Сеть» (офлайн-режим) и «Хранилище» (скачанное); остальные разделы появятся по этапам вместе
// со своими экранами — пустых пунктов нет.

@Composable
fun SettingsScreen(
    onOpenServices: () -> Unit,
    onOpenStats: () -> Unit,
    onOpenTaste: () -> Unit,
    onOpenPrivacy: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenUpdates: () -> Unit,
    contentPadding: PaddingValues,
    onOpenSubscription: (() -> Unit)? = null,
    onOpenAppIcon: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val status by SonarApp.music.status.collectAsState()
    val account = SonarApp.account
    val accountState by account.state.collectAsState()
    var showSignIn by remember { mutableStateOf(false) }
    var showCommunityEq by remember { mutableStateOf(false) }
    val direction = LocalLayoutDirection.current
    Box(modifier.fillMaxSize()) {
    ProfileBackdrop(Modifier.align(Alignment.TopStart))
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Theme.gutter + contentPadding.calculateStartPadding(direction),
            end = Theme.gutter + contentPadding.calculateEndPadding(direction),
            top = Sp.s2 + contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s5),
    ) {
        item {
            Text(
                text = t("Настройки"),
                style = TypeScale.display.style(),
                color = Theme.text,
                modifier = Modifier.padding(start = Sp.s1, top = Sp.s2),
            )
        }
        item { AccountCard(account, accountState, onSignIn = { showSignIn = true }, tint = profileTint()) }
        item {
            SettingsSection(title = t("Аккаунт")) {
                LinkRow(icon = R.drawable.ic_stats, title = t("Статистика"), value = null, onClick = onOpenStats)
                RowDivider()
                LinkRow(icon = R.drawable.ic_shield, title = t("Приватность"), value = null, onClick = onOpenPrivacy)
                if (onOpenSubscription != null) {
                    RowDivider()
                    LinkRow(icon = R.drawable.ic_wave_line, title = t("Подписка"), value = SonarDeep.NAME, onClick = onOpenSubscription)
                }
            }
        }
        item {
            SettingsCard {
                LinkRow(
                    icon = R.drawable.ic_layers,
                    title = t("Сервисы"),
                    value = servicesSummary(status),
                    onClick = onOpenServices,
                )
            }
        }
        item { SettingsProfileSection() }
        item { SoundSection() }
        item {
            SettingsSection(title = t("Сообщество")) {
                LinkRow(
                    icon = R.drawable.ic_sliders,
                    title = t("Эквалайзер"),
                    value = null,
                    onClick = { showCommunityEq = true },
                )
            }
        }
        item { TransitionSection() }
        item {
            SettingsSection(title = t("Вид")) {
                val look = LocalTypeGrid.current
                ToggleRow(
                    icon = R.drawable.ic_grid,
                    title = t("Крупный шрифт и плотная сетка"),
                    subtitle = null,
                    checked = look.enabled,
                    onChange = look::select,
                )
                RowDivider()
                var choosingDensity by remember { mutableStateOf(false) }
                InfoRow(
                    icon = R.drawable.ic_list_expand,
                    title = t("Плотность списка"),
                    subtitle = LocalLibraryDensity.current.choice.label(),
                    modifier = Modifier.clickable { choosingDensity = true },
                )
                if (choosingDensity) LibraryDensitySheet { choosingDensity = false }
                if (onOpenAppIcon != null) {
                    RowDivider()
                    LinkRow(icon = R.drawable.ic_palette, title = t("Значок приложения"), value = null, onClick = onOpenAppIcon)
                }
            }
        }
        item {
            SettingsSection(title = t("Плеер")) {
                LinkRow(icon = R.drawable.ic_dislike, title = t("Вкус"), value = null, onClick = onOpenTaste)
                RowDivider()
                val context = LocalContext.current
                ToggleRow(
                    icon = R.drawable.ic_moon,
                    title = t("Таймер сна в плеере"),
                    subtitle = t("В меню трека и в листе «Звук»: остановить музыку через время или в конце трека"),
                    checked = SleepButtonSetting.rememberIsOn(),
                    onChange = { SleepButtonSetting.set(context, it) },
                )
                RowDivider()
                ToggleRow(
                    icon = R.drawable.ic_wave_line,
                    title = t("Волна на полосе перемотки"),
                    subtitle = t("Показывать пики звука для локальных файлов. Без анализа останется обычная полоса."),
                    checked = WaveformSetting.rememberIsOn(),
                    onChange = { WaveformSetting.set(context, it) },
                )
                RowDivider()
                RestoreModeRow()
                RowDivider()
                PlayerMaterialRow()
            }
        }
        item { NetworkSection() }
        item { NotificationsSection() }
        item { SettingsCard { StorageLinkRow(onClick = onOpenStorage) } }
        item { SettingsCard { UpdatesLinkRow(onClick = onOpenUpdates) } }
        (accountState as? AccountState.SignedIn)?.let { signedIn ->
            item {
                Column(verticalArrangement = Arrangement.spacedBy(Sp.s5)) {
                    SecuritySections(account, signedIn.user)
                    DevicesSections(account)
                }
            }
        }
        item { ReportLogSection() }
    }
    }
    if (showSignIn) SignInDialog(account, onDismiss = { showSignIn = false })
    if (showCommunityEq) CommunityEqScreen(onDismiss = { showCommunityEq = false })
}

@Composable
private fun PlayerMaterialRow() {
    val context = LocalContext.current
    val settings = PlayerSurfacePreferences.observe()
    InfoRow(R.drawable.ic_palette, t("Материал плеера"),
        when {
            !settings.showsOpacity -> null
            android.os.Build.VERSION.SDK_INT < PlayerSurfaceSpec.GLASS_MIN_SDK ->
                t("На этой версии Android стекло остается прозрачным, без размытия обложки. Контраст защищен.")
            else -> t("Стекло размывает фон обложки или пропускает настоящий фон с защитой контраста. Очередь остается матовой.")
        })
    Segments(
        options = listOf(PlayerMaterial.Matte to t("Матовый"), PlayerMaterial.Glass to t("Стекло")),
        selected = settings.material,
        onSelect = { PlayerSurfacePreferences.setMaterial(context, it) },
    )
    if (settings.showsOpacity) {
        val stops = PlayerSurfaceSpec.OPACITY_STOPS
        BlendSliderRow(t("Непрозрачность"), null, settings.opacityIndex,
            stops.indices, settings.opacity.toString() + "%",
            onChange = { PlayerSurfacePreferences.setOpacity(context, stops[it]) })
    }
}

/** «При запуске» (`general.restore`): что вернуть при открытии — ничего, трек или очередь; как «Очередь» → «При запуске» на ПК. */
@Composable
private fun RestoreModeRow() {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    val local by LocalSettings.values.collectAsState()
    var mode by remember(local) { mutableStateOf(RestoreMode.read(prefs)) }
    InfoRow(R.drawable.ic_queue, t("При запуске"), t("Что вернуть при открытии приложения"))
    Segments(
        options = listOf(
            RestoreMode.NONE to t("Ничего"),
            RestoreMode.TRACK to t("Трек"),
            RestoreMode.QUEUE to t("Очередь"),
        ),
        selected = mode,
        onSelect = {
            mode = it
            RestoreMode.write(prefs, it)
        },
    )
}

/**
 * Раздел «Уведомления» (Система → Общее на iPhone): «Новинки исполнителей» — `notify.releases`, общий ключ с ПК и iPhone, по
 * умолчанию включено. Включили — один раз спросим разрешение на уведомления и проверим сразу (`ReleaseNotifier.setEnabled`).
 */
@Composable
private fun NotificationsSection() {
    val context = LocalContext.current
    var on by remember { mutableStateOf(ReleaseNotifier.isEnabled(context)) }
    SettingsSection(title = t("Уведомления")) {
        ToggleRow(
            icon = R.drawable.ic_bell,
            title = t("Новинки исполнителей"),
            subtitle = t("Если у исполнителя, на которого ты подписан или чьи треки лайкаешь, вышел трек, сингл или альбом, покажем при запуске и раз в 3 часа"),
            checked = on,
            onChange = {
                on = it
                ReleaseNotifier.setEnabled(context, it)
            },
        )
    }
}

/** Раздел «Звук»: строка «Эквалайзер» со сводкой («Выключен» · «Ровно» · пресет · «Своя кривая») — тап открывает лист. */
@Composable
private fun SoundSection() {
    val context = LocalContext.current
    val prefs = remember { SoundPrefs.of(context) }
    val presets = remember { SharedPrefsSoundStore(context.getSharedPreferences(SoundPrefs.PREFS_NAME, Context.MODE_PRIVATE)) }
    val sound by prefs.state.collectAsState()
    var open by remember { mutableStateOf(false) }
    // свои пресеты меняются только в листе: после его закрытия сводка читает их заново
    val summary = remember(sound, open) {
        EqualizerLogic.summary(sound.eqGains, sound.eqEnabled, EqualizerUserPresets.load(presets)) { t(it) }
    }
    SettingsSection(title = t("Звук")) {
        LinkRow(icon = R.drawable.ic_sliders, title = t("Эквалайзер"), value = summary, onClick = {
            Actions.note(Action.OPEN, Action.EQUALIZER)
            open = true
        })
    }
    if (open) {
        androidx.compose.runtime.LaunchedEffect(Unit) { Actions.note(Action.SCREEN, Action.EQUALIZER) }
        EqualizerSheet(onDismiss = { open = false })
    }
}

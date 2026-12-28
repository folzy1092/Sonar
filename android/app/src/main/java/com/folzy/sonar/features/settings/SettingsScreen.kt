package com.folzy.sonar.features.settings

import com.folzy.sonar.core.share.LocalSettings

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalFocusManager
import com.folzy.sonar.features.library.LibrarySearchField
import kotlinx.coroutines.launch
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
import com.folzy.sonar.core.account.PrivacyKey
import com.folzy.sonar.features.update.UpdatesLinkRow
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.SonarDeep
import com.folzy.sonar.core.home.ReleaseNotifier
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.library.LibraryDensitySheet
import com.folzy.sonar.features.library.label
import com.folzy.sonar.features.player.EqualizerLogic
import com.folzy.sonar.features.player.EqualizerSheet
import com.folzy.sonar.features.player.HeadphoneControls
import com.folzy.sonar.features.player.PlayerAudioSheet
import com.folzy.sonar.features.player.StereoCheckRow
import com.folzy.sonar.features.player.EqualizerUserPresets
import com.folzy.sonar.features.player.SleepButtonSetting
import com.folzy.sonar.features.player.WaveformSetting
import com.folzy.sonar.features.player.GlassFinish
import com.folzy.sonar.features.player.PlayerMaterial
import com.folzy.sonar.features.player.PlayerSurfacePreferences
import com.folzy.sonar.features.player.PlayerSurfaceSpec
import com.folzy.sonar.features.player.blend.BlendDiagnostics
import com.folzy.sonar.features.player.blend.BlendSliderRow
import com.folzy.sonar.features.player.blend.TransitionSection
import com.folzy.sonar.playback.RestoreMode
import com.folzy.sonar.playback.SharedPrefsSoundStore
import com.folzy.sonar.playback.SoundPrefs
import com.folzy.sonar.ui.theme.LocalLibraryDensity
import com.folzy.sonar.ui.theme.LocalTypeGrid
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme


/** The root is a directory, not an ever-growing form. Every row goes through the normal NavStacks. */
@Composable
fun SettingsScreen(
    open: (SettingsEntry, Int) -> Unit, openIcon: () -> Unit, contentPadding: PaddingValues, modifier: Modifier = Modifier, toTopRequests: Int = 0,
) {
    val account = SonarApp.account
    val state by account.state.collectAsState()
    var signIn by remember { mutableStateOf(false) }
    var showEqCatalog by rememberSaveable { mutableStateOf(false) }
    val owner by account.ownerGeneration.collectAsState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var requestLogout by remember(owner) { mutableStateOf(false) }
    var editProfile by remember(owner) { mutableStateOf(false) }
    var showEqualizer by remember(owner) { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val focus = LocalFocusManager.current
    val list = rememberLazyListState()
    var seen by rememberSaveable { mutableStateOf(toTopRequests) }
    androidx.compose.runtime.LaunchedEffect(toTopRequests) {
        if (toTopRequests != seen) {
            seen = toTopRequests
            query = ""
            focus.clearFocus()
            list.scrollToItem(0)
        }
    }
    val go: (SettingsEntry) -> Unit = { focus.clearFocus(); open(it, 0) }
    Box(modifier.fillMaxSize()) {
        ProfileBackdrop(Modifier.align(Alignment.TopStart))
        SettingsList(contentPadding, state = list) {
            item("search") {
                LibrarySearchField(query, { query = it }, hint = t("Найти настройку"), autoFocus = false)
            }
            if (query.isBlank()) {
                item("profile") { AccountCard(account, state, onSignIn = { signIn = true }, tint = profileTint()) }
                SettingsEntry.groups.forEach { (group, panes) ->
                    item("group:" + group) {
                        SettingsSection(title = t(group)) {
                            panes.forEachIndexed { index, pane ->
                                if (index != 0) RowDivider()
                                DirectoryRow(pane, go)
                            }
                        }
                    }
                }
            } else {
                val hits = SettingsEntry.search(query, { t(it) }, Int.MAX_VALUE)
                    .filter { state is AccountState.SignedIn || !it.needsAccount }.take(12)
                if (hits.isEmpty()) item { HintCard(R.drawable.ic_search, t("Ничего не найдено")) }
                items(hits.size, key = { hits[it].pane.name + ":" + hits[it].context + ":" + hits[it].label }) { index ->
                    val hit = hits[index]
                    val (pane, label) = hit
                    val trail = if (hit.profile) t(pane.group) + " › " + t(hit.context)
                        else if (label == pane.title) t(pane.group) else t(pane.group) + " › " + t(pane.title) +
                        if (hit.context.isBlank()) "" else " › " + t(hit.context)
                    SettingsCard { SearchLinkRow(pane.icon, t(label), trail, query) {
                        focus.clearFocus()
                        when {
                            hit.profile -> editProfile = true
                            pane == SettingsEntry.Audio && label in listOf("Эквалайзер", "Наушники", "Модель наушников", "AutoEQ") -> showEqualizer = true
                            pane == SettingsEntry.Look && label == "Значок приложения" -> openIcon()
                            pane == SettingsEntry.Community && label != pane.title -> showEqCatalog = true
                            else -> open(pane, hit.section)
                        }
                    } }
                }
            }
        }
    }
    if (editProfile) key(owner) {
        val user = (state as? AccountState.SignedIn)?.user
        val fields by SonarApp.profileLook.values.collectAsState()
        if (user != null) ProfileEditor(user, owner, fields, close = { editProfile = false },
            logout = { editProfile = false; requestLogout = true })
    }
    if (requestLogout) LogoutDialog({ scope.launch { account.logout() } }) { requestLogout = false }
    if (showEqualizer) EqualizerSheet(onDismiss = { showEqualizer = false })
    if (showEqCatalog) CommunityEqScreen(onDismiss = { showEqCatalog = false })
    if (signIn) SignInDialog(account) { signIn = false }
}

@Composable
private fun DirectoryRow(pane: SettingsEntry, go: (SettingsEntry) -> Unit) {
    val action: () -> Unit = { go(pane) }
    when (pane) {
        SettingsEntry.Storage -> StorageLinkRow(action)
        SettingsEntry.Updates -> UpdatesLinkRow(onClick = action)
        else -> LinkRow(pane.icon, t(pane.title), when (pane) {
            SettingsEntry.Subscription -> SonarDeep.NAME
            SettingsEntry.Community -> t("Эквалайзер")
            else -> null
        }, action)
    }
}

private val SettingsEntry.icon: Int get() = when (this) {
    SettingsEntry.Stats -> R.drawable.ic_stats
    SettingsEntry.Security -> R.drawable.ic_lock
    SettingsEntry.Privacy -> R.drawable.ic_shield
    SettingsEntry.Subscription -> R.drawable.ic_wave_line
    SettingsEntry.Look -> R.drawable.ic_palette
    SettingsEntry.Tabs -> R.drawable.ic_grid
    SettingsEntry.Audio -> R.drawable.ic_sliders
    SettingsEntry.PlayerView -> R.drawable.ic_play
    SettingsEntry.Queue -> R.drawable.ic_queue
    SettingsEntry.Taste -> R.drawable.ic_dislike
    SettingsEntry.Mini -> R.drawable.ic_capsule
    SettingsEntry.Gestures -> R.drawable.ic_finger_tap
    SettingsEntry.SoundCloud -> R.drawable.ic_soundcloud
    SettingsEntry.Yandex -> R.drawable.ic_yandex_music
    SettingsEntry.Youtube -> R.drawable.ic_youtube_music
    SettingsEntry.Spotify -> R.drawable.ic_spotify
    SettingsEntry.ApiKey -> R.drawable.ic_key
    SettingsEntry.Community -> R.drawable.ic_globe
    SettingsEntry.General -> R.drawable.ic_settings
    SettingsEntry.Updates -> R.drawable.ic_download
    SettingsEntry.Storage -> R.drawable.ic_storage
}

@Composable
internal fun SettingsList(padding: PaddingValues, modifier: Modifier = Modifier, state: LazyListState = rememberLazyListState(), content: LazyListScope.() -> Unit) {
    val direction = LocalLayoutDirection.current
    LazyColumn(modifier.fillMaxSize(), state = state, contentPadding = PaddingValues(
        start = Theme.gutter + padding.calculateStartPadding(direction),
        end = Theme.gutter + padding.calculateEndPadding(direction),
        top = Sp.s2 + padding.calculateTopPadding(), bottom = padding.calculateBottomPadding(),
    ), verticalArrangement = Arrangement.spacedBy(Sp.s5), content = content)
}

@Composable
fun SettingsDetail(pane: SettingsEntry, padding: PaddingValues, modifier: Modifier, appIcon: () -> Unit, openMini: () -> Unit, section: Int = 0) {
    val account = SonarApp.account
    val state by account.state.collectAsState()
    val generation by account.ownerGeneration.collectAsState()
    var signIn by remember { mutableStateOf(false) }
    var communityEq by rememberSaveable { mutableStateOf(false) }
    SettingsList(padding, modifier, rememberLazyListState(initialFirstVisibleItemIndex = section)) {
        when (pane) {
            SettingsEntry.Security -> item {
                val signed = state as? AccountState.SignedIn
                if (signed == null) AccountCard(account, state, onSignIn = { signIn = true })
                else key(generation) { Column(verticalArrangement = Arrangement.spacedBy(Sp.s5)) {
                    SecuritySections(account, signed.user)
                    DevicesSections(account)
                } }
            }
            SettingsEntry.Look -> {
                item { LookThemeRows() }
                item { LookColorRows() }
                item { SettingsCard { StylePicker(initiallyOpen = section == 2) } }
                item { LookBackgroundRows() }
                item { SettingsSection(title = t("Прозрачность")) { PlayerMaterialRow() } }
                item { SettingsSection(title = null) {
                    LookCornerRow()
                    RowDivider()
                    var choosingDensity by remember { mutableStateOf(false) }
                    InfoRow(icon = R.drawable.ic_list_expand, title = t("Плотность списка"),
                        subtitle = LocalLibraryDensity.current.choice.label(), modifier = Modifier.clickable { choosingDensity = true })
                    if (choosingDensity) LibraryDensitySheet { choosingDensity = false }
                    RowDivider()
                    LinkRow(R.drawable.ic_music, t("Мини-плеер"), null, openMini)
                } }
                item { SettingsSection(title = null) {
                    val look = LocalTypeGrid.current
                    ToggleRow(R.drawable.ic_grid, t("Крупный шрифт и плотная сетка"), null, look.enabled, onChange = look::select)
                    RowDivider()
                    LinkRow(R.drawable.ic_palette, t("Значок приложения"), null, appIcon)
                    RowDivider()
                    MotionRow()
                } }
            }
            SettingsEntry.Audio -> {
                item { SourceRoutingRows() }
                item { TransitionSection() }
                item { BlendDiagnostics() }
                item { SoundSection() }
                item { SettingsSection(title = null) { StereoCheckRow() } }
            }
            SettingsEntry.PlayerView -> playerLookRows()
            SettingsEntry.Queue -> {
                item { SettingsSection(title = null) { RestoreModeRow() } }
                item { QueueAppearanceOptions() }
                item { ChromeOptions(SettingsEntry.Queue) }
                item { AddFollowingOption() }
                item { QueueOfflineWaveSection() }
                item { ReasonOption() }
                item { SimilarAutoplayRow() }
            }
            SettingsEntry.Community -> item {
                SettingsCard { LinkRow(R.drawable.ic_sliders, t("Эквалайзер сообщества"), null, { communityEq = true }) }
            }
            SettingsEntry.General -> {
                item { NetworkSection() }
                item { InterfaceLanguage() }
                item { HomePlatformRow() }
                item { AdditionPosition() }
                item { HapticsOption() }
                item { NotificationsSection(if (state is AccountState.SignedIn) generation else null) }
                item { SettingsProfileSection() }
                item {
                    if (state is AccountState.SignedIn) AccountSync()
                    else AccountCard(account, state, onSignIn = { signIn = true })
                }
                item { ReportLogSection() }
            }
            SettingsEntry.Gestures -> {
                item { CoverSwipeOptions() }
                item { MiniSwipeOptions() }
                item { CoverMultiTapOptions() }
                item { ChromeOptions(SettingsEntry.Gestures) }
                item { LibrarySwipeOptions() }
                item { QueueSwipeOptions() }
            }
            SettingsEntry.Tabs -> {
                item { TabLookRows() }
                item { ChromeOptions(SettingsEntry.Tabs) }
            }
            SettingsEntry.Mini -> item { MiniLookRows() }
            SettingsEntry.ApiKey -> item {
                if (state !is AccountState.SignedIn) AccountCard(account, state, onSignIn = { signIn = true })
                else key(generation) { IntegrationKeySection(generation) }
            }
            else -> error("Settings pane routed to wrong renderer: " + pane)
        }
    }
    if (signIn) SignInDialog(account) { signIn = false }
    if (communityEq) CommunityEqScreen(onDismiss = { communityEq = false })
}

@Composable
internal fun PlayerMaterialRow() {
    val context = LocalContext.current
    val settings = PlayerSurfacePreferences.observe()
    InfoRow(R.drawable.ic_palette, t("player-surface::Материал интерфейса и плеера"),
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
        if (android.os.Build.VERSION.SDK_INT >= PlayerSurfaceSpec.GLASS_MIN_SDK) {
            InfoRow(R.drawable.ic_layers, t("Тип стекла"), null)
            Segments(options = GlassFinish.entries.map { it to t(it.title) }, selected = settings.finish,
                onSelect = { PlayerSurfacePreferences.setFinish(context, it) })
        }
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
private fun NotificationsSection(owner: Long?) {
    val context = LocalContext.current
    val privacy = SonarApp.privacy
    val values by privacy.values.collectAsState()
    fun change(key: String, enabled: Boolean) {
        if (owner == null) return
        val account = SonarApp.account
        account.withCurrentOwner(owner) {
            if (account.signedIn) privacy.setNotification(key, enabled)
        }
    }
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
        if (owner == null) return@SettingsSection
        ToggleRow(
            icon = R.drawable.ic_bell,
            title = t("Сообщения в Telegram, когда Sonar закрыт"),
            subtitle = t("Бот пришлёт начало сообщения друга. Выключи, и останутся только сообщения в самом Sonar."),
            checked = PrivacyKey.notificationEnabled(values[PrivacyKey.NOTIFY_MESSAGES]),
            onChange = { change(PrivacyKey.NOTIFY_MESSAGES, it) },
        )
        ToggleRow(
            icon = R.drawable.ic_bell,
            title = t("Реакции друзей на твой трек"),
            subtitle = t("Тост в Sonar, а когда Sonar закрыт, сообщение бота в Telegram."),
            checked = PrivacyKey.notificationEnabled(values[PrivacyKey.NOTIFY_REACTIONS]),
            onChange = { change(PrivacyKey.NOTIFY_REACTIONS, it) },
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
    var headphones by remember { mutableStateOf(false) }
    // свои пресеты меняются только в листе: после его закрытия сводка читает их заново
    val summary = remember(sound, open) {
        EqualizerLogic.summary(sound.eqGains, sound.eqEnabled, EqualizerUserPresets.load(presets)) { t(it) }
    }
    SettingsSection(title = t("Звук")) {
        LinkRow(icon = R.drawable.ic_sliders, title = t("Эквалайзер"), value = summary, onClick = {
            Actions.note(Action.OPEN, Action.EQUALIZER)
            open = true
        })
        RowDivider()
        val headphoneSummary = sound.headphones?.let { profile ->
            if (sound.headphoneOn) profile.name else t("{name} · выключена", mapOf("name" to profile.name))
        } ?: t("Не выбраны")
        LinkRow(R.drawable.ic_headphone, t("Наушники"), headphoneSummary, { headphones = true })
        RowDivider()
        InterruptionRows()
    }
    if (headphones) PlayerAudioSheet(onDismiss = { headphones = false }) {
        HeadphoneControls(prefs, sound)
    }
    if (open) {
        androidx.compose.runtime.LaunchedEffect(Unit) { Actions.note(Action.SCREEN, Action.EQUALIZER) }
        EqualizerSheet(onDismiss = { open = false })
    }
}

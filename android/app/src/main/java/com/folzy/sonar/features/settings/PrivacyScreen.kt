package com.folzy.sonar.features.settings

import com.folzy.sonar.playback.privateListening
import com.folzy.sonar.playback.PlaybackCommands
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.FriendRequests
import com.folzy.sonar.core.account.PrivacyKey
import com.folzy.sonar.core.account.PrivacyStore
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme

// Аккаунт → Приватность — порт `ios/Sonar/Features/Account/PrivacySettingsView.swift` (на ПК — `pages/settings/Privacy.svelte`):
// кто может позвать в друзья и что видят друзья, кто что видит по ссылке на профиль, кто может писать и звать в комнату.
// Это настройки `privacy.*`; правила и ключи — `core/account/Privacy.kt`, на сервер едут синком (`core/sync/PrivacySync.kt`),
// поэтому выбор работает и без сети: уйдёт при следующем обмене. Строка «Открыть друзей» ведёт на экран друзей, «Как это
// будет выглядеть» (секция «Комнаты и сообщения») — на экран комнат. Секция «Данные для улучшения» — переключатель
// `privacy.improve_mix` (обезличенная суточная сводка Sonar Mix и сведения, RELEASE_1.0 §Д) и `system.reliability_consent`
// (статистика запусков и сбоев, API.md §5ж).

@Composable
fun PrivacyScreen(onOpenFriends: () -> Unit, onOpenRooms: () -> Unit, contentPadding: PaddingValues, modifier: Modifier = Modifier, section: Int = 0) {
    val session by privateListening.state.collectAsState()
    val privacy = SonarApp.privacy
    val values by privacy.values.collectAsState()
    val reliability by SonarApp.reliabilityConsent.state.collectAsState()
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    var preview by remember(owner) { mutableStateOf(false) }
    val direction = LocalLayoutDirection.current
    LazyColumn(
        state = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = section),
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = Theme.gutter + contentPadding.calculateStartPadding(direction),
            end = Theme.gutter + contentPadding.calculateEndPadding(direction),
            top = Sp.s2 + contentPadding.calculateTopPadding(),
            bottom = contentPadding.calculateBottomPadding(),
        ),
        verticalArrangement = Arrangement.spacedBy(Sp.s5),
    ) {
        item {
            SettingsSection(
                title = t("Приватный сеанс"),
                footer = t("Только на этом устройстве, до выключения режима или выхода из аккаунта. При закрытии приложения режим выключится.") +
                    " " + t("Комнаты, лайки, музыкальные сервисы и системный плеер работают как обычно. После выключения учёт возобновится со следующего трека."),
            ) {
                ToggleRow(
                    icon = R.drawable.ic_shield,
                    title = t("Скрывать прослушивание"),
                    subtitle = t("Sonar не считает прослушивания и не сохраняет очередь. Новые треки не видны в профиле и на пульте. В профиле может остаться прошлый трек."),
                    checked = session.active,
                    onChange = {
                        if (it) com.folzy.sonar.app.RemoteGraph.controller.useThisPhone()
                        PlaybackCommands.setPrivateSession(it)
                    },
                )
            }
        }
        item {
            SettingsSection(title = t("Друзья"), footer = t("Кто может звать в друзья, что видят друзья в «Сейчас слушают друзья»")) {
                ChoiceRow(
                    icon = R.drawable.ic_user_add,
                    title = t("Кто может добавить в друзья"),
                    subtitle = t("Остальные не смогут отправить заявку"),
                    options = FriendRequests.entries.map { it to t(it.title) },
                    selected = FriendRequests.of(values[PrivacyKey.FRIEND_REQUESTS]),
                    onSelect = { privacy.set(PrivacyKey.FRIEND_REQUESTS, it.raw) },
                )
                PrivacyKey.presence.forEach { row ->
                    RowDivider()
                    AudienceRow(privacy, row, values)
                }
                RowDivider()
                LinkRow(R.drawable.ic_user_heart, t("Открыть друзей"), null, onOpenFriends)
            }
        }
        item {
            SettingsSection(title = t("Профиль"), footer = t("Кто что видит по ссылке на твой профиль")) {
                PrivacyKey.rows.forEachIndexed { index, row ->
                    if (index > 0) RowDivider()
                    AudienceRow(privacy, row, values)
                }
                RowDivider()
                ActionRow(t(if (preview) "Закрыть" else "Как видят мой профиль"), onClick = { preview = !preview })
            }
        }
        if (preview) item("profile-preview") { ProfilePreview() }
        item {
            SettingsSection(title = t("Комнаты и сообщения"), footer = t("Кто может писать, звать в комнату и видит её")) {
                PrivacyKey.social.forEachIndexed { index, row ->
                    if (index > 0) RowDivider()
                    AudienceRow(privacy, row, values)
                }
                RowDivider()
                LinkRow(R.drawable.ic_user_heart, t("Как это будет выглядеть"), null, onOpenRooms)
            }
        }
        item {
            // выключили — накопленная сводка стирается сразу: `TelemetryLive` следит за значением (`core/telemetry/`)
            SettingsSection(title = t("Данные для улучшения"), footer = t("Раз в сутки — обезличенная сводка: без названий треков, логина и IP")) {
                ToggleRow(
                    icon = R.drawable.ic_shield,
                    title = t("Помогать улучшать Sonar Mix и сведение"),
                    subtitle = null,
                    checked = PrivacyKey.improveMix(values[PrivacyKey.IMPROVE_MIX]),
                    onChange = privacy::setImproveMix,
                )
                RowDivider()
                // `system.reliability_consent`: по умолчанию выкл, только на этом устройстве; выключили — очередь стирается
                // сразу (`core/telemetry/LaunchTelemetryLive.kt`)
                ToggleRow(
                    icon = R.drawable.ic_shield,
                    title = t("Статистика запусков и сбоев"),
                    subtitle = t("Уходят версия и сборка Sonar, платформа, версия ОС, исход запуска и отпечаток сбоя. Сообщения, пути и треки не уходят. По умолчанию выключено"),
                    checked = reliability,
                    onChange = SonarApp.reliabilityConsent::set,
                )
            }
        }
    }
}

@Composable
private fun AudienceRow(
    privacy: PrivacyStore,
    row: PrivacyKey.Row,
    values: Map<String, kotlinx.serialization.json.JsonElement>,
) {
    ChoiceRow(
        icon = privacyIcon(row.key),
        title = t(row.title),
        subtitle = t(row.hint),
        options = row.audiences.map { it to t(it.title) },
        selected = PrivacyKey.audience(row, values[row.key]),
        onSelect = { privacy.set(row.key, it.raw) },
    )
}

/** Строка выбора: значок, название и пояснение, ниже — сегменты (`SystemChoiceRow` iPhone). */
@Composable
private fun <T> ChoiceRow(
    @DrawableRes icon: Int,
    title: String,
    subtitle: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    Column {
        InfoRow(icon = icon, title = title, subtitle = subtitle)
        Segments(options = options, selected = selected, onSelect = onSelect)
    }
}

@DrawableRes
private fun privacyIcon(key: String): Int = when (key) {
    "privacy.playlists" -> R.drawable.ic_library
    "privacy.likes" -> R.drawable.ic_heart
    "privacy.now_playing" -> R.drawable.ic_headphone
    "privacy.messages", "privacy.queue_add" -> R.drawable.ic_share
    "privacy.room_invites" -> R.drawable.ic_enter_door
    "privacy.room_visible" -> R.drawable.ic_globe
    "privacy.friends", "privacy.online" -> R.drawable.ic_user_heart
    "privacy.device" -> R.drawable.ic_cellphone
    else -> R.drawable.ic_stats
}

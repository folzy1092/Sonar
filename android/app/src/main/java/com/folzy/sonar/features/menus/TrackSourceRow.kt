package com.folzy.sonar.features.menus

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.TrackSourcePlan
import com.folzy.sonar.core.model.ServiceID
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.core.providers.playSources
import com.folzy.sonar.playback.PlaybackCommands
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Поиск только по нажатию. Уже найденные сервисы можно закрепить и после обрыва сети. */
@Composable
internal fun TrackSourceRow(track: Track, owner: Long, valid: () -> Boolean, finish: (String) -> Unit) {
    val library = SonarApp.library
    val pins by library.sources.collectAsState()
    val pin = pins[track.ref]
    val offline by OfflineFlag.state.collectAsState()
    val account = SonarApp.account
    fun current() = account.ownerGeneration.value == owner && valid() && library.source(track.ref) == pin
    var expanded by remember(pin) { mutableStateOf(false) }
    var found by remember(pin) { mutableStateOf<List<ServiceID>?>(null) }
    var failed by remember(pin) { mutableStateOf(false) }
    fun name(service: ServiceID?) = service?.let { t(ServiceRegistry.info(it).name) } ?: t("Авто")
    val choices = TrackSourcePlan.choices(track.ref, found.orEmpty(), pin)
    LaunchedEffect(expanded, pin, offline) {
        if (!expanded || offline || found != null || !current()) return@LaunchedEffect
        failed = false
        val services = try {
            withContext(Dispatchers.IO) { withTimeoutOrNull(12_000L) { SonarApp.music.playSources(track) } }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            null
        }
        if (!current() || OfflineFlag.isOn) return@LaunchedEffect
        found = services
        failed = services == null
    }
    val offlineOnly = offline && choices.isEmpty()
    SheetMenuRow(
        R.drawable.ic_headphone, t("Играть из"),
        onClick = if (offlineOnly) null else ({
            if (current()) expanded = !expanded
            else finish(t("Сессия сменилась — повтори"))
        }),
        subtitle = when {
            offlineOnly -> t("Нет доступа к сети: включён офлайн-режим")
            !expanded -> name(pin)
            offline -> t("Офлайн")
            failed -> t("Другие сервисы не ответили — попробуй ещё раз")
            found == null -> t("Ищем трек в других сервисах…")
            choices.isEmpty() -> t("В других сервисах этот трек не нашёлся")
            else -> name(pin)
        },
        enabled = !offlineOnly,
        subtitleLines = Int.MAX_VALUE,
    )
    if (!expanded) return
    for (choice in choices) {
        val service = choice.service
        val checked = service == pin
        SheetMenuRow(
            if (checked) R.drawable.ic_check else R.drawable.ic_music, name(service),
            modifier = Modifier.semantics { selected = checked; role = Role.RadioButton },
            subtitle = if (service == null) t("как решит Sonar") else null,
            onClick = {
                if (checked) {
                    expanded = false
                } else {
                    val saved = account.withCurrentOwner(owner) {
                        if (!current()) return@withCurrentOwner null
                        library.rememberSource(service, track.ref)
                        library.source(track.ref) == service
                    }
                    when (saved) {
                        null -> finish(t("Сессия сменилась — повтори"))
                        false -> finish(t("Не получилось сохранить выбор"))
                        true -> {
                            PlaybackCommands.sourceChanged(track.ref)
                            finish(if (service == null) t("Трек снова играет как решит Sonar")
                                else t("Играть из: {service}", mapOf("service" to name(service))))
                        }
                    }
                }
            },
        )
    }
}

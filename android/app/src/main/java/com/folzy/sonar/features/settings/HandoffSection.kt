package com.folzy.sonar.features.settings

import com.folzy.sonar.playback.privateListening
import android.os.SystemClock
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountDevice
import com.folzy.sonar.core.account.AccountStore
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.library.SmartChip
import com.folzy.sonar.playback.AndroidHandoff
import com.folzy.sonar.playback.HandoffOffer
import com.folzy.sonar.playback.HandoffResult
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.canReceive
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun HandoffSection(account: AccountStore, generation: Long, devices: List<AccountDevice>) {
    val app = LocalContext.current.applicationContext as SonarApp
    val user = account.user?.id ?: return
    val privacy by privateListening.state.collectAsState()
    if (privacy.active) return
    val host = remember(generation, user, privacy) { AndroidHandoff(app, generation, user) }
    val scope = rememberCoroutineScope()
    val playback by PlaybackService.state.collectAsState()
    val targets = devices.filter { it.canReceive() }
    var targetId by remember { mutableStateOf<String?>(null) }
    val target = targets.firstOrNull { it.id == targetId } ?: targets.firstOrNull()
    var job by remember { mutableStateOf<Job?>(null) }
    var incoming by remember { mutableStateOf<HandoffOffer?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var waiting by remember { mutableStateOf(false) }

    fun runExchange(transfer: Boolean = true, action: suspend () -> HandoffResult?) {
        if (job != null) return
        waiting = transfer
        notice = null
        val task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                notice = when (action()) {
                    HandoffResult.Done -> t("Передача завершена")
                    HandoffResult.Cancelled -> t("Передача отменена")
                    HandoffResult.Incompatible -> t("Этот трек сейчас нельзя передать")
                    HandoffResult.Error -> t("Не удалось передать воспроизведение")
                    null -> if (incoming == null) t("Нет входящих передач") else null
                }
            } catch (error: CancellationException) {
                notice = t("Передача отменена")
                throw error
            } catch (_: Exception) {
                notice = t("Не удалось передать воспроизведение")
            } finally {
                job = null
                waiting = false
            }
        }
        job = task
        task.start()
    }

    val offer = incoming
    LaunchedEffect(offer) {
        if (offer != null) {
            delay((offer.deadline - SystemClock.elapsedRealtime()).coerceAtLeast(0))
            if (incoming == offer) {
                incoming = null
                notice = t("Передача отменена")
            }
        }
    }
    SettingsSection(t("Передать воспроизведение"), footer = notice) {
        when {
            job != null -> {
                if (waiting) {
                    StatusLine(t("Ждём подтверждения на другом устройстве"), Theme.textSecondary, Modifier.padding(Sp.s4))
                }
                ActionRow(t("Отмена"), { job?.cancel() })
            }
            offer != null -> {
                Column(Modifier.padding(Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                    Text(offer.track.title, color = Theme.text, style = TypeScale.body.style(FontWeight.SemiBold))
                    Text(offer.track.artist + " · " + formatDuration(offer.position.toInt()) + " / " + formatDuration(offer.track.durationMs),
                        color = Theme.textSecondary, style = TypeScale.small.style())
                }
                ActionRow(t("Продолжить здесь"), {
                    incoming = null
                    runExchange { host.exchange.receive(offer, host.receiver()) }
                })
                RowDivider()
                ActionRow(t("Отмена"), {
                    incoming = null
                    runExchange(transfer = false) { host.exchange.cancel(offer) }
                }, color = Theme.textSecondary)
            }
            else -> {
                if (target != null && playback.current != null) {
                    val sender = host.sender(target)
                    Column(Modifier.padding(Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
                        Text(playback.current?.title.orEmpty(), color = Theme.text, style = TypeScale.body.style(FontWeight.SemiBold))
                        if (targets.size > 1) {
                            SmartChip(target.name, targets.map { device ->
                                MenuItem(device.name, { targetId = device.id }, selected = device.id == target.id)
                            }, wide = true)
                        } else Text(target.name, color = Theme.textSecondary, style = TypeScale.small.style())
                        if (sender == null) Text(t("Этот трек сейчас нельзя передать"), color = Theme.textSecondary, style = TypeScale.small.style())
                    }
                    ActionRow(t("Передать воспроизведение"), {
                        if (sender != null) runExchange { host.exchange.send(target.id, sender) }
                    }, enabled = sender != null)
                    RowDivider()
                }
                ActionRow(t("Проверить входящие"), {
                    runExchange(transfer = false) {
                        incoming = host.exchange.inbox()
                        null
                    }
                })
            }
        }
    }
}

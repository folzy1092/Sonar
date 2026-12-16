package com.folzy.sonar.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.folzy.sonar.Actions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.DeviceInfo
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.get
import com.folzy.sonar.core.model.int
import com.folzy.sonar.core.model.string
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.features.account.copyToClipboard
import com.folzy.sonar.features.onboarding.OnboardingTipText
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement

// «Отправить журнал» в настройках (iPhone — `AboutSection.journalBlock`): кнопка → «Отправляю…» → код `SN-XXXXX` крупно, он
// уже в буфере, «Скопировать ещё раз»; сбой — «Ещё раз» и причина. Логика, тело запроса и редакция секретов — `ReportLog.kt`.

@Composable
internal fun ReportLogSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember {
        ReportLogController(scope, job = { sendJournal(context.applicationContext as SonarApp) }, onSent = { copyToClipboard(context, it) })
    }
    val state by controller.state.collectAsState()

    SettingsSection(title = t("О приложении"), modifier = modifier) {
        TipsAgainRow()
        RowDivider()
        when (val current = state) {
            is LogSend.Sent -> SentCode(current.code, onCopy = { copyToClipboard(context, current.code) })
            else -> {
                val sending = current == LogSend.Sending
                ActionRow(
                    title = when {
                        sending -> t("Отправляю…")
                        current is LogSend.Failed -> t("Ещё раз")
                        else -> t("Отправить журнал")
                    },
                    onClick = controller::send,
                    enabled = !sending,
                    busy = sending,
                )
                Text(t("В журнал войдут последние действия и сведения об ошибках."), style = TypeScale.meta.style(), color = Theme.textTertiary)
                if (current is LogSend.Failed) {
                    Text(
                        current.text,
                        style = TypeScale.meta.style(),
                        color = Theme.danger,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(start = Sp.s4, end = Sp.s4, bottom = Sp.s3),
                    )
                }
            }
        }
    }
}

/**
 * «Показать подсказки снова» (docs/ONBOARDING.md §3, iPhone — `AboutSection.tipsAgainBlock`): повтор шага 3 с Главной. Без входа и
 * в офлайн-режиме выключена, под кнопкой — почему (как на ПК, `About.svelte`). На Главную переводит корень: шаг стал «подсказки».
 */
@Composable
private fun TipsAgainRow() {
    // вход и офлайн-режим читаем из потоков: подпись под кнопкой меняется сразу
    val signedIn = SonarApp.account.state.collectAsState().value is AccountState.SignedIn
    val offline by OfflineFlag.state.collectAsState()
    val onboarding = SonarApp.onboarding
    val allowed = signedIn && onboarding.canShowTipsAgain
    ActionRow(title = t("Показать подсказки снова"), onClick = onboarding::showTipsAgain, enabled = allowed)
    Text(
        t(OnboardingTipText.tipsAgainNote(allowed, offline)),
        style = TypeScale.meta.style(),
        color = Theme.textTertiary,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(start = Sp.s4, end = Sp.s4, bottom = Sp.s3),
    )
}

@Composable
private fun SentCode(code: String, onCopy: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(top = Sp.s4),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Sp.s1),
    ) {
        Text(
            code,
            style = TypeScale.display.style(FontWeight.Bold).copy(fontFamily = FontFamily.Monospace),
            color = Theme.text,
        )
        Text(
            ReportLog.copiedHint(code),
            style = TypeScale.meta.style(),
            color = Theme.textTertiary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = Sp.s4),
        )
        ActionRow(title = t("Скопировать ещё раз"), onClick = onCopy)
    }
}

/**
 * Собрать журнал и отправить; результат — код. Закрываются токен текущей сессии и входы в сервисы — по значению (всё остальное —
 * по виду). Чтение Keystore, logcat и редакция — не на главном потоке (`rememberCoroutineScope` живёт на нём).
 */
private suspend fun sendJournal(app: SonarApp, crash: Boolean = false): String {
    val (generation, actions) = Actions.snapshot(crash)
    val prepared = withContext(Dispatchers.IO) { prepareJournal(app, actions, crash) }
    check(Actions.isCurrent(generation))
    return ReportSender(app.apiClient).send(
        caption = ReportLog.caption(prepared.version, prepared.build, prepared.deviceId),
        name = ReportLog.fileName(prepared.build, prepared.nowMs / MS_PER_SECOND),
        log = prepared.text,
        version = prepared.version,
        deviceId = prepared.deviceId,
    ).also { Actions.clear(generation, crash) }
}

private class PreparedJournal(val version: String, val build: Int?, val deviceId: String, val nowMs: Long, val text: String)

private suspend fun prepareJournal(app: SonarApp, actions: String, previous: Boolean): PreparedJournal {
    val deviceId = SonarApp.account.deviceId
    val device: JsonElement = DeviceInfo.current(app, deviceId)
    val version = device["app_version"].string ?: "0.0.0"
    val build = device["build"].int
    val nowMs = System.currentTimeMillis()
    val header = ReportLog.header(version, build, device["os"].string.orEmpty(), device["name"].string.orEmpty(), nowMs)
    val secrets = listOfNotNull(SonarApp.account.sessionToken) + ReportLog.serviceSecrets(app.musicCore.credentialSnapshot().values)
    return PreparedJournal(version, build, deviceId, nowMs, ReportLog.journalText(header + "\n" + actions, if (previous) "" else LogcatJournal.read(), secrets = secrets))
}

private const val MS_PER_SECOND = 1_000L

@Composable
internal fun PreviousCrash() {
    val pending by Actions.hasCrash.collectAsState()
    var visible by remember { mutableStateOf(true) }
    if (!visible || !pending) return
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember {
        ReportLogController(scope, job = { sendJournal(context.applicationContext as SonarApp, crash = true) },
            onSent = { copyToClipboard(context, it); visible = false })
    }
    val state by controller.state.collectAsState()
    val offline by OfflineFlag.state.collectAsState()
    val busy = state == LogSend.Sending
    AlertDialog(
        onDismissRequest = { if (!busy) visible = false },
        title = { Text(t("Sonar закрылся с ошибкой")) },
        text = { Text((state as? LogSend.Failed)?.text ?: t("В журнал войдут последние действия и сведения об ошибках.")) },
        confirmButton = {
            TextButton(onClick = controller::send, enabled = !busy && !offline) { Text(t("Отправить журнал")) }
        },
        dismissButton = {
            TextButton(onClick = { Actions.clear(crash = true); visible = false }, enabled = !busy) { Text(t("Удалить")) }
        },
    )
}

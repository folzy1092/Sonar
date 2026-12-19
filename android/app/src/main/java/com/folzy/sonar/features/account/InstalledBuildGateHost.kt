package com.folzy.sonar.features.account

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.BuildConfig
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.update.BuildAccessState
import com.folzy.sonar.core.update.UpdateManifest
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Don't mount the protected player, links, or application navigation behind an advisory overlay. */
@Composable
internal fun InstalledBuildGateHost(app: SonarApp, content: @Composable () -> Unit) {
    if (!BuildConfig.SONAR_INSTALLED_BUILD_GATE) { content(); return }
    val gate = app.installedBuild
    val state by gate.state.collectAsState()
    if ((state is BuildAccessState.Public || state is BuildAccessState.Private) && gate.permits()) { content(); return }
    val account by app.accountStore.state.collectAsState()
    val signedIn = account is AccountState.SignedIn
    var signingIn by remember(signedIn) { mutableStateOf(false) }
    if (signingIn && !signedIn) {
        BackHandler { signingIn = false }
        AuthGateScreen(app.accountStore)
        return
    }
    val offline by com.folzy.sonar.core.net.OfflineFlag.state.collectAsState()
    val scope = rememberCoroutineScope()
    val open = LocalUriHandler.current
    Box(Modifier.fillMaxSize().background(Theme.background).safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Column(Modifier.widthIn(max = 520.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(Sp.s5),
            verticalArrangement = Arrangement.spacedBy(Sp.s3), horizontalAlignment = Alignment.CenterHorizontally) {
            val label = when (state) {
                BuildAccessState.Checking -> "Проверяем доступ к этой версии…"
                BuildAccessState.Offline -> "Не удалось подтвердить доступ к этой версии. Проверь подключение."
                else -> "У тебя нет доступа к этой версии Sonar."
            }
            Text(t(label), style = TypeScale.sub.style(), color = Theme.text, textAlign = TextAlign.Center)
            AuthPrimaryButton(t("Повторить"), onClick = app::checkInstalledBuild)
            if (offline) AuthSecondaryButton(t("Выключить офлайн-режим"), onClick = { SonarApp.offline.set(false); app.checkInstalledBuild() })
            if (signedIn) {
                AuthSecondaryButton(t("Сменить аккаунт"), onClick = { scope.launch(Dispatchers.IO) { app.accountStore.logout() } })
            } else {
                AuthSecondaryButton(t("Войти или создать аккаунт"), onClick = { signingIn = true })
            }
            AuthSecondaryButton(t("Скачать обычную версию"), onClick = {
                try { open.openUri(UpdateManifest.DEFAULT_PAGE_URL) } catch (_: IllegalArgumentException) { }
            })
        }
    }
}

package com.folzy.sonar.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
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
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Корень вкладки «Профиль» → настройки (iOS — `ProfileView.swift`: шапка, поиск по настройкам, разделы). Пока здесь аккаунт
// (вход / выход, безопасность, устройства), «Сервисы» и «Отправить журнал»; остальные разделы появятся по этапам вместе
// со своими экранами — пустых пунктов нет.

@Composable
fun SettingsScreen(onOpenServices: () -> Unit, contentPadding: PaddingValues, modifier: Modifier = Modifier) {
    val status by SonarApp.music.status.collectAsState()
    val account = SonarApp.account
    val accountState by account.state.collectAsState()
    var showSignIn by remember { mutableStateOf(false) }
    val direction = LocalLayoutDirection.current
    LazyColumn(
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
            Text(
                text = t("Настройки"),
                style = TypeScale.display.style(),
                color = Theme.text,
                modifier = Modifier.padding(start = Sp.s1, top = Sp.s2),
            )
        }
        item { AccountCard(account, accountState, onSignIn = { showSignIn = true }) }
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
    if (showSignIn) SignInDialog(account, onDismiss = { showSignIn = false })
}

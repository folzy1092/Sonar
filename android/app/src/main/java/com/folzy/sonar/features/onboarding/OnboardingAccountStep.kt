package com.folzy.sonar.features.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.BanInfo
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.account.AuthPrimaryButton
import com.folzy.sonar.features.account.AuthSecondaryButton
import com.folzy.sonar.features.account.AuthStep
import com.folzy.sonar.features.account.BanNotice
import com.folzy.sonar.features.account.LinkLogin
import com.folzy.sonar.features.account.LoginForm
import com.folzy.sonar.features.account.RegisterForm
import com.folzy.sonar.features.home.SonarField
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.launch

// Шаг 1 первого запуска (docs/ONBOARDING.md §2) — порт `OnboardingAccountStep.swift`: знак Sonar полем точек, одна строка о том,
// что это, и два пути — «Создать аккаунт» и «Войти». Формы те же, что в прежних воротах (`LoginForm`, `RegisterForm`, `LinkLogin`
// из `AuthGateScreen.kt`), логика входа в `AccountStore`: регистрация сама ставит в `OnboardingStore` метку «создан здесь».
// Пропустить нельзя; выход один — «Слушать офлайн без входа». Заблокированному приветствие не нужно: сразу срок, причина и вход.

@Composable
fun OnboardingAccountStep(modifier: Modifier = Modifier) {
    val account = SonarApp.account
    var pageName by rememberSaveable { mutableStateOf(AuthStep.Welcome.name) }
    val state by account.state.collectAsState()
    val ban = (state as? AccountState.Banned)?.info
    val page = OnboardingFlowLogic.shownPage(AuthStep.parse(pageName), banned = ban != null)
    // «назад» с формы ведёт на приветствие; заблокированному оно тут же сменится входом
    BackHandler(enabled = page != AuthStep.Welcome && ban == null) { pageName = AuthStep.Welcome.name }

    AnimatedContent(
        targetState = page,
        modifier = modifier.fillMaxSize(),
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        label = "onboarding-account-page",
    ) { shown ->
        if (shown == AuthStep.Welcome) {
            Welcome(go = { pageName = it.name })
        } else {
            AccountForm(shown, banned = ban, go = { pageName = it.name })
        }
    }
}

/** Сверху поле точек на всё свободное место, снизу текст и кнопки под большим пальцем. */
@Composable
private fun Welcome(go: (AuthStep) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        SonarField(active = true, playing = false, color = Theme.accent, modifier = Modifier.weight(1f).fillMaxWidth())
        Column(
            Modifier
                .align(Alignment.CenterHorizontally)
                .widthIn(max = ContentMaxWidth)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Sp.s5)
                .padding(bottom = Sp.s4),
            verticalArrangement = Arrangement.spacedBy(Sp.s3),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text("Sonar", style = TypeScale.display.style(), color = Theme.text, textAlign = TextAlign.Center)
            Text(
                t("Один плеер для SoundCloud, Яндекс Музыки, Spotify и YouTube Music."),
                style = TypeScale.body.style(),
                color = Theme.textSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = Sp.s3),
            )
            ConnectionStatus()
            AuthPrimaryButton(t("Создать аккаунт"), onClick = { go(AuthStep.Register) })
            AuthSecondaryButton(t("Войти"), onClick = { go(AuthStep.Login) })
            OnboardingTextLink(
                t("Войти через Telegram"),
                onClick = { go(AuthStep.Link) },
                modifier = Modifier.fillMaxWidth(),
                icon = R.drawable.ic_telegram_fill,
            )
            OnboardingTextLink(t("Слушать офлайн без входа"), onClick = ::listenOffline, modifier = Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun ConnectionStatus() {
    val account = SonarApp.account
    val reachable by account.reachable.collectAsState()
    val checked by account.healthChecked.collectAsState()
    val checking by account.healthChecking.collectAsState()
    val hint by account.healthHint.collectAsState()
    val scope = rememberCoroutineScope()
    var retrying by remember { mutableStateOf(false) }
    if (!reachable) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            val status = if (retrying || checking) "Проверяю…" else if (checked) hint?.takeIf { it.isNotBlank() } ?: "Сервер Sonar сейчас недоступен. Войти можно, когда он ответит." else null
            if (status != null) Text(t(status), style = TypeScale.small.style(), color = Theme.textSecondary, textAlign = TextAlign.Center)
            if (!retrying && !checking) OnboardingTextLink(t("Повторить"), onClick = {
                retrying = true
                scope.launch {
                    try { account.checkServer(detailed = true) } finally { retrying = false }
                }
            }, modifier = Modifier.fillMaxWidth())
        }
    }
}

/** Вход, регистрация или вход через Telegram: заголовок слева, под ним форма из прежних ворот. */
@Composable
private fun AccountForm(page: AuthStep, banned: BanInfo?, go: (AuthStep) -> Unit) {
    val back = { go(AuthStep.Welcome) }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = ContentMaxWidth)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Sp.s5)
                .padding(top = StepTop, bottom = Sp.s6),
            verticalArrangement = Arrangement.spacedBy(Sp.s5),
        ) {
            banned?.let { BanNotice(it) }
            Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                Text(t(page.title), style = TypeScale.display.style(), color = Theme.text)
                Text(t(page.subtitle), style = TypeScale.body.style(), color = Theme.textSecondary)
            }
            ConnectionStatus()
            when (page) {
                AuthStep.Login -> LoginForm(SonarApp.account, back = back.takeIf { banned == null }, register = { go(AuthStep.Register) }, banned = banned != null)
                AuthStep.Register -> RegisterForm(SonarApp.account, back = back, banned = banned != null)
                AuthStep.Link -> LinkLogin(SonarApp.account, back = back)
                AuthStep.Welcome -> Unit
            }
            if (banned == null) {
                OnboardingTextLink(t("Слушать офлайн без входа"), onClick = ::listenOffline, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

package com.folzy.sonar.features.account

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.AccountStore
import com.folzy.sonar.core.account.AuthLink
import com.folzy.sonar.core.account.AuthLinkPoll
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Ворота входа — порт `ios/Sonar/Features/Account/AuthGateView.swift`: пока сервер включён, отвечает, а входа нет
// (`AccountStore.gateRequired`), `RootScreen` закрывает приложение этим экраном. Шаги: приветствие → вход / регистрация /
// вход быстрой ссылкой (бот Telegram или устройство, где уже вошли). Заблокированному — плашка со сроком и причиной.
// Логика шагов, проверок и текстов — `AuthGateLogic.kt` (проверяется без Compose); поля и кнопки — `AuthGateParts.kt`.
// Вход сделан — `AccountStore` обновляет `gateRequired`, экран уходит сам.

private const val CONTENT_MAX_WIDTH = 520
private const val LINK_TICK_MS = 1_000L
private val LogoSize = 72.dp
private val LinkCardRadius = 18.dp

@Composable
fun AuthGateScreen(account: AccountStore, modifier: Modifier = Modifier) {
    var stepName by rememberSaveable { mutableStateOf(AuthStep.Welcome.name) }
    val step = AuthStep.parse(stepName)
    val state by account.state.collectAsState()
    val ban = (state as? AccountState.Banned)?.info
    BackHandler(enabled = step != AuthStep.Welcome) { stepName = AuthStep.Welcome.name }

    Box(modifier.fillMaxSize().background(Theme.background).safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
        Column(
            Modifier
                .widthIn(max = CONTENT_MAX_WIDTH.dp)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Sp.s5)
                .padding(top = Sp.s7, bottom = Sp.s6),
            verticalArrangement = Arrangement.spacedBy(Sp.s5),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Header(step)
            if (ban != null) BanNotice(ban)
            when (step) {
                AuthStep.Welcome -> Welcome(go = { stepName = it.name })
                AuthStep.Login -> LoginForm(account, back = { stepName = AuthStep.Welcome.name }, register = { stepName = AuthStep.Register.name }, banned = ban != null)
                AuthStep.Register -> RegisterForm(account, back = { stepName = AuthStep.Welcome.name }, banned = ban != null)
                AuthStep.Link -> LinkLogin(account, back = { stepName = AuthStep.Welcome.name })
            }
        }
    }
}

@Composable
private fun Header(step: AuthStep) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Icon(painterResource(R.drawable.ic_logo_fill), contentDescription = null, tint = Theme.accent, modifier = Modifier.size(LogoSize))
        Text(if (step == AuthStep.Welcome) step.title else t(step.title), style = TypeScale.display.style(), color = Theme.text, textAlign = TextAlign.Center)
        Text(t(step.subtitle), style = TypeScale.small.style(), color = Theme.textSecondary, textAlign = TextAlign.Center)
    }
}

@Composable
private fun Welcome(go: (AuthStep) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s3), horizontalAlignment = Alignment.CenterHorizontally) {
        AuthPrimaryButton(t("Войти"), onClick = { go(AuthStep.Login) })
        AuthSecondaryButton(t("Создать аккаунт"), onClick = { go(AuthStep.Register) })
        AuthSecondaryButton(t("Войти через Telegram"), onClick = { go(AuthStep.Link) }, icon = R.drawable.ic_telegram_fill)
        Text(
            t("Почты нет: вход — логин и пароль или Telegram."),
            style = TypeScale.meta.style(),
            color = Theme.textTertiary,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = Sp.s2),
        )
    }
}

/** Вход или регистрация в фоне: `vault.save` пишет в Keystore (диск), потому не на главном потоке. Ошибку — текстом, не падаем. */
private suspend fun submitAccount(
    work: suspend () -> Unit,
    onFailure: (String) -> Unit,
) {
    try {
        withContext(Dispatchers.IO) { work() }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        onFailure(AuthGateText.errorText(error))
    }
}

@Composable
internal fun LoginForm(account: AccountStore, back: (() -> Unit)?, register: () -> Unit, banned: Boolean) {
    var fields by remember { mutableStateOf(LoginFields()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val passwordFocus = remember { FocusRequester() }
    val loginFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val ready = fields.ready(busy)

    fun submit() {
        if (!fields.ready(busy)) return
        busy = true
        error = null
        val sent = fields
        scope.launch {
            submitAccount(
                work = { account.login(sent.login, sent.password) },
                onFailure = {
                    error = it
                    fields = fields.copy(password = "")
                    passwordFocus.requestFocus()
                },
            )
            busy = false
        }
    }
    LaunchedEffect(Unit) { loginFocus.requestFocus() }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s4)) {
        AccountField(
            title = t("Логин"), value = fields.login, onValueChange = { fields = fields.copy(login = it) },
            enabled = !busy, focusRequester = loginFocus, onImeAction = { passwordFocus.requestFocus() },
        )
        AccountField(
            title = t("Пароль"), value = fields.password, onValueChange = { fields = fields.copy(password = it) },
            secure = true, enabled = !busy, focusRequester = passwordFocus, imeAction = ImeAction.Done, onImeAction = ::submit,
        )
        // при блокировке причину уже показывает плашка сверху
        error?.takeIf { !banned }?.let { AuthError(it) }
        AuthPrimaryButton(if (busy) t("Вхожу…") else t("Войти"), onClick = ::submit, enabled = ready, busy = busy)
        // заблокированному «Назад» не даём (`back == nil` на iPhone): ссылка «Создать аккаунт» остаётся справа
        Row(Modifier.fillMaxWidth(), horizontalArrangement = if (back == null) Arrangement.End else Arrangement.SpaceBetween) {
            back?.let { AuthTextLink(t("навигация::Назад"), onClick = it) }
            AuthTextLink(t("Создать аккаунт"), onClick = register)
        }
    }
}

@Composable
internal fun RegisterForm(account: AccountStore, back: () -> Unit, banned: Boolean) {
    var fields by remember { mutableStateOf(RegisterFields()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // ошибки поля — после ухода с него (не на каждой букве); при нажатии кнопки — у всех
    var touched by remember { mutableStateOf(emptySet<Int>()) }
    val loginFocus = remember { FocusRequester() }
    val passwordFocus = remember { FocusRequester() }
    val repeatFocus = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    val ready = fields.ready(busy)

    fun submit() {
        touched = setOf(0, 1, 2)
        if (!fields.ready(busy)) return
        busy = true
        error = null
        val sent = fields
        scope.launch {
            submitAccount(work = { account.register(sent.login, sent.password) }, onFailure = { error = it })
            busy = false
        }
    }
    LaunchedEffect(Unit) { loginFocus.requestFocus() }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s4)) {
        AccountField(
            title = t("Логин"), value = fields.login,
            onValueChange = {
                fields = fields.copy(login = it)
                error = null
            },
            enabled = !busy, focusRequester = loginFocus, onImeAction = { passwordFocus.requestFocus() },
            problem = if (0 in touched && fields.login.isNotEmpty()) fields.loginProblem?.let { t(it) } else null,
            onBlur = { touched = touched + 0 },
        )
        AccountField(
            title = t("Пароль"), value = fields.password, onValueChange = { fields = fields.copy(password = it) },
            secure = true, enabled = !busy, focusRequester = passwordFocus, onImeAction = { repeatFocus.requestFocus() },
            problem = if (1 in touched && fields.password.isNotEmpty()) fields.passwordProblem?.let { t(it) } else null,
            onBlur = { touched = touched + 1 },
        )
        AccountField(
            title = t("Пароль ещё раз"), value = fields.repeat, onValueChange = { fields = fields.copy(repeat = it) },
            secure = true, enabled = !busy, focusRequester = repeatFocus, imeAction = ImeAction.Done, onImeAction = ::submit,
            problem = if (2 in touched && fields.repeat.isNotEmpty()) fields.repeatProblem?.let { t(it) } else null,
            onBlur = { touched = touched + 2 },
        )
        error?.takeIf { !banned }?.let { AuthError(it) }
        AuthPrimaryButton(if (busy) t("Создаю…") else t("Создать аккаунт"), onClick = ::submit, enabled = ready, busy = busy)
        AuthTextLink(t("навигация::Назад"), onClick = back, modifier = Modifier.align(Alignment.Start))
    }
}

/**
 * Вход быстрой ссылкой: бот открывается сам (там остаётся нажать «Разрешить»), ниже — кнопка на случай, если не открылся,
 * адрес ссылки для устройства, где уже вошли, и отсчёт 5 минут. Подтвердили — [AccountStore.waitForLink] входит сам.
 */
@Composable
internal fun LinkLogin(account: AccountStore, back: () -> Unit) {
    var link by remember { mutableStateOf<AuthLink?>(null) }
    var outcome by remember { mutableStateOf<AuthLinkPoll.Status?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    val context = LocalContext.current

    LaunchedEffect(attempt) {
        link = null
        outcome = null
        error = null
        try {
            // `createLoginLink` читает id устройства, `waitForLink` при подтверждении пишет сессию — оба в Keystore, не на главном потоке
            val fresh = withContext(Dispatchers.IO) { account.createLoginLink() }
            link = fresh
            openExternal(context, fresh.telegramUrl)
            outcome = withContext(Dispatchers.IO) { account.waitForLink(fresh) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = AuthGateText.errorText(failure)
        }
    }
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(LINK_TICK_MS)
            value = System.currentTimeMillis()
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s4), horizontalAlignment = Alignment.CenterHorizontally) {
        when (val view = LinkLogic.view(link, outcome, error, now)) {
            LinkView.Loading -> CircularProgressIndicator(Modifier.padding(vertical = Sp.s6).size(28.dp), color = Theme.textSecondary, strokeWidth = 2.dp)
            is LinkView.Failed -> {
                AuthError(view.text)
                AuthSecondaryButton(t("Попробовать снова"), onClick = { attempt++ })
            }
            LinkView.Rejected -> LinkEnded(t("Вход отклонён")) { attempt++ }
            LinkView.Expired -> LinkEnded(t("Ссылка истекла")) { attempt++ }
            is LinkView.Waiting -> LinkWaiting(view, context)
        }
        AuthTextLink(t("навигация::Назад"), onClick = back)
    }
}

@Composable
private fun LinkEnded(title: String, newLink: () -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s3), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = TypeScale.sub.style(), color = Theme.text)
        AuthSecondaryButton(t("Новая ссылка"), onClick = newLink)
    }
}

@Composable
private fun LinkWaiting(view: LinkView.Waiting, context: android.content.Context) {
    var copied by remember(view.link.code) { mutableStateOf(false) }
    val shape = RoundedCornerShape(LinkCardRadius)
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Sp.s4)) {
        AuthPrimaryButton(t("Открыть в Telegram"), onClick = { openExternal(context, view.link.telegramUrl) })
        Column(
            Modifier
                .fillMaxWidth()
                .background(Theme.card, shape)
                .border(BorderStroke(1.dp, Theme.line), shape)
                .padding(Sp.s4),
            verticalArrangement = Arrangement.spacedBy(Sp.s3),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                t("Или открой ссылку на устройстве, где ты уже вошёл в Sonar"),
                style = TypeScale.small.style(), color = Theme.textSecondary, textAlign = TextAlign.Center,
            )
            Text(LinkLogic.copyText(view.link), style = TypeScale.small.style(FontWeight.Medium, mono = true), color = Theme.text, textAlign = TextAlign.Center)
            AuthSecondaryButton(
                title = if (copied) t("Скопировано") else t("Скопировать ссылку"),
                onClick = {
                    copyToClipboard(context, LinkLogic.copyText(view.link))
                    copied = true
                },
                icon = if (copied) R.drawable.ic_check else R.drawable.ic_copy,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(Modifier.size(16.dp), color = Theme.textSecondary, strokeWidth = 2.dp)
            Text(
                t("Жду подтверждения · ещё {time}", mapOf("time" to view.remaining)),
                style = TypeScale.small.style(mono = true), color = Theme.textSecondary,
                modifier = Modifier.padding(start = Sp.s2),
            )
        }
    }
}

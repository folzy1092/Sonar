package com.folzy.sonar.features.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.sync.SyncEngine
import com.folzy.sonar.core.sync.SyncStatus
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.folzy.sonar.R
import com.folzy.sonar.core.account.AccountState
import com.folzy.sonar.core.account.AccountStore
import com.folzy.sonar.core.account.AccountUser
import com.folzy.sonar.core.account.ApiError
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.account.AccountField
import com.folzy.sonar.features.account.AuthGateScreen
import com.folzy.sonar.features.account.AuthPrimaryButton
import com.folzy.sonar.features.account.AuthSecondaryButton
import com.folzy.sonar.features.account.BanNotice
import com.folzy.sonar.features.account.openExternal
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// Аккаунт в настройках — порт `GeneralSettingsView` (кнопка входа и выход), `AccountSecurityView` (пароль, Telegram) и
// `DevicesView` iPhone (устройства — `AccountDevices.kt`). Логика и тексты — `AccountSettingsLogic.kt`. Вход — тот же
// `AuthGateScreen`, что и ворота, только листом на весь экран: закрывается сам, когда вход сделан. Выход, отвязка Telegram и
// завершение чужой сессии — через подтверждение с названием действия на кнопке.

private val InfoRowHeight = 58.dp
private val IconSide = 24.dp
private val SpinnerSide = 18.dp
private val CloseTap = 48.dp
private val FormGap = Sp.s3

/** Карточка аккаунта: вошёл — логин и «Выйти из аккаунта», не вошёл — «Войти или создать аккаунт». */
@Composable
internal fun AccountCard(account: AccountStore, state: AccountState, onSignIn: () -> Unit, tint: Color? = null) {
    val scope = rememberCoroutineScope()
    var confirmLogout by remember { mutableStateOf(false) }
    val healthHint by account.healthHint.collectAsState()
    var checking by remember { mutableStateOf(false) }
    healthHint?.let { key ->
        SettingsSection(title = null, footer = t(key)) {
            ActionRow(title = t("Повторить"), enabled = !checking, busy = checking, onClick = {
                if (!checking) {
                    checking = true
                    scope.launch { try { account.checkServer(detailed = true) } finally { checking = false } }
                }
            })
        }
    }
    when (state) {
        is AccountState.SignedIn -> SettingsSection(title = t("Аккаунт Sonar")) {
            InfoRow(
                icon = R.drawable.ic_user,
                title = AccountSettingsText.accountTitle(state.user),
                subtitle = AccountSettingsText.accountSubtitle(state.user),
                value = AccountSettingsText.accountNumber(state.user),
                tint = tint,
            )
            RowDivider()
            ActionRow(title = t("Выйти из аккаунта"), color = Theme.danger, onClick = { confirmLogout = true })
        }
        AccountState.ServerOff -> HintCard(R.drawable.ic_cloud_off, t(ApiError.SERVER_SETTINGS_HINT))
        else -> Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            if (state is AccountState.Banned) BanNotice(state.info)
            SettingsSection(title = t("Аккаунт Sonar"), footer = t("Лайки, плейлисты и настройки на всех твоих устройствах")) {
                val signingIn = state is AccountState.SigningIn
                ActionRow(title = t("Войти или создать аккаунт"), onClick = onSignIn, enabled = !signingIn, busy = signingIn)
            }
        }
    }
    if (state is AccountState.SignedIn) AccountSync()
    if (confirmLogout) {
        ConfirmDialog(
            title = t("Выйти из аккаунта?"),
            message = t("Придётся авторизоваться заново. Музыка и скачанное на телефоне останутся."),
            confirm = t("Выйти"),
            onConfirm = {
                confirmLogout = false
                scope.launch { account.logout() }
            },
            onDismiss = { confirmLogout = false },
        )
    }
}

/** Вход листом: тот же экран, что у ворот. Закрывается кнопкой, «Назад» или сам — когда вход сделан. */
@Composable
internal fun SignInDialog(account: AccountStore, onDismiss: () -> Unit) {
    val state by account.state.collectAsState()
    LaunchedEffect(state) { if (state is AccountState.SignedIn) onDismiss() }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize()) {
            AuthGateScreen(account)
            Box(
                Modifier.align(Alignment.TopEnd).size(CloseTap).pressable(scale = 0.9f, onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = t("Закрыть"), tint = Theme.textSecondary, modifier = Modifier.size(IconSide))
            }
        }
    }
}

/** «Безопасность»: пароль и привязанный Telegram (для вошедшего). Профиль обновляем при открытии — пароль могли сменить на другом устройстве. */
@Composable
internal fun SecuritySections(account: AccountStore, user: AccountUser) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf(false) }
    var old by remember { mutableStateOf("") }
    var new by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var linking by remember { mutableStateOf(false) }
    var linkRun by remember { mutableIntStateOf(0) }
    var confirmUnlink by remember { mutableStateOf(false) }
    val form = PasswordForm(old = old, new = new, repeat = repeat, hasPassword = user.hasPassword)

    LaunchedEffect(Unit) {
        try {
            account.refreshMe()
        } catch (_: ApiError) {
            // нет сети — остаётся профиль с диска
        }
    }
    // привязка Telegram: ждём подтверждения в боте; «Отмена» меняет `linkRun` — прежний ожидатель отменяется, уход с экрана — тоже
    LaunchedEffect(linkRun) {
        if (!linking) return@LaunchedEffect
        try {
            if (account.linkTelegram { openExternal(context, it) }) notice = t("Telegram привязан") else error = t(AccountSettingsText.LINK_EXPIRED)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = AccountSettingsText.errorText(failure)
        } finally {
            linking = false
        }
    }

    fun closeForm() {
        editing = false
        old = ""
        new = ""
        repeat = ""
    }

    fun savePassword() {
        busy = true
        error = null
        notice = null
        scope.launch {
            try {
                account.changePassword(form.oldForRequest, form.new)
                closeForm()
                notice = t("Пароль сохранён")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                error = AccountSettingsText.errorText(failure)
            } finally {
                busy = false
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(Sp.s5)) {
        SettingsSection(title = t("Пароль"), footer = AccountSettingsText.passwordFooter(user)?.let { t(it) }) {
            if (editing) {
                PasswordFormFields(form, busy, onOld = { old = it }, onNew = { new = it }, onRepeat = { repeat = it }, onCancel = ::closeForm, onSave = ::savePassword)
            } else {
                LinkRow(R.drawable.ic_lock, t(AccountSettingsText.passwordButton(user)), value = null, onClick = {
                    notice = null
                    editing = true
                })
            }
        }
        SettingsSection(title = "Telegram", footer = telegramFooter(user, linking)) {
            val telegram = user.telegram
            when {
                telegram != null -> {
                    InfoRow(R.drawable.ic_telegram, t(AccountSettingsText.telegramTitle(telegram)), t("Быстрый вход на новых устройствах"), value = null)
                    RowDivider()
                    ActionRow(
                        title = t("Отвязать Telegram"),
                        color = Theme.danger,
                        enabled = AccountSettingsText.canUnlinkTelegram(user, busy),
                        onClick = { confirmUnlink = true },
                    )
                }
                linking -> LinkingRow(onCancel = {
                    linking = false
                    linkRun += 1
                })
                else -> LinkRow(R.drawable.ic_telegram, t("Привязать Telegram"), value = null, onClick = {
                    error = null
                    notice = null
                    linking = true
                    linkRun += 1
                })
            }
        }
        error?.let { StatusLine(it, Theme.danger) }
        notice?.let { StatusLine(it, Theme.success) }
    }
    if (confirmUnlink) {
        ConfirmDialog(
            title = t("Отвязать Telegram?"),
            message = t("Входить можно будет только логином и паролем."),
            confirm = t("Отвязать"),
            onConfirm = {
                confirmUnlink = false
                busy = true
                scope.launch {
                    try {
                        account.unlinkTelegram()
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        error = AccountSettingsText.errorText(failure)
                    } finally {
                        busy = false
                    }
                }
            },
            onDismiss = { confirmUnlink = false },
        )
    }
}

private fun telegramFooter(user: AccountUser, linking: Boolean): String? {
    AccountSettingsText.telegramFooter(user)?.let { return t(it) }
    return if (user.telegram == null && !linking) t("Откроется бот @SonarMusicApp") else null
}

@Composable
private fun PasswordFormFields(
    form: PasswordForm,
    busy: Boolean,
    onOld: (String) -> Unit,
    onNew: (String) -> Unit,
    onRepeat: (String) -> Unit,
    onCancel: () -> Unit,
    onSave: () -> Unit,
) {
    Column(Modifier.padding(Sp.s4), verticalArrangement = Arrangement.spacedBy(FormGap)) {
        if (form.hasPassword) AccountField(t("Текущий пароль"), form.old, onOld, secure = true, enabled = !busy)
        AccountField(t("Новый пароль"), form.new, onNew, secure = true, enabled = !busy, problem = form.newProblem?.let { t(it) })
        AccountField(t("Пароль ещё раз"), form.repeat, onRepeat, secure = true, enabled = !busy, problem = form.repeatProblem?.let { t(it) })
        Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            AuthSecondaryButton(t("Отмена"), onClick = onCancel, modifier = Modifier.weight(1f))
            AuthPrimaryButton(
                title = if (busy) t("Сохраняю…") else t("Сохранить"),
                onClick = onSave,
                enabled = form.canSave(busy),
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun LinkingRow(onCancel: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        CircularProgressIndicator(color = Theme.textSecondary, strokeWidth = 2.dp, modifier = Modifier.size(SpinnerSide))
        Text(t("Подтверди привязку в боте @SonarMusicApp"), style = TypeScale.small.style(), color = Theme.textSecondary, modifier = Modifier.weight(1f))
        Text(
            t("Отмена"),
            style = TypeScale.small.style(FontWeight.SemiBold),
            color = Theme.danger,
            modifier = Modifier.pressable(scale = 0.95f, onClick = onCancel).padding(Sp.s2),
        )
    }
}

/** Строка без перехода: значок, название, подпись и значение справа (`SystemRow` iPhone). */
@Composable
internal fun InfoRow(icon: Int, title: String, subtitle: String?, value: String?, modifier: Modifier = Modifier, tint: Color? = null) {
    Row(
        modifier.fillMaxWidth().heightIn(min = InfoRowHeight).padding(horizontal = Sp.s4, vertical = Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s4),
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = tint ?: Theme.textSecondary, modifier = Modifier.size(IconSide))
        Column(Modifier.weight(1f)) {
            Text(title, style = TypeScale.body.style(), color = tint ?: Theme.text, maxLines = 1)
            if (subtitle != null) Text(subtitle, style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 1)
        }
        if (value != null) {
            Text(value, style = TypeScale.small.style().copy(fontFamily = FontFamily.Monospace), color = Theme.textTertiary, maxLines = 1)
        }
    }
}

/** Строка состояния под разделом: ошибка красным, «сохранено» зелёным. */
@Composable
internal fun StatusLine(text: String, color: Color, modifier: Modifier = Modifier) {
    Text(text, style = TypeScale.small.style(), color = color, modifier = modifier.fillMaxWidth().padding(horizontal = Sp.s1))
}

/** Подтверждение: название действия — на кнопке (красной), «Отмена» — рядом. */
@Composable
internal fun ConfirmDialog(title: String, message: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Theme.raised,
        titleContentColor = Theme.text,
        textContentColor = Theme.textSecondary,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirm, color = Theme.danger) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(t("Отмена"), color = Theme.accent) } },
    )
}


@Composable
private fun AccountSync() {
    val sync = SonarApp.sync
    val state by sync.status.collectAsState()
    val offline by SonarApp.offline.state.collectAsState()
    val scope = rememberCoroutineScope()
    LaunchedEffect(sync) { kotlinx.coroutines.withContext(Dispatchers.IO) { sync.refreshPending() } }
    AccountSyncRows(state, offline) { group ->
        scope.launch(Dispatchers.IO) {
            if (group == null) sync.syncNow() else sync.retry(group)
        }
    }
}

@Composable
internal fun AccountSyncRows(state: SyncStatus, offline: Boolean, send: (SyncEngine.PendingGroup?) -> Unit) {
    val last = state.lastSyncAt?.let {
        val date = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        t("Синхронизировано {date}", mapOf("date" to date.format(java.util.Date(it))))
    } ?: t("Ещё не синхронизировались")
    val detail = when {
        offline -> t("Нет сети")
        state.syncing -> t("Синхронизирую…")
        state.lastError != null -> t("Не удалось синхронизировать. Попробуй ещё раз.")
        else -> null
    }
    val ready = !offline && !state.syncing
    SettingsSection(title = t("Синхронизация")) {
        InfoRow(R.drawable.ic_cloud_sync, last, detail, value = null)
        if (state.libraryPending > 0) {
            RowDivider()
            if (state.target == null) InfoRow(R.drawable.ic_storage, t("Медиатека"), state.libraryPending.toString())
            else ActionRow(t("Повторить синхронизацию медиатеки") + " · " + state.libraryPending,
                onClick = { send(SyncEngine.PendingGroup.Library) }, enabled = ready)
        }
        if (state.playsPending > 0 && (state.target == null || state.target == "server")) {
            RowDivider()
            if (state.target == null) InfoRow(R.drawable.ic_cloud_sync, t("Прослушивания"), state.playsPending.toString())
            else ActionRow(t("Повторить синхронизацию прослушиваний") + " · " + state.playsPending,
                onClick = { send(SyncEngine.PendingGroup.Plays) }, enabled = ready)
        }
        RowDivider()
        ActionRow(t("Синхронизировать"), onClick = { send(null) },
            enabled = ready, busy = state.syncing)
    }
}

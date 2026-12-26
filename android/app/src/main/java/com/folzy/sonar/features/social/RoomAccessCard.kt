package com.folzy.sonar.features.social

import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.input.ImeAction
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.rooms.RoomAccess
import com.folzy.sonar.core.rooms.RoomLive
import com.folzy.sonar.core.rooms.validRoomPassword
import com.folzy.sonar.features.account.AccountField
import com.folzy.sonar.features.settings.SettingsSection
import com.folzy.sonar.ui.components.ConfirmDialog
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject

@Composable
internal fun RoomPasswordDialog(
    title: String,
    confirm: String,
    busy: Boolean,
    dismiss: () -> Unit,
    send: (String) -> Unit,
) {
    var value by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    val ready = !busy && validRoomPassword(value)
    fun submit() {
        if (!ready || !validRoomPassword(value)) return
        val entered = value
        value = ""
        send(entered)
    }
    LaunchedEffect(busy) { if (!busy) focus.requestFocus() }
    AlertDialog(
        onDismissRequest = { if (!busy) dismiss() },
        containerColor = Theme.raisedHigh,
        text = {
            AccountField(
                title = title, value = value, onValueChange = { value = it },
                problem = if (value.isNotEmpty() && !validRoomPassword(value)) t("От 1 до 128 символов") else null,
                enabled = !busy, secure = true, imeAction = ImeAction.Done, onImeAction = ::submit, focusRequester = focus,
            )
        },
        dismissButton = { DialogButton(t("Отмена"), dismiss, enabled = !busy) },
        confirmButton = { DialogButton(confirm, ::submit, enabled = ready) },
    )
}

@Composable
internal fun HostAccessCard(live: RoomLive, id: String, session: Long) = key(id, session) {
    val scope = rememberCoroutineScope()
    var access by remember { mutableStateOf<RoomAccess?>(null) }
    var busy by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf(false) }
    var remove by remember { mutableStateOf(false) }

    fun refresh(body: JsonObject? = null) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                val result = live.access(id, session, body)
                access = if (body != null && result == null) live.access(id, session) else result
            } finally {
                busy = false
            }
        }
    }

    LaunchedEffect(Unit) { refresh() }
    val current = access
    SettingsSection(title = t("Вход в комнату"), footer = null) {
        if (current == null) {
            if (busy) LoadingNote() else {
                RoomInfoRow(t("Настройки входа недоступны"), icon = R.drawable.ic_lock)
                RoomActionRow(R.drawable.ic_refresh, t("Повторить"), { refresh() })
            }
        } else {
            val status = if (current.paused) t("Вход приостановлен") else t("Вход по приглашению")
            val protection = if (current.passwordRequired) t("С паролем") else t("Без пароля")
            RoomInfoRow("$status · $protection", icon = R.drawable.ic_lock)
            RoomActionRow(if (current.paused) R.drawable.ic_play else R.drawable.ic_pause,
                if (current.paused) t("Возобновить вход") else t("Приостановить вход"),
                { refresh(current.pause(!current.paused)) }, enabled = !busy)
            RoomActionRow(R.drawable.ic_lock, if (current.passwordRequired) t("Сменить пароль") else t("Установить пароль"),
                { password = true }, enabled = !busy)
            if (current.passwordRequired) {
                RoomActionRow(R.drawable.ic_trash, t("Убрать пароль"), { remove = true }, enabled = !busy, tint = Theme.danger)
            }
            if (password) RoomPasswordDialog(t("Новый пароль"), t("Сохранить"), busy, { password = false }) {
                password = false
                refresh(current.password(it))
            }
            if (remove) ConfirmDialog(
                title = t("Убрать пароль комнаты?"), message = t("Для входа хватит приглашения."),
                confirmLabel = t("Убрать пароль"), destructive = true,
                onConfirm = { remove = false; refresh(current.password(null)) },
                onDismiss = { remove = false },
            )
        }
    }
}

package com.folzy.sonar.features.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.account.AccountDevice
import com.folzy.sonar.core.account.AccountStore
import com.folzy.sonar.core.account.DevicePlatform
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// Устройства, где вошёл, — порт `ios/Sonar/Features/Account/DevicesView.swift`: «Это устройство» и «Другие устройства»,
// тап по строке — переименовать или выйти на устройстве (с подтверждением). Выходить на **других** можно, только если своя
// сессия старше 24 часов (правило сервера) — до этого кнопка погашена с пояснением. Тексты и правила — `AccountSettingsLogic.kt`.

private val IconBox = 40.dp
private val IconBoxRadius = 12.dp
private val IconSide = 24.dp
private val LoadingHeight = 96.dp
private val NameFieldHeight = 48.dp
private const val ICON_BOX_ALPHA = 0.8f

@Composable
internal fun DevicesSections(account: AccountStore) {
    val devices by account.devices.collectAsState()
    val generation by account.ownerGeneration.collectAsState()
    val scope = rememberCoroutineScope()
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<AccountDevice?>(null) }
    var renaming by remember { mutableStateOf<AccountDevice?>(null) }
    var newName by remember { mutableStateOf("") }
    var revoking by remember { mutableStateOf<AccountDevice?>(null) }

    suspend fun load() {
        try {
            account.loadDevices()
            error = null
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (failure: Exception) {
            error = AccountSettingsText.errorText(failure)
        } finally {
            loading = false
        }
    }
    LaunchedEffect(generation) { load() }

    val canRevokeOthers = account.canRevokeOthers()
    val (current, others) = DeviceText.split(devices)
    val now = remember(devices) { System.currentTimeMillis() }

    Column(verticalArrangement = Arrangement.spacedBy(Sp.s5)) {
        key(generation) { HandoffSection(account, generation, others) }
        when {
            loading && devices.isEmpty() -> SettingsSection(title = t("Устройства")) {
                Box(Modifier.fillMaxWidth().height(LoadingHeight), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Theme.textSecondary, strokeWidth = 2.dp, modifier = Modifier.size(IconSide))
                }
            }
            devices.isEmpty() -> SettingsSection(title = t("Устройства")) {
                error?.let { Text(it, style = TypeScale.small.style(), color = Theme.danger, modifier = Modifier.padding(Sp.s4)) }
                ActionRow(title = t("Попробовать снова"), onClick = {
                    loading = true
                    scope.launch { load() }
                })
            }
            else -> {
                current?.let { device ->
                    SettingsSection(title = t("Это устройство")) { DeviceRow(device, now) { selected = device } }
                }
                if (others.isNotEmpty()) {
                    SettingsSection(title = t("Другие устройства"), footer = DeviceText.othersFooter(canRevokeOthers)?.let { t(it) }) {
                        others.forEachIndexed { index, device ->
                            if (index > 0) RowDivider()
                            DeviceRow(device, now) { selected = device }
                        }
                    }
                }
                error?.let { StatusLine(it, Theme.danger) }
            }
        }
    }

    selected?.let { device ->
        val allowed = DeviceText.canRevoke(device, canRevokeOthers)
        val note = DeviceText.revokeNote(device, canRevokeOthers)
        AlertDialog(
            onDismissRequest = { selected = null },
            containerColor = Theme.raised,
            titleContentColor = Theme.text,
            textContentColor = Theme.textSecondary,
            title = { Text(device.name) },
            text = if (note != null) { { Text(t(note)) } } else null,
            confirmButton = {
                TextButton(
                    enabled = allowed,
                    onClick = {
                        selected = null
                        revoking = device
                    },
                ) { Text(t(DeviceText.revokeLabel(device)), color = if (allowed) Theme.danger else Theme.textTertiary) }
            },
            dismissButton = {
                TextButton(onClick = {
                    selected = null
                    newName = device.name
                    renaming = device
                }) { Text(t("Переименовать"), color = Theme.accent) }
            },
        )
    }
    renaming?.let { device ->
        val name = DeviceText.cleanName(newName)
        AlertDialog(
            onDismissRequest = { renaming = null },
            containerColor = Theme.raised,
            titleContentColor = Theme.text,
            title = { Text(t("Название устройства")) },
            text = { NameField(newName, { newName = it }, placeholder = t("Название")) },
            confirmButton = {
                TextButton(
                    enabled = name != null,
                    onClick = {
                        renaming = null
                        if (name != null) scope.launch { guarded(onError = { error = it }) { account.renameDevice(device.id, name) } }
                    },
                ) { Text(t("Сохранить"), color = if (name != null) Theme.accent else Theme.textTertiary) }
            },
            dismissButton = { TextButton(onClick = { renaming = null }) { Text(t("Отмена"), color = Theme.accent) } },
        )
    }
    revoking?.let { device ->
        ConfirmDialog(
            title = DeviceText.revokeTitle(device),
            message = t(DeviceText.revokeMessage(device)),
            confirm = t(DeviceText.revokeLabel(device)),
            onConfirm = {
                revoking = null
                error = null
                scope.launch { guarded(revoke = true, onError = { error = it }) { account.revokeDevice(device.id) } }
            },
            onDismiss = { revoking = null },
        )
    }
}

/** Выполнить действие над устройством; ошибка — готовым текстом в [onError], отмену не глотаем. */
private suspend fun guarded(revoke: Boolean = false, onError: (String) -> Unit, action: suspend () -> Unit) {
    try {
        action()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (failure: Exception) {
        onError(if (revoke) AccountSettingsText.revokeErrorText(failure) else AccountSettingsText.errorText(failure))
    }
}

@Composable
private fun DeviceRow(device: AccountDevice, now: Long, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().pressable(scale = 0.99f, onClick = onClick).padding(horizontal = Sp.s4, vertical = Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
    ) {
        Box(
            Modifier.size(IconBox).clip(RoundedCornerShape(IconBoxRadius)).background(Theme.raised.copy(alpha = ICON_BOX_ALPHA)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(platformIcon(device.platform)),
                contentDescription = null,
                tint = if (device.current) Theme.accent else Theme.textSecondary,
                modifier = Modifier.size(IconSide),
            )
        }
        Column(Modifier.weight(1f)) {
            Text(device.name, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, maxLines = 1)
            Text(
                DeviceText.subtitle(device, now),
                style = TypeScale.small.style(),
                color = if (device.current) Theme.success else Theme.textSecondary,
                maxLines = 1,
            )
        }
        Icon(painterResource(R.drawable.ic_more_h), contentDescription = null, tint = Theme.textTertiary, modifier = Modifier.size(IconSide))
    }
}

private fun platformIcon(platform: DevicePlatform): Int = when (platform) {
    DevicePlatform.Windows, DevicePlatform.MacOS -> R.drawable.ic_computer
    DevicePlatform.Browser -> R.drawable.ic_globe
    DevicePlatform.Ios, DevicePlatform.Android, DevicePlatform.Other -> R.drawable.ic_cellphone
}

/** Поле названия: обычная клавиатура (имя устройства может быть и по-русски — не `FieldRow`, он только латиница). */
@Composable
private fun NameField(value: String, onValueChange: (String) -> Unit, placeholder: String) {
    val style = TypeScale.body.style().copy(color = Theme.text)
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(Theme.accent),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words),
        modifier = Modifier.fillMaxWidth(),
        decorationBox = { inner ->
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(NameFieldHeight)
                    .clip(RoundedCornerShape(IconBoxRadius))
                    .background(Theme.background)
                    .padding(horizontal = Sp.s3),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) Text(placeholder, style = style.copy(color = Theme.textTertiary))
                inner()
            }
        },
    )
}

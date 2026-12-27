package com.folzy.sonar.features.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.R
import com.folzy.sonar.core.account.ApiKeyInfo
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Explicit opt-in; the directory/search never reads a key. No key in logs, saved state or navigation. */
@Composable
internal fun IntegrationKeySection(generation: Long) {
    val account = SonarApp.account
    val offline by OfflineFlag.state.collectAsState()
    if (offline) {
        HintCard(R.drawable.ic_cloud_off, t("Нет доступа к сети: включён офлайн-режим"))
        return
    }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<ApiKeyInfo?>(null) }
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var copied by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<KeyAction?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    fun current() = generation == account.ownerGeneration.value && !OfflineFlag.isOn
    LaunchedEffect(attempt) {
        if (!current()) return@LaunchedEffect
        info = null
        busy = true
        failed = false
        try {
            val result = account.integrationKeyForOwner("GET", generation)
            if (current()) info = result
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { if (current()) failed = true }
        finally { if (current()) busy = false }
    }
    fun change(action: KeyAction) {
        if (!current() || busy || failed || info == null) return
        busy = true
        copied = false
        scope.launch {
            if (!current()) return@launch
            try {
                val result = account.integrationKeyForOwner(if (action == KeyAction.Delete) "DELETE" else "POST", generation)
                if (current()) info = result
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { if (current()) { info = null; failed = true } }
            finally { if (current()) busy = false }
        }
    }
    val secret = info?.key
    SettingsSection(t("Ключ API"), footer = t("Ключ и адрес как пароль: не показывай их другим.")) {
        when {
            failed -> ActionRow(t("Повторить"), onClick = { attempt++ })
            busy || info == null -> ActionRow(t("Проверяю…"), {}, enabled = false, busy = true)
            secret.isNullOrBlank() -> ActionRow(t("Создать ключ"), onClick = { confirm = KeyAction.Create })
            else -> {
                ActionRow(t(if (copied) "Ключ скопирован" else "Скопировать ключ"), onClick = {
                    if (current()) account.withCurrentOwner(generation) {
                        val clip = ClipData.newPlainText("Sonar", secret).apply {
                            description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                        }
                        val manager = context.getSystemService(ClipboardManager::class.java)
                        copied = manager != null && runCatching { manager.setPrimaryClip(clip) }.isSuccess
                    }
                })
                RowDivider()
                ActionRow(t("Перевыпустить ключ"), onClick = { confirm = KeyAction.Replace })
                RowDivider()
                ActionRow(t("Удалить ключ"), onClick = { confirm = KeyAction.Delete })
            }
        }
    }
    confirm?.let { action ->
        ConfirmDialog(
            title = t(when(action) { KeyAction.Delete -> "Удалить ключ?"; KeyAction.Replace -> "Перевыпустить ключ?"; KeyAction.Create -> "Создать ключ?" }),
            message = t(if (action == KeyAction.Create) "Если на другом устройстве уже создан ключ, он перестанет работать." else "Старый ключ перестанет работать."),
            confirm = t(when(action) { KeyAction.Delete -> "Удалить"; KeyAction.Replace -> "Перевыпустить"; KeyAction.Create -> "Создать" }),
            onDismiss = { confirm = null }, onConfirm = { confirm = null; change(action) },
        )
    }
}
private enum class KeyAction { Create, Replace, Delete }

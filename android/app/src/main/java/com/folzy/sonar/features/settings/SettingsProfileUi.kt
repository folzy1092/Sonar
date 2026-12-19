package com.folzy.sonar.features.settings

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.share.SettingsProfile
import com.folzy.sonar.core.share.SettingsProfileInbox
import com.folzy.sonar.playback.SoundPrefs
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.playback.wave.WaveOptionsStore
import com.folzy.sonar.playback.wave.WaveStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val INVALID = "Профиль повреждён или предназначен для другой платформы"
private const val SAVE_ERROR = "Не удалось сохранить настройки"
private fun Context.notice(text: String) = Toast.makeText(this, t(text), Toast.LENGTH_LONG).show()

private fun snapshot(context: Context): String {
    val mix = SonarApp.waveMixOptions.choices.value
    val pitch = SoundPrefs.of(context).state.value.pitchLinked
    return SettingsProfile.encode(mapOf("mode" to WaveStore.storedMode(context).raw,
        "discovery" to mix.discovery, "language" to mix.language, "genre" to mix.genre,
        "pitchLinked" to if (pitch) "on" else "off"))
}

private fun applyConfirmed(context: Context, values: Map<String, String>) {
    val mix = SonarApp.waveMixOptions
    values["mode"]?.let { WaveStore.saveMode(context, WaveMode.stored(it)) }
    values["discovery"]?.let { mix.set(WaveOptionsStore.DISCOVERY, it) }
    values["language"]?.let { mix.set(WaveOptionsStore.LANGUAGE, it) }
    values["genre"]?.let { mix.set(WaveOptionsStore.GENRE, it) }
    values["pitchLinked"]?.let { SoundPrefs.of(context).setPitchLinked(it == "on") }
}

internal fun offerSettingsLink(context: Context, link: String) {
    val values = SettingsProfile.fromLink(link)
    SettingsProfileInbox.offer(SettingsProfileInbox.begin(), values)
    if (values == null) context.notice(INVALID)
}

@Composable
internal fun SettingsProfileSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var output by rememberSaveable { mutableStateOf<String?>(null) }
    var readTicket by rememberSaveable { mutableStateOf<String?>(null) }
    var writeTicket by rememberSaveable { mutableStateOf<String?>(null) }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val raw = output
        val ticket = writeTicket
        output = null
        writeTicket = null
        if (uri != null && raw != null && SettingsProfileInbox.current(ticket)) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                try { SettingsProfileInbox.current(ticket) && uri.scheme == "content" && context.contentResolver.openOutputStream(uri, "wt")?.use {
                    it.write((raw + "\n").toByteArray(Charsets.US_ASCII)); true
                } == true } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            }
            if (!ok && SettingsProfileInbox.current(ticket)) context.notice(SAVE_ERROR)
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val ticket = readTicket
        readTicket = null
        if (uri != null && SettingsProfileInbox.current(ticket)) scope.launch {
            val values = withContext(Dispatchers.IO) {
                try { if (uri.scheme == "content") context.contentResolver.openInputStream(uri)?.use(SettingsProfile::readFile) else null }
                catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            }
            if (SettingsProfileInbox.offer(ticket, values) && values == null) context.notice(INVALID)
        }
    }
    SettingsSection(title = t("Профиль настроек"), footer = t("Профиль не содержит паролей, аккаунтов или музыки.")) {
        ActionRow(t("Скопировать ссылку на настройки"), onClick = {
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                ClipData.newPlainText(t("Профиль настроек"), SettingsProfile.SITE + snapshot(context)))
        })
        RowDivider()
        ActionRow(t("Сохранить профиль в файл"), onClick = {
            if (writeTicket == null) {
                writeTicket = SettingsProfileInbox.begin()
                output = snapshot(context)
                create.launch("Sonar-Android.sonarprefs")
            }
        })
        RowDivider()
        ActionRow(t("Открыть файл настроек"), onClick = {
            // One outstanding launch per registry key: an earlier callback cannot borrow a later ticket.
            if (readTicket == null) {
                readTicket = SettingsProfileInbox.begin()
                open.launch(arrayOf("*/*"))
            }
        })
    }
}

private fun describe(key: String, value: String): String {
    val label = when (key) { "mode" -> "Настроение Mix"; "language" -> "Язык треков"; "discovery" -> "Новые исполнители"; "genre" -> "Жанр"; else -> "Связь тона со скоростью" }
    val name = when (key) {
        "mode" -> WaveMode.stored(value).titleKey
        "discovery" -> when (value) { "low" -> "Свой круг"; "high" -> "Открытия"; else -> "Вперемешку" }
        "language" -> when (value) { "en" -> "Английский"; "ru" -> "Русский"; else -> "Любой язык" }
        "genre" -> if (value == "rap") "Рэп и хип-хоп" else "Любой жанр"
        else -> if (value == "on") "Включено" else "Выключено"
    }
    return t(label) + ": " + t(name)
}

@Composable
internal fun SettingsProfileHost() {
    val context = LocalContext.current
    val preview by SettingsProfileInbox.preview.collectAsState()
    val shown = preview ?: return
    AlertDialog(
        onDismissRequest = { SettingsProfileInbox.take(shown) },
        title = { Text(t("Применить этот профиль?")) },
        text = { Column(Modifier.verticalScroll(rememberScrollState())) {
            for ((key, value) in shown.values) Text(describe(key, value))
            if (shown.values.keys.any { it == "language" || it == "genre" || it == "discovery" })
                Text(t("Общие настройки могут измениться и на других устройствах, если включена синхронизация."))
            if ("pitchLinked" in shown.values) Text(t("Связь тона со скоростью может изменить высоту звука."))
            Text(t("Заменятся только перечисленные настройки. Если понадобится вернуть прежние, сначала сохрани свой профиль в файл."))
        } },
        dismissButton = { TextButton(onClick = { SettingsProfileInbox.take(shown) }) { Text(t("Отмена")) } },
        confirmButton = { TextButton(onClick = {
            if (SettingsProfileInbox.take(shown) { applyConfirmed(context, shown.values) }) {
                context.notice("Настройки применены")
            }
        }) { Text(t("Применить")) } },
    )
}

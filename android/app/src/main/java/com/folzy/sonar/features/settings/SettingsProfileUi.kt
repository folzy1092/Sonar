package com.folzy.sonar.features.settings

import com.folzy.sonar.features.player.PlayerSurfacePreferences
import com.folzy.sonar.features.player.PlayerSurfaceSpec
import com.folzy.sonar.core.share.LocalSettings
import com.folzy.sonar.features.home.HomeLayout
import com.folzy.sonar.features.library.label
import com.folzy.sonar.ui.theme.LibraryDensity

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
import com.folzy.sonar.core.share.SettingsFileV2
import com.folzy.sonar.core.share.SettingsFileV3
import com.folzy.sonar.features.player.blend.BlendDeepLock
import com.folzy.sonar.playback.fx.EqMath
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

internal fun fullSnapshot(context: Context, portable: Boolean = false): String {
    val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    val audio = SoundPrefs.of(context)
    val sound = audio.state.value
    val options = SonarApp.waveMixOptions.choices.value
    val material = PlayerSurfacePreferences.current(context, LocalSettings.values.value)
    val fields = SettingsFileV2.defaults.mapValues { (key, fallback) ->
        when (key) {
            com.folzy.sonar.ui.theme.MobileLook.PROGRESS -> LocalSettings[key] ?: (LocalSettings["android.mini.line"] as? Boolean)?.let { if (it) "line" else "none" }
                ?: prefs.getString(key, null)
                ?: (if (prefs.contains("android.mini.line")) prefs.getBoolean("android.mini.line", true) else null)
                    ?.let { if (it) "line" else "none" } ?: fallback
            PlayerSurfaceSpec.MATERIAL -> material.material.raw
            PlayerSurfaceSpec.OPACITY -> material.opacity
            PlayerSurfaceSpec.FINISH -> material.finish.raw
            "player.pitch" -> sound.pitch
            "player.pitch_linked" -> sound.pitchLinked
            "audio.eq_presets" -> LocalSettings[key] ?: context.getSharedPreferences(SoundPrefs.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(key, "").orEmpty()
            // Привязка к устройству, к треку и временная кривая остаются на этом устройстве.
            "audio.eq" -> EqMath.encode(audio.profiles.state.value.base)
            "audio.eq_headroom" -> sound.eqHeadroom
            "home.sections" -> LocalSettings[key] ?: HomeLayout.read(context.getSharedPreferences("home_view", Context.MODE_PRIVATE)
                .getString("sections", null).orEmpty()).encode()
            "audio.eq_enabled" -> sound.eqEnabled
            "wave.mode" -> WaveStore.storedMode(context).raw
            "wave.track_language" -> options.language
            "wave.genre" -> options.genre
            "wave.discovery" -> options.discovery
            else -> LocalSettings[key] ?: when (fallback) {
                is Boolean -> prefs.getBoolean(key, fallback)
                is Int -> prefs.getInt(key, fallback)
                else -> prefs.getString(key, fallback.toString()) ?: fallback
            }
        }
    }
    return if (portable) LocalSettings.layer.exportPortable(fields) else SettingsFileV2.encode(fields)
}

internal fun applyConfirmed(context: Context, preview: SettingsProfileInbox.Preview) {
    val values = preview.values
    if (preview.portable != null) {
        LocalSettings.layer.applyPortable(preview.portable)
        if (preview.portable.applied.isNotEmpty()) (context.applicationContext as SonarApp).refreshLocalSettings()
        return
    }
    if (values.keys.all { it in SettingsFileV2.defaults }) {
        LocalSettings.layer.replace(LocalSettings.values.value + SettingsFileV2.parseValues(values))
        (context.applicationContext as SonarApp).refreshLocalSettings()
        return
    }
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
                try {
                    uri.scheme == "content" && SettingsProfileInbox.export(ticket, raw) {
                        context.contentResolver.openOutputStream(uri, "wt")
                    }
                } catch (e: CancellationException) { throw e } catch (_: Exception) { false }
            }
            if (!ok && SettingsProfileInbox.current(ticket)) context.notice(SAVE_ERROR)
        }
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        val ticket = readTicket
        readTicket = null
        if (uri != null && SettingsProfileInbox.current(ticket)) scope.launch {
            val values = withContext(Dispatchers.IO) {
                try { if (uri.scheme == "content") context.contentResolver.openInputStream(uri)?.use(SettingsProfile::readDocument) else null }
                catch (e: CancellationException) { throw e } catch (_: Exception) { null }
            }
            if (SettingsProfileInbox.offerPreview(ticket, values) && values == null) context.notice(INVALID)
        }
    }
    fun saveFile(portable: Boolean) {
        if (writeTicket != null) return
        writeTicket = SettingsProfileInbox.begin()
        output = runCatching { fullSnapshot(context, portable) }.getOrNull()
        if (output == null) {
            writeTicket = null
            context.notice(SAVE_ERROR)
            return
        }
        create.launch(if (portable) "Sonar.sonarprefs" else "Sonar-Android.sonarprefs")
    }
    SettingsSection(title = t("Профиль настроек"), footer = t("Ссылка переносит только несколько настроек, не полный профиль.") + " " + t("Профиль не содержит паролей, аккаунтов или музыки.")) {
        ActionRow(t("Скопировать ссылку на настройки"), onClick = {
            context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                ClipData.newPlainText(t("Профиль настроек"), SettingsProfile.SITE + snapshot(context)))
        })
        RowDivider()
        ActionRow(t("Сохранить профиль в файл"), onClick = { saveFile(portable = false) })
        RowDivider()
        ActionRow(t("На другие устройства"), onClick = { saveFile(portable = true) })
        RowDivider()
        val local by LocalSettings.values.collectAsState()
        val preserved by LocalSettings.layer.preserved.collectAsState()
        val backup by LocalSettings.layer.previous.collectAsState()
        backup?.let { saved ->
            ActionRow(t("Отменить импорт"), onClick = {
                if (LocalSettings.layer.undo(saved)) (context.applicationContext as SonarApp).refreshLocalSettings()
            })
            RowDivider()
        }
        if (local.isNotEmpty() || preserved.isNotEmpty()) {
            ActionRow(t("Использовать настройки аккаунта"), onClick = {
                LocalSettings.layer.clear()
                (context.applicationContext as SonarApp).refreshLocalSettings()
            })
            RowDivider()
        }
        ActionRow(t("Открыть файл настроек"), onClick = {
            // One outstanding launch per registry key: an earlier callback cannot borrow a later ticket.
            if (readTicket == null) {
                readTicket = SettingsProfileInbox.begin()
                open.launch(arrayOf("*/*"))
            }
        })
    }
}

private val profileLabels = mapOf(
    "appearance.mode" to "Тема",
    "appearance.preset" to "Цвет",
    "appearance.cover_theme" to "Под трек",
    "appearance.cover_strength" to "Сила темы под обложку",
    "appearance.tint" to "Подкраска",
    "appearance.surface" to "Стиль",
    "appearance.background" to "Фон",
    "appearance.bg_dim" to "Затемнение",
    "appearance.bg_blur" to "Размытие",
    "appearance.glass_type" to "Тип стекла",
    "appearance.animations" to "Анимации",
    "appearance.corner_radius" to "Скругление границ",
    "appearance.tab_style" to "Стиль вкладок",
    "tabs.adapt" to "Подстраивать вкладки",
    "tabs.collapse" to "Сворачивать при прокрутке",
    "appearance.mini_background" to "Мини-плеер",
    "appearance.cover_shape" to "Форма обложки",
    "appearance.progress_indicator" to "Индикаторы прогресса",
    "android.mini.line" to "Линия внизу",
    "player.style" to "Стиль плеера",
    "player.background" to "Фон плеера",
    "player.title_align" to "Выравнивание названия",
    "player.slider" to "Ползунок",
    "player.play_button" to "Кнопка «играть»",
    "player.artist_avatars" to "Аватарки артистов",
    "lyrics.reupload_display" to "Настоящий артист у перезаливов",
    "audio.on_interruption" to "При прерывании",
    "audio.gapless" to "Бесшовное воспроизведение",
    "general.similar_autoplay" to "Авто похожие",
    "audio.blend" to "Сведение",
    "audio.blend_cut" to "Можно срезать",
    "audio.blend_key" to "Подгонять тональность",
    "audio.blend_length" to "Длина перехода",
    "audio.blend_start_before" to "До конца трека",
    "audio.blend_tempo" to "Допуск темпа",
    "audio.blend_timing" to "Момент перехода",
    "audio.blend_type" to "Вид сведения",
    "audio.crossfade" to "Кроссфейд",
    "audio.eq" to "Эквалайзер",
    "audio.eq_headroom" to "Компенсация усиления",
    "look.type_grid" to "Крупный шрифт и плотная сетка",
    "look.library_density" to "Плотность списка",
    "home.sections" to "Разделы Главной",
    "player.waveform" to "Волна на полосе перемотки",
    "audio.eq_enabled" to "Эквалайзер включён",
    "audio.eq_presets" to "Свои пресеты эквалайзера",
    "general.restore" to "Продолжить с прошлого раза",
    "player.pitch" to "Тон",
    "player.pitch_linked" to "Связь тона со скоростью",
    "player.sleep_button" to "Кнопка таймера",
    "player.surface_material" to "Материал плеера",
    "player.surface_opacity" to "Непрозрачность",
    "wave.discovery" to "Новые исполнители",
    "wave.genre" to "Жанр",
    "wave.mode" to "Настроение Mix",
    "wave.track_language" to "Язык треков",
)

private fun describe(key: String, value: String): String {
    com.folzy.sonar.features.player.LyricsOption.entries.firstOrNull { it.key == key }?.let { option ->
        return t("Текст") + " › " + t(option.label) + " — " + t(option.title(value))
    }
    if (key.startsWith("gestures.")) {
        val section = when (key.substringBeforeLast('.')) {
            "gestures.player" -> "Плеер"
            "gestures.mini" -> "Мини-плеер"
            "gestures.cover" -> "Обложка плеера"
            else -> ListContext.entries.first { it.prefix == key.substringBeforeLast('.') }.label
        }
        val label = PlayerGesture.entries.firstOrNull { it.key == key }?.label ?:
            if (key.endsWith(".left")) "Свайп влево" else "Свайп вправо"
        val action = when (value) {
            "next" -> "Следующий трек"
            "previous" -> "Предыдущий трек"
            else -> ListAction.entries.first { it.raw == value }.label
        }
        return t(section) + " › " + t(label) + " — " + t(action)
    }
    profileLabels[key]?.let { title ->
        val display = when (key) {
            "audio.on_interruption" -> t(when (value) {
                "pause" -> "Оставить на паузе"
                "none" -> "Вернуть сразу"
                else -> "Вернуть плавно"
            })
            "audio.eq_presets" -> com.folzy.sonar.features.player.EqualizerUserPresets.parse(value)
                .joinToString { it.name }.ifEmpty { "—" }
            "look.library_density" -> LibraryDensity.entries.first { it.id == value }.label()
            "home.sections" -> HomeLayout.read(value).let { layout ->
                layout.ordered(false).joinToString { item ->
                    t(item.label) + if (item in layout.hidden) " (" + t("Выключено") + ")" else ""
                }
            }
            "player.surface_opacity", "appearance.bg_dim" -> "$value%"
            "player.style", "player.background", "player.title_align", "player.slider", "player.play_button" ->
                playerLookLabel(key, value)
            "appearance.mode", "appearance.preset", "appearance.cover_strength", "appearance.tint",
            "appearance.surface", "appearance.glass_type", "appearance.background", "appearance.corner_radius", "appearance.tab_style",
            "appearance.mini_background", "appearance.cover_shape", "appearance.progress_indicator" -> lookLabel(key, value)
            "player.surface_material" -> t(if (value == "glass") "Стекло" else "Матовый")
            "wave.mode" -> t(WaveMode.stored(value).titleKey)
            else -> when (value) {
                "true" -> t("Включено")
                "false" -> t("Выключено")
                else -> value.ifEmpty { "—" }
            }
        }
        return t(title) + " — " + display
    }
    if (key in SettingsFileV2.defaults) return "$key — $value"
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
            Text(when (shown.portable?.platform) {
                "windows" -> "Windows"
                "ios" -> "iOS"
                else -> "Android"
            })
            for ((key, value) in shown.values) Text(describe(key, value))
            val extras = shown.portable?.preserved.orEmpty()
            if (extras.isNotEmpty()) {
                Text(t("Сохранится для других устройств"))
                for ((key, value) in extras) {
                    val label = when (key) {
                        "appearance.animations" -> t("Анимация")
                        SettingsFileV3.STYLE -> t("Стиль")
                        SettingsFileV3.SURFACE -> t("Поверхности")
                        else -> key
                    }
                    val display = when (value.toString()) {
                        "true" -> t("Включено")
                        "false" -> t("Выключено")
                        else -> value.content
                    }
                    Text("$label — $display")
                }
            }
            if (shown.values.keys.any { it == "language" || it == "genre" || it == "discovery" })
                Text(t("Общие настройки могут измениться и на других устройствах, если включена синхронизация."))
            if ("pitchLinked" in shown.values) Text(t("Связь тона со скоростью может изменить высоту звука."))
            Text(t("Заменятся только перечисленные настройки. Если понадобится вернуть прежние, сначала сохрани свой профиль в файл."))
        } },
        dismissButton = { TextButton(onClick = { SettingsProfileInbox.take(shown) }) { Text(t("Отмена")) } },
        confirmButton = { TextButton(onClick = {
            // Не берём блокировку аккаунта внутри подтверждения. При смене сессии ticket уже отозван.
            if (shown.values["audio.blend"] == "true" && BlendDeepLock.refused(SonarApp.account.user)) return@TextButton
            try {
                if (SettingsProfileInbox.take(shown) { applyConfirmed(context, shown) }) {
                    context.notice("Настройки применены")
                }
            } catch (_: IllegalArgumentException) {
                context.notice(SAVE_ERROR)
            }
        }) { Text(t("Применить")) } },
    )
}

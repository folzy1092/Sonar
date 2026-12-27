package com.folzy.sonar.features.stats

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.history.verifyListeningFile
import com.folzy.sonar.core.i18n.I18n
import com.folzy.sonar.core.i18n.Lang
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.features.library.SmartChip
import com.folzy.sonar.features.settings.ToggleRow
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.components.SkeletonBlock
import com.folzy.sonar.ui.components.SkeletonHost
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private object CreateHistory : ActivityResultContracts.CreateDocument("application/json") {
    override fun createIntent(context: Context, input: String): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}

/** При возврате из системного диалога проверяем тот же профиль и ту же историю. Файл перечитываем после close. */
private fun savePreview(context: Context, uri: Uri, document: JsonObject, current: () -> Boolean): Boolean =
    runCatching {
        val bytes = document.toString().encodeToByteArray()
        val resolver = context.contentResolver
        if (!current()) return false
        val output = resolver.openOutputStream(uri, "wt") ?: return false
        output.use {
            if (!current()) return false
            it.write(bytes)
        }
        val input = resolver.openInputStream(uri) ?: return false
        verifyListeningFile(bytes, input)
    }.getOrDefault(false)

@Composable
internal fun ListeningExport(load: CalendarLoad, current: () -> Boolean) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val period = load.report.period
    var language by remember { mutableStateOf(I18n.lang) }
    var names by remember { mutableStateOf(false) }
    var times by remember { mutableStateOf(false) }
    val document = key(language, names, times) {
        produceState<JsonObject?>(null) {
            val lang = language
            val includeNames = names
            val includeTimes = times
            value = withContext(Dispatchers.IO) {
                val dict = I18n.load(lang.neededDictionaries) { context.assets.open("i18n/$it") }
                period.export(load.tracks, lang.code, includeNames, includeTimes) { dict.translate(it, lang) }
            }
        }.value
    }
    var pending by remember { mutableStateOf<JsonObject?>(null) }
    var result by remember(document) { mutableStateOf<Boolean?>(null) }
    val launcher = rememberLauncherForActivityResult(CreateHistory) { uri ->
        val approved = pending ?: return@rememberLauncherForActivityResult
        if (uri == null || !current()) {
            pending = null
        } else {
            scope.launch {
                val saved = withContext(Dispatchers.IO) { savePreview(context, uri, approved, current) }
                pending = null
                if (current()) result = saved
            }
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxHeight(0.9f),
        contentPadding = PaddingValues(bottom = Sp.s4),
        verticalArrangement = Arrangement.spacedBy(Sp.s2),
    ) {
        item {
            Title(t("Экспорт истории"))
            Note("${period.first} – ${period.last} · ${period.zone.id}")
            Note(t("Даты и длительность входят в файл всегда. Остальные поля выбираешь ты."))
        }
        item {
            fun label(lang: Lang) = Locale.forLanguageTag(lang.code).let { it.getDisplayLanguage(it) }
            SmartChip(t("Язык файла") + " · " + label(language), Lang.entries.map { lang ->
                MenuItem(label(lang), { if (pending == null) language = lang }, selected = language == lang)
            })
            ToggleRow(R.drawable.ic_music, t("Названия и артисты"), null, names, { if (pending == null) names = it })
            ToggleRow(R.drawable.ic_clock, t("Точное время начала"), null, times, { if (pending == null) times = it })
        }
        if (document == null) {
            item { SkeletonHost { SkeletonBlock(Modifier.fillMaxWidth().height(80.dp), radius = 20.dp) } }
        } else {
            val columns = document.getValue("columns").jsonObject
            val rows = document.getValue("rows").jsonArray
            item { Title(t("Предпросмотр файла") + " · " + rows.size) }
            fun values(row: JsonObject) = columns.entries.joinToString("\n") { (key, title) ->
                title.jsonPrimitive.content + " · " + row.getValue(key).jsonPrimitive.content
            }
            item {
                Column(Modifier.fillMaxWidth().background(Theme.card, RoundedCornerShape(16.dp)).padding(Sp.s3)) {
                    Note(values(rows.first().jsonObject))
                }
                if (pending == null) {
                    Action(t("Сохранить JSON"), Modifier.fillMaxWidth()) {
                        if (!current() || pending != null) return@Action
                        pending = document
                        result = null
                        try {
                            launcher.launch("sonar-${period.first}-${period.last}.json")
                        } catch (_: android.content.ActivityNotFoundException) {
                            result = false
                            pending = null
                        }
                    }
                }
                result?.let { Note(if (it) t("Файл сохранён и проверен") else t("Не удалось сохранить файл")) }
            }
            items(rows.size - 1) { index -> Note(values(rows[index + 1].jsonObject)) }
        }
    }
}

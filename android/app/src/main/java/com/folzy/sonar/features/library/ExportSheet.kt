package com.folzy.sonar.features.library

import android.provider.DocumentsContract
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.export.ExportFormat
import com.folzy.sonar.core.export.ExportItem
import com.folzy.sonar.core.export.PlaylistExport
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.IconSize
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// «Экспорт» списка — порт `ExportSheet` iPhone (`ios/Sonar/Features/Library/ExportSheet.swift`; на ПК — подменю
// `ExportItems.svelte`): три формата — M3U8, CSV и JSON (`PlaylistExport`). Имя файла — название списка.
// Отличие от iPhone: вместо листа «Поделиться» — системный выбор места «Сохранить как» (`ACTION_CREATE_DOCUMENT`): файл
// уходит в «Файлы», на диск или в облако, откуда его можно отправить дальше. Через `FileProvider` файл не отдаём — для него
// нужна правка манифеста, а выбор места обходится без неё. Файл пишется только после выбора места, заранее ничего не готовим.
// Пока открыт системный выбор, активность может пересоздаться: лист помнит, что открыт (`ListToolsState`), и результат получает
// тот же launcher. Если запись не вышла — созданный пустой файл удаляется, и приходит тост об ошибке.

private val RowMinHeight = 56.dp
private val TextGap = 2.dp

/** Тип файла для `CreateDocument`: по расширению из системы, иначе «любые байты» — тогда система не дописывает своё расширение. */
private fun mimeOf(format: ExportFormat): String = when (format) {
    ExportFormat.Csv -> "text/csv"
    ExportFormat.Json -> "application/json"
    ExportFormat.M3u8 -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(format.fileExtension) ?: "application/octet-stream"
}

@DrawableRes
private fun iconOf(format: ExportFormat): Int = when (format) {
    ExportFormat.M3u8 -> R.drawable.ic_music
    ExportFormat.Csv -> R.drawable.ic_grid
    ExportFormat.Json -> R.drawable.ic_document
}

private fun hintOf(format: ExportFormat): String = when (format) {
    ExportFormat.M3u8 -> t("для плееров")
    ExportFormat.Csv -> t("для таблиц")
    ExportFormat.Json -> t("все поля")
}

/** Лист «Экспорт»: [name] — название списка (оно же имя файла, для Любимых — уже переведённое), [tracks] — что выгружаем. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportSheet(name: String, tracks: List<Track>, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(Modifier.navigationBarsPadding().padding(start = Sp.gutter, end = Sp.gutter, bottom = Sp.s5)) {
            Text(t("Экспорт"), style = TypeScale.h2.style(), color = Theme.text, maxLines = 1)
            Text(
                text = "«$name» · " + tracksCount(tracks.size),
                style = TypeScale.body.style(),
                color = Theme.textSecondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Sp.s1),
            )
            Column(Modifier.padding(top = Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                for (format in ExportFormat.entries) FormatRow(format, name, tracks)
            }
        }
    }
}

@Composable
private fun FormatRow(format: ExportFormat, name: String, tracks: List<Track>) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mimeOf(format))) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult // закрыли выбор места — ничего не делаем
        val items = tracks.map { ExportItem(it) }
        // названия сервисов переводим здесь, запись — в фоне
        val labels = tracks.map { it.ref }.distinct().associateWith { ref -> PlaylistExport.serviceName(ref).let { if (it.isEmpty()) "" else t(it) } }
        scope.launch {
            val saved = withContext(NonCancellable + Dispatchers.IO) {
                // пустой список (после пересоздания экрана он мог ещё не загрузиться) не пишем: нулевой файл хуже, чем ошибка
                val written = tracks.isNotEmpty() && runCatching {
                    val text = PlaylistExport.text(format, name, items) { labels[it].orEmpty() }
                    val stream = context.contentResolver.openOutputStream(uri, "wt") ?: error("no stream")
                    stream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                }.isSuccess
                // место уже создано системой: не вышло — убираем пустой файл, чтобы он не лежал молча
                if (!written) runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                written
            }
            Toast.makeText(context, if (saved) t("Сохранено") else t("Не удалось сохранить файл"), Toast.LENGTH_SHORT).show()
        }
    }
    val hint = hintOf(format)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = RowMinHeight)
            .semantics { contentDescription = format.label + ", " + hint }
            .pressable(scale = 0.98f) { launcher.launch(PlaylistExport.fileName(format, name)) },
        horizontalArrangement = Arrangement.spacedBy(Sp.s4),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(iconOf(format)), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(IconSize.l))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(TextGap)) {
            Text(format.label, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text, maxLines = 1)
            Text(hint, style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(painterResource(R.drawable.ic_download), contentDescription = null, tint = Theme.textSecondary, modifier = Modifier.size(IconSize.m))
    }
}

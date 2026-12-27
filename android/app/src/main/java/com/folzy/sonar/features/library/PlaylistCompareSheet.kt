package com.folzy.sonar.features.library

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.DeepAccess
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.PlaylistCompare
import com.folzy.sonar.core.library.PlaylistCompare.Group
import com.folzy.sonar.core.library.PlaylistCompare.Input
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.storage.PlaylistMath
import com.folzy.sonar.core.storage.SonarPlaylist
import com.folzy.sonar.features.settings.ToggleRow
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.MenuItem
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

private fun String.shortTitle(): String = if (codePointCount(0, length) <= 42) this else substring(0, offsetByCodePoints(0, 42))

private fun DupesSource.input(playlists: List<SonarPlaylist>, liked: List<Track>, limited: Boolean): Input? = when (this) {
    DupesSource.Liked -> Input(t("Любимые"), liked, false)
    is DupesSource.Playlist -> playlists.firstOrNull { it.id == id }?.let { Input(it.name, it.tracks, limited) }
}

@Composable
private fun Caption(text: String) {
    Text(text, style = TypeScale.small.style(), color = Theme.textSecondary)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PlaylistCompareSheet(first: DupesSource, generation: Long, onDismiss: () -> Unit) {
    val owner by SonarApp.account.ownerGeneration.collectAsState()
    if (owner != generation) {
        LaunchedEffect(owner) { onDismiss() }
        return
    }
    val context = LocalContext.current
    val store = SonarApp.playlists
    val lists by store.playlists.collectAsState()
    val liked by SonarApp.library.liked.collectAsState()
    val limited = FreeTestMode.quotasOn(SonarApp.account.user)
    val options = lists.filterNot { it.hidden }.map { DupesSource.Playlist(it.id) to it.name }
        .plus(DupesSource.Liked to t("Любимые")).filter { it.first != first }
    var selected by remember(first) { mutableStateOf<DupesSource?>(null) }
    val second = selected ?: options.firstOrNull()?.first
    val left = first.input(lists, liked, limited)
    val right = second?.input(lists, liked, limited)
    var repeats by remember { mutableStateOf(false) }
    var group by remember(second) { mutableStateOf(Group.Common) }
    var saved by remember(first) { mutableStateOf(false) }
    var name by remember(second) { mutableStateOf("") }
    var error by remember(second, group, repeats) { mutableStateOf<String?>(null) }
    val result = remember(left, right, repeats) {
        if (left != null && right != null) PlaylistCompare(left, right, repeats) else null
    }
    val rows = result?.get(group).orEmpty()
    val reason = when {
        second == null -> t("Для сравнения с Любимыми нужен ещё один плейлист")
        left == null || right == null -> t("Плейлист не найден")
        rows.isEmpty() -> t("В этой группе нет треков")
        limited && lists.size >= DeepAccess.FREE_PLAYLISTS ->
            t("Без Sonar Deep до {n} своих плейлистов", mapOf("n" to DeepAccess.FREE_PLAYLISTS.toString()))
        limited && rows.size > PlaylistCompare.FREE_ROWS ->
            t("В новый плейлист помещается до {n} треков", mapOf("n" to PlaylistCompare.FREE_ROWS.toString()))
        else -> null
    }
    val suggested = if (left == null || right == null) "" else PlaylistMath.freeName(
        left.name.shortTitle() + " + " + right.name.shortTitle(), lists.map { it.name },
    )
    fun save() {
        if (saved || second == null || reason != null) return
        val title = name.trim().ifEmpty { suggested }
        val created = SonarApp.account.withCurrentOwner(generation) {
            val current = store.playlists.value
            val favorites = SonarApp.library.liked.value
            if (limited != FreeTestMode.quotasOn(SonarApp.account.user) ||
                first.input(current, favorites, limited) != left || second.input(current, favorites, limited) != right) {
                error = t("Состав изменился. Проверь обновлённый список перед созданием.")
                return@withCurrentOwner null
            }
            store.createSetCopy(title, rows).also { if (it == null) error = t("Не удалось сохранить плейлист. Попробуй ещё раз.") }
        }
        if (created != null) {
            saved = true
            Toast.makeText(context, t("Сохранено в мои плейлисты"), Toast.LENGTH_SHORT).show()
            onDismiss()
        }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Theme.background,
    ) {
        Column(Modifier.navigationBarsPadding().imePadding().fillMaxWidth().padding(horizontal = Sp.gutter)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                CircleButton(R.drawable.ic_close, t("Закрыть"), onClick = onDismiss, size = Ctl.l)
                Text(t("Сравнить плейлисты"), color = Theme.text, style = TypeScale.body.style(FontWeight.SemiBold), modifier = Modifier.weight(1f))
                CircleButton(R.drawable.ic_check, t("Создать плейлист"), onClick = ::save, size = Ctl.l,
                    modifier = Modifier.alpha(if (reason == null) 1f else 0.45f))
            }
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                item {
                    Caption(t("Первый плейлист"))
                    Text(left?.name.orEmpty(), style = TypeScale.body.style(), color = Theme.text)
                }
                if (options.isNotEmpty()) item {
                    Caption(t("Второй плейлист"))
                    if (options.size == 1 && second == options[0].first) {
                        Text(right?.name.orEmpty(), style = TypeScale.body.style(), color = Theme.text)
                    } else {
                        SmartChip(right?.name ?: t("Плейлист не найден"), options.map { (id, title) ->
                            MenuItem(title, { selected = id }, selected = id == second)
                        }, wide = true)
                    }
                }
                if (result != null) {
                    item {
                        Caption(t("Что сохранить"))
                        fun label(key: Group) = t(key.title) + " · " + result[key].size
                        SmartChip(label(group), Group.entries.map { key ->
                            MenuItem(label(key), { group = key }, selected = key == group)
                        }, wide = true)
                        Caption(t("Совпадают только одинаковые записи в одном сервисе. Разные версии остаются отдельно."))
                    }
                    item {
                        val hint = when {
                            !repeats -> t("Оставляем первое вхождение каждой версии.")
                            group == Group.Common -> t("Берём все вхождения из первого плейлиста.")
                            else -> t("Каждое вхождение останется на своём месте.")
                        }
                        ToggleRow(R.drawable.ic_repeat_all, t("Сохранить повторы"), hint, repeats, { repeats = it })
                        if (result.excluded > 0) Caption(t("За лимитом этого плейлиста") + " · " + tracksCount(result.excluded))
                    }
                    item {
                        Caption(t("Название плейлиста"))
                        TextBox(name, suggested, Modifier.fillMaxWidth()) { if (it.codePointCount(0, it.length) <= PlaylistMath.MAX_NAME) name = it }
                    }
                    items(rows.size) { index ->
                        val track = rows[index]
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                            Caption((index + 1).toString())
                            CoverImage(track.coverUrl, 38.dp, 8.dp)
                            Column(Modifier.weight(1f)) {
                                Text(track.title, style = TypeScale.body.style(FontWeight.Medium), color = Theme.text)
                                val service = ServiceRegistry.serviceOf(track.ref)?.let { t(ServiceRegistry.info(it).name) }
                                Caption(listOfNotNull(track.artist, service, t("Этот трек недоступен").takeUnless { track.available }).joinToString(" · "))
                            }
                            Caption(formatDuration(track.durationMs))
                        }
                    }
                }
            }
            (reason ?: error)?.let { Caption(it) }
        }
    }
}

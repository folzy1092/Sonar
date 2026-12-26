package com.folzy.sonar.features.library

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.importer.ImportSelection
import com.folzy.sonar.core.importer.ImportState
import com.folzy.sonar.core.importer.PlaylistImport
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.ExplicitBadge
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Выбор из подключённых сервисов остаётся привязан к одному вхождению в исходном списке. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ImportVersionSheet(
    target: ImportSelection,
    state: ImportState,
    onChoose: (Track?) -> Unit,
    onDismiss: () -> Unit,
) {
    val offline by OfflineFlag.state.collectAsState()
    val automatic = state.steps.getOrNull(target.index)?.track
    val manual = state.choices[target.index]
    var query by remember(target) { mutableStateOf(PlaylistImport.manualQuery(target.source)) }
    var retry by remember(target) { mutableIntStateOf(0) }
    val text = query.trim()
    // Старые результаты исчезают сразу при вводе, даже если провайдер завершит старый запрос позже.
    var candidates by remember(target, text, retry, offline) { mutableStateOf<List<Track>?>(null) }
    var failed by remember(target, text, retry, offline) { mutableStateOf(false) }
    LaunchedEffect(target, text, retry, offline) {
        if (offline || text.isEmpty()) return@LaunchedEffect
        delay(350)
        try {
            candidates = target.owner.alternatives(target, text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = Theme.background,
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxWidth().navigationBarsPadding().imePadding(),
            contentPadding = PaddingValues(start = Sp.gutter, end = Sp.gutter, bottom = Sp.s5),
            verticalArrangement = Arrangement.spacedBy(Sp.s2),
        ) {
            item {
                Text(t("Выбрать версию"), style = TypeScale.sub.style(FontWeight.SemiBold), color = Theme.text)
                VersionRow(target.source)
            }
            item {
                Text(t("Автовыбор"), style = TypeScale.small.style(), color = Theme.textSecondary)
                if (automatic != null) VersionRow(automatic)
                else Text(t("Не нашёлся"), style = TypeScale.body.style(), color = Theme.text)
            }
            if (manual != null) item {
                Text(t("Выбрано вручную"), style = TypeScale.small.style(), color = Theme.textSecondary)
                VersionRow(manual)
                VersionAction(t("Вернуть автовыбор")) { onChoose(null) }
            }
            if (!offline) item {
                CapsuleField(query, { query = it }, placeholder = t("Поиск"))
            }
            when {
                offline -> item {
                    Text(t("Выйди из офлайна, чтобы продолжить поиск."), style = TypeScale.small.style(), color = Theme.textSecondary)
                }
                text.isEmpty() -> Unit
                failed -> item {
                    Text(t("Поиск не удался, проверь подключение сервиса"), style = TypeScale.small.style(), color = Theme.textSecondary)
                    VersionAction(t("Повторить")) { retry++ }
                }
                candidates == null -> item { Text(t("Ищу…"), style = TypeScale.small.style(), color = Theme.textSecondary) }
                candidates.isNullOrEmpty() -> item { Text(t("Ничего не нашлось"), style = TypeScale.small.style(), color = Theme.textSecondary) }
                else -> items(candidates.orEmpty(), key = { it.ref }) { track ->
                    VersionRow(track, chosen = track.ref == (manual ?: automatic)?.ref) { onChoose(track) }
                }
            }
        }
    }
}

@Composable
private fun VersionAction(label: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().pressable(onClick = onClick).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.accent)
    }
}

/** Суффикс с версией часто самый важный. Заголовок переносится без обрезки. */
@Composable
private fun VersionRow(track: Track, chosen: Boolean = false, onClick: (() -> Unit)? = null) {
    val action = if (onClick == null) Modifier else Modifier.semantics { selected = chosen }.pressable(onClick = onClick)
    Row(
        modifier = Modifier.fillMaxWidth().then(action).heightIn(min = 48.dp).padding(vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(track.coverUrl, 44.dp, 8.dp)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
            Text(track.title, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text)
            Text(track.artist, style = TypeScale.small.style(), color = Theme.textSecondary)
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) {
                ServiceRegistry.serviceOf(track.ref)?.let { ServiceBadge(it, 16.dp) }
                if (track.explicit) ExplicitBadge()
                if (track.durationMs > 0) Text(formatDuration(track.durationMs), style = TypeScale.meta.style(), color = Theme.textSecondary)
            }
        }
        if (onClick != null) Icon(
            painterResource(if (chosen) R.drawable.ic_check else R.drawable.ic_chevron_right),
            contentDescription = null,
            tint = if (chosen) Theme.accent else Theme.textSecondary,
            modifier = Modifier.size(20.dp),
        )
    }
}

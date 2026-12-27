package com.folzy.sonar.features.home

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.home.ReleaseGroup
import com.folzy.sonar.core.home.ReleaseMath
import com.folzy.sonar.core.home.ReleaseNotifier
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.net.OfflineFlag
import com.folzy.sonar.features.settings.ToggleRow
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.DialogButton
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.CancellationException

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MissedReleasesSheet(owner: Long, close: () -> Unit, open: (ReleaseGroup) -> Unit) {
    var seen by remember(owner) { mutableStateOf(ReleaseNotifier.viewed()) }
    var groups by remember(owner) { mutableStateOf<List<ReleaseGroup>?>(null) }
    var failed by remember(owner) { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var onlyNew by remember { mutableStateOf(true) }
    var tracks by remember { mutableStateOf(false) }
    LaunchedEffect(owner, retry) {
        failed = false
        groups = null
        try {
            groups = ReleaseNotifier.missed(owner)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    fun mark(rows: List<ReleaseGroup>) {
        ReleaseNotifier.markViewed(owner, rows)
        seen = ReleaseNotifier.viewed()
    }
    fun unread(group: ReleaseGroup) = !ReleaseMath.groupKnown(group, seen)
    val rows = groups.orEmpty().filter { (!onlyNew || unread(it)) && (!tracks || it.kind != ReleaseGroup.Kind.Album) }
    ModalBottomSheet(onDismissRequest = close, containerColor = Theme.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        LazyColumn(contentPadding = PaddingValues(horizontal = Sp.s4, vertical = Sp.s3),
            verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
            item {
                Text(t("Пропущенные релизы"), color = Theme.text, style = TypeScale.sub.style())
                ToggleRow(R.drawable.ic_check, t("Непросмотренные"), null, onlyNew, { onlyNew = it })
                ToggleRow(R.drawable.ic_play, t("Только треки"), null, tracks, { tracks = it })
            }
            if (rows.isEmpty()) item {
                val message = when {
                    OfflineFlag.isOn -> t("Нет сети")
                    failed -> t("Не удалось загрузить данные. Попробуй еще раз.")
                    groups == null -> t("Загрузка…")
                    else -> t("Нет совпадений с фильтрами")
                }
                Text(message, color = Theme.textSecondary, style = TypeScale.small.style())
                if (failed || OfflineFlag.isOn) DialogButton(t("Повторить"), { retry++ })
            }
            items(rows, key = { it.key }) { group ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Row(Modifier.weight(1f).clickable {
                        if (owner == SonarApp.account.ownerGeneration.value) {
                            mark(listOf(group))
                            open(group)
                        }
                    }.padding(vertical = Sp.s1), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
                        CoverImage(group.coverUrl, 48.dp, 10.dp)
                        Column {
                            Text(group.title, color = Theme.text)
                            Text(group.artist + " · " + group.released, color = Theme.textSecondary, style = TypeScale.small.style())
                        }
                    }
                    if (unread(group)) CircleButton(R.drawable.ic_check, t("Отметить просмотренным") + " · " + group.title,
                        { mark(listOf(group)) }, size = 44.dp, iconSize = 18.dp)
                }
            }
            if (rows.any { unread(it) }) item {
                DialogButton(t("Отметить все просмотренными"), { mark(rows) })
            }
        }
    }
}

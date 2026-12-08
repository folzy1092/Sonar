package com.folzy.sonar.features.offline

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.offline.OfflineGroup
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.TrackRow
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Лист группы офлайн-Главной (`OfflineGroupSheet` iPhone): обложка, название, «Исполнитель · N треков» и сами треки.
// Тап по треку играет группу с этого места и закрывает лист. Меню трека — общий хост приложения: его лист открывается
// поверх этого.

private val CoverSide = 84.dp
private val CoverRadius = 12.dp
private const val TITLE_LINES = 2

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OfflineGroupSheet(
    group: OfflineGroup,
    currentRef: String?,
    onPlay: (tracks: List<Track>, index: Int) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = Theme.background) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = Sp.gutter)) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = Sp.s3),
                horizontalArrangement = Arrangement.spacedBy(Sp.s4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CoverImage(group.cover, CoverSide, CoverRadius)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                    Text(
                        group.title,
                        style = TypeScale.sub.style(FontWeight.SemiBold),
                        color = Theme.text,
                        maxLines = TITLE_LINES,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(OfflineHomeLogic.sheetSubtitle(group), style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 1)
                }
            }
            LazyColumn {
                itemsIndexed(group.tracks, key = { index, track -> "$index-${track.ref}" }) { index, track ->
                    TrackRow(
                        track = track,
                        playing = track.ref == currentRef,
                        onClick = {
                            onPlay(group.tracks, index)
                            onDismiss()
                        },
                    )
                }
            }
        }
    }
}

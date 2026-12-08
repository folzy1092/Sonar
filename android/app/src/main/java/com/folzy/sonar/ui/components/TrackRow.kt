package com.folzy.sonar.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Строка трека компактного вида — порт `TrackRow` iPhone (`DesignSystem/Components/TrackRow.swift`): высота от 56,
// обложка 44, название `body` medium, исполнитель `small`, длительность `meta` простым текстом. Меню «⋯», свайпы и
// значки «скачан / удалён» — с этапами плеера и медиатеки (A2/A3).

val TrackCoverSide = 44.dp
private val RowMinHeight = 56.dp
private val CoverRadius = 6.dp
private val DurationMinWidth = 32.dp
private val ExplicitSide = 13.dp
private const val UNAVAILABLE_ALPHA = 0.4f
private const val EXPLICIT_SP = 9f

/** @param playing идёт ли этот трек — название акцентом; плеер подключит A2. */
@Composable
fun TrackRow(track: Track, onClick: () -> Unit, modifier: Modifier = Modifier, playing: Boolean = false) {
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = RowMinHeight)
            .graphicsLayer { alpha = if (track.available) 1f else UNAVAILABLE_ALPHA }
            .pressable(scale = 0.98f, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(track.coverUrl, TrackCoverSide, CoverRadius)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            Text(
                text = track.title,
                style = TypeScale.body.style(FontWeight.Medium),
                color = if (playing) Theme.accent else Theme.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                if (track.explicit) ExplicitBadge()
                Text(
                    text = track.artist,
                    style = TypeScale.small.style(),
                    color = Theme.textSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Text(
            text = formatDuration(track.durationMs),
            style = TypeScale.meta.style(mono = true),
            color = Theme.textTertiary,
            textAlign = TextAlign.End,
            maxLines = 1,
            modifier = Modifier.widthIn(min = DurationMinWidth),
        )
    }
}

/** Квадратик «E» — явный текст. */
@Composable
private fun ExplicitBadge() {
    Box(
        Modifier.size(ExplicitSide).background(Theme.textSecondary, RoundedCornerShape(3.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = "E",
            style = TypeScale.meta.style(FontWeight.Bold).copy(fontSize = EXPLICIT_SP.sp),
            color = Theme.background,
            maxLines = 1,
        )
    }
}

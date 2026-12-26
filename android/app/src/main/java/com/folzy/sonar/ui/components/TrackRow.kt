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
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.library.RemovedTracks
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeGrid
import com.folzy.sonar.ui.theme.TypeScale

// Строка трека компактного вида — порт `TrackRow` iPhone (`DesignSystem/Components/TrackRow.swift`): высота от 56,
// обложка 44, название `body` medium, исполнитель `small`, длительность `meta` простым текстом, «⋯» 20 в отдельной Android-цели 48×48. Меню трека
// открывают «⋯» и долгое нажатие (как на iPhone) — через `LocalTrackMenu`. Значок «скачан» и кольцо прогресса —
// `TrackRowBadge`; недоступный в офлайне трек приглушён. Свайпы — на экранах списков. ✕ у удалённых на SoundCloud — `RemovedTracks` (правило CLAUDE.md). ♥ в строке на iPhone нет (лайк — в меню
// и жесте), поэтому и здесь нет.

val TrackCoverSide = 44.dp
private val RowMinHeight = 56.dp
private val CoverRadius = 6.dp
private val DurationMinWidth = 32.dp
private val ExplicitSide = 13.dp
private val RemovedIconSide = 14.dp
// A separate 48dp menu target avoids competing with the neighboring play action.
private val MoreWidth = 48.dp
private val MoreHeight = 48.dp
private val MoreIconSide = 20.dp
private const val EXPLICIT_SP = 9f

/** Открыть меню трека: ставит `TrackMenuHost` в корне. [remove] — «Удалить из плейлиста» для строки своего плейлиста. */
fun interface TrackMenuOpener {
    fun open(track: Track, remove: (() -> Unit)?)

    /** The full player can also show the format currently decoded for this track. */
    fun openPlayer(track: Track) = open(track, null)
}

/** Нет хоста (превью) — у строки нет ни «⋯», ни долгого нажатия. */
val LocalTrackMenu = staticCompositionLocalOf<TrackMenuOpener?> { null }

/** На цветном фоне обложки у подписей свой контраст. Обычные списки сохраняют цвета темы. */
data class TrackRowColors(
    val secondary: Color,
    val duration: Color = secondary,
    val title: Color? = null,
    val coverAlpha: Float = 1f,
)

/**
 * @param playing идёт ли этот трек — название акцентом.
 * @param dense сетка Главной и очереди с областью нажатия не меньше 48 dp.
 * @param onRemove убрать трек из списка, где он показан (свой плейлист) — пункт «Удалить из плейлиста» в меню.
 */
@Composable
fun TrackRow(
    track: Track,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    playing: Boolean = false,
    dense: Boolean = false,
    colors: TrackRowColors? = null,
    onRemove: (() -> Unit)? = null,
) {
    val rowHeight = if (dense) TypeGrid.rowMinHeight else RowMinHeight
    val multiline = dense && LocalDensity.current.fontScale >= 1.35f
    val removed = isRemoved(track.ref)
    val badge = rememberTrackBadge(track.ref)
    val rowAlpha = rememberRowAlpha(track.ref, track.available)
    val secondary = colors?.secondary ?: Theme.textSecondary
    val menu = LocalTrackMenu.current
    val haptics = LocalHapticFeedback.current
    val openMenu: (() -> Unit)? = menu?.let { opener -> { opener.open(track, onRemove) } }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = rowHeight)
            .graphicsLayer { alpha = rowAlpha },
        horizontalArrangement = Arrangement.spacedBy(Sp.s1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .heightIn(min = rowHeight)
                .pressable(
                    scale = 0.98f,
                    onLongClick = openMenu?.let { open ->
                        {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            open()
                        }
                    },
                    onClick = onClick,
                ),
            horizontalArrangement = Arrangement.spacedBy(if (dense) TypeGrid.rowGap else Sp.s3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CoverImage(
                track.coverUrl, if (dense) TypeGrid.rowCover else TrackCoverSide, CoverRadius,
                modifier = Modifier.alpha(colors?.coverAlpha ?: 1f),
            )
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    TrackBadgeView(badge)
                    if (removed) {
                        Icon(
                            painterResource(R.drawable.ic_close),
                            contentDescription = RemovedTracks.label(),
                            tint = Theme.danger,
                            modifier = Modifier.size(RemovedIconSide),
                        )
                    }
                    Text(
                        text = track.title,
                        style = if (dense) TypeGrid.rowTitle else TypeScale.body.style(FontWeight.Medium),
                        color = colors?.title ?: if (playing) Theme.accent else Theme.text,
                        maxLines = if (multiline) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (track.explicit) ExplicitBadge(secondary)
                    Text(
                        text = track.artist,
                        style = TypeScale.small.style(),
                        color = secondary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                text = formatDuration(track.durationMs),
                style = TypeScale.meta.style(mono = true),
                color = colors?.duration ?: if (dense) Theme.textSecondary else Theme.textTertiary,
                textAlign = TextAlign.End,
                maxLines = 1,
                modifier = Modifier.widthIn(min = DurationMinWidth),
            )
        }
        if (openMenu != null) MoreButton(openMenu, secondary)
    }
}

/** «⋯» справа: то же меню, что у долгого нажатия. */
@Composable
private fun MoreButton(onClick: () -> Unit, tint: Color) {
    Box(Modifier.size(MoreWidth, MoreHeight).pressable(scale = 0.85f, onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(
            painterResource(R.drawable.ic_more_h),
            contentDescription = t("Меню трека"),
            tint = tint,
            modifier = Modifier.size(MoreIconSide),
        )
    }
}

/** Удалён ли трек на SoundCloud (метку ставит плеер при 404, живёт в `SonarApp.removedTracks`). В превью меток нет. */
@Composable
private fun isRemoved(ref: String): Boolean {
    if (LocalInspectionMode.current) return false
    val marked by SonarApp.removedTracks.refs.collectAsState()
    return ref in marked
}

/** Квадратик «E» — явный текст. */
@Composable
internal fun ExplicitBadge(tint: Color = Theme.textSecondary) {
    Box(
        Modifier.size(ExplicitSide).background(tint, RoundedCornerShape(3.dp)),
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

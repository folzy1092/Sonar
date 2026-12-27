package com.folzy.sonar.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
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
import com.folzy.sonar.playback.PlaylistOrigin
import com.folzy.sonar.ui.format.formatDuration
import com.folzy.sonar.ui.theme.LibraryDensity
import com.folzy.sonar.ui.theme.LocalTypeGrid
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.TrackRowStyle
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeGrid
import com.folzy.sonar.ui.theme.TypeScale

// Строка трека компактного вида — порт `TrackRow` iPhone (`DesignSystem/Components/TrackRow.swift`): высота от 56,
// обложка 44, название `body` medium, исполнитель `small`, длительность `meta` простым текстом, «⋯» 20 в отдельной Android-цели 48×48. Меню трека
// открывают «⋯» и долгое нажатие (как на iPhone) — через `LocalTrackMenu`. Значок «скачан» и кольцо прогресса —
// `TrackRowBadge`; недоступный в офлайне трек приглушён. Свайпы — на экранах списков. ✕ у удалённых на SoundCloud — `RemovedTracks` (правило CLAUDE.md). ♥ в строке на iPhone нет (лайк — в меню
// и жесте), поэтому и здесь нет.

private val ExplicitSide = 13.dp
private val RemovedIconSide = 14.dp
private const val EXPLICIT_SP = 9f

/** Открыть меню трека: ставит `TrackMenuHost` в корне. [remove] — «Удалить из плейлиста» для строки своего плейлиста. */
fun interface TrackMenuOpener {
    fun open(track: Track, remove: (() -> Unit)?)
    fun openChecked(track: Track, remove: (() -> Unit)?, valid: () -> Boolean, origin: PlaylistOrigin?) {
        if (valid()) open(track, remove)
    }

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
 * @param libraryDensity только для строк медиатеки. Выбранный шрифт и высота строки независимы.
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
    libraryDensity: LibraryDensity? = null,
    onRemove: (() -> Unit)? = null,
    downloadError: String? = null,
    locked: Boolean = false,
    valid: (() -> Boolean)? = null,
    /** Номер вхождения и действия TalkBack относятся к кнопке воспроизведения, не ко всей строке с меню. */
    actionSemantics: Modifier = Modifier,
    playlistOrigin: (() -> PlaylistOrigin?)? = null,
) {
    val metrics = libraryDensity ?: if (dense) LibraryDensity.Compact else LibraryDensity.Normal
    val grid = dense || (libraryDensity != null && LocalTypeGrid.current.enabled)
    val stacked = TrackRowStyle.stacked(LocalDensity.current.fontScale)
    val removed = isRemoved(track.ref)
    val badge = rememberTrackBadge(track.ref)
    val rowAlpha = rememberRowAlpha(track.ref, track.available)
    val secondary = colors?.secondary ?: Theme.textSecondary
    val durationColor = colors?.duration ?: if (grid) Theme.textSecondary else Theme.textTertiary
    val showCover = LocalRowCovers.current
    val motion = if (showCover) LocalCoverMotion.current else null
    val start = androidx.compose.runtime.remember(motion, track.ref, track.coverUrl) {
        if (motion == null) null else CoverPoint(track.ref, TrackRowStyle.coverRadius)
    }
    val menu = LocalTrackMenu.current
    val haptics = LocalHapticFeedback.current
    val context = androidx.compose.ui.platform.LocalContext.current
    val reason = if (locked) t("За лимитом этого плейлиста") else null
    val openMenu: (() -> Unit)? = if (locked) null else menu?.let { opener ->
        { if (valid == null) opener.open(track, onRemove) else opener.openChecked(track, onRemove, valid, playlistOrigin?.invoke()) }
    }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = metrics.rowHeight)
            .graphicsLayer { alpha = rowAlpha },
        horizontalArrangement = Arrangement.spacedBy(Sp.s1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .then(actionSemantics)
                .heightIn(min = metrics.rowHeight)
                .pressable(
                    scale = 0.98f,
                    onLongClick = openMenu?.let { open ->
                        {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            open()
                        }
                    },
                    onClick = {
                        if (reason == null) {
                            if (track.available && !removed && valid?.invoke() != false) motion?.launch(start, expand = false)
                            onClick()
                        }
                        else android.widget.Toast.makeText(context, reason, android.widget.Toast.LENGTH_SHORT).show()
                    },
                ),
            horizontalArrangement = Arrangement.spacedBy(metrics.gap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showCover) CoverImage(
                track.coverUrl, metrics.cover, TrackRowStyle.coverRadius,
                modifier = Modifier.coverStart(start).alpha(if (locked) 0.30f else colors?.coverAlpha ?: 1f),
                onCover = start?.ready,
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
                        style = if (grid) TypeGrid.rowTitle else TrackRowStyle.title,
                        color = if (locked) secondary else colors?.title ?: if (playing) Theme.accent else Theme.text,
                        maxLines = if (stacked) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (track.explicit) ExplicitBadge(secondary)
                    Text(
                        text = track.artist,
                        style = TrackRowStyle.artist,
                        color = secondary,
                        maxLines = if (stacked) 2 else 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (reason != null) Row(horizontalArrangement = Arrangement.spacedBy(Sp.s1), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_lock), contentDescription = null, tint = secondary, modifier = Modifier.size(14.dp))
                    Text(reason, style = TrackRowStyle.artist, color = Theme.text)
                }
                if (downloadError != null) Text(downloadError, style = TrackRowStyle.artist, color = Theme.danger)
                // При крупном тексте время не отнимает место у названия и исполнителя.
                if (stacked) TrackDuration(track.durationMs, durationColor)
            }
            if (!stacked) TrackDuration(track.durationMs, durationColor)
        }
        if (locked && onRemove != null) {
            Box(Modifier.size(TrackRowStyle.menuTarget).pressable(onClick = onRemove), contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_trash), contentDescription = t("Убрать из плейлиста"),
                    tint = secondary, modifier = Modifier.size(TrackRowStyle.menuIcon))
            }
        } else if (openMenu != null) MoreButton(openMenu, secondary)
    }
}

@Composable
private fun TrackDuration(durationMs: Int, color: Color) {
    Text(
        text = formatDuration(durationMs),
        style = TrackRowStyle.duration,
        color = color,
        textAlign = TextAlign.End,
        maxLines = 1,
        modifier = Modifier.widthIn(min = TrackRowStyle.durationWidth),
    )
}

/** «⋯» справа: то же меню, что у долгого нажатия. */
@Composable
private fun MoreButton(onClick: () -> Unit, tint: Color) {
    Box(Modifier.size(TrackRowStyle.menuTarget).pressable(scale = 0.85f, onClick = onClick), contentAlignment = Alignment.Center) {
        Icon(
            painterResource(R.drawable.ic_more_h),
            contentDescription = t("Меню трека"),
            tint = tint,
            modifier = Modifier.size(TrackRowStyle.menuIcon),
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
        Modifier.sizeIn(minWidth = ExplicitSide, minHeight = ExplicitSide).background(tint, RoundedCornerShape(3.dp)),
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

/** Queue-scoped preference; other library rows retain their existing covers. */
internal val LocalRowCovers = androidx.compose.runtime.compositionLocalOf { true }

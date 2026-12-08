package com.folzy.sonar.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.downloads.DownloadState
import com.folzy.sonar.ui.theme.Theme
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Значок «скачан» и кольцо прогресса в строке трека (`TrackRow` iPhone: значок `download` 14 перед названием; кольцо — своё,
// у iPhone прогресс виден только в меню трека) и приглушение недоступного в офлайне. Правила — `TrackRowBadge`.

/** Что нарисовать перед названием. */
sealed interface TrackBadge {
    data object None : TrackBadge

    /** Скачан — значок. */
    data object Done : TrackBadge

    /** В очереди (0) или качается: кольцо. */
    data class Ring(val progress: Float) : TrackBadge
}

object TrackRowBadge {
    /** Прозрачность недоступного трека — как `.opacity(0.4)` iPhone для `!available`. */
    const val UNAVAILABLE_ALPHA = 0.4f

    fun badge(isDownloaded: Boolean, state: DownloadState?): TrackBadge = when (state) {
        is DownloadState.Downloading -> TrackBadge.Ring(state.progress.toFloat().coerceIn(0f, 1f))
        DownloadState.Queued -> TrackBadge.Ring(0f)
        else -> if (isDownloaded) TrackBadge.Done else TrackBadge.None
    }

    /**
     * Прозрачность строки: трек без ссылки (`available = false`) — всегда приглушён; в офлайне приглушён ещё и тот, чего нет
     * на телефоне (экраны списков такие прячут, но строка может попасть в очередь, поиск, шит).
     */
    fun alpha(available: Boolean, offline: Boolean, playsOffline: Boolean): Float =
        if (!available || (offline && !playsOffline)) UNAVAILABLE_ALPHA else 1f
}

private val BadgeSide = 14.dp
private val RingStroke = 2.dp
private const val START_ANGLE = -90f
private const val FULL_CIRCLE = 360f
private const val RING_TRACK_ALPHA = 0.3f

/** Состояние значка трека; в превью (нет `SonarApp`) — пусто. Каждая строка слушает только свой трек. */
@Composable
internal fun rememberTrackBadge(ref: String): TrackBadge {
    if (LocalInspectionMode.current) return TrackBadge.None
    val downloads = SonarApp.downloads
    val state by remember(ref) { downloads.states.map { it[ref] }.distinctUntilChanged() }.collectAsState(initial = downloads.state(ref))
    val done by remember(ref) { downloads.downloaded.map { list -> list.any { it.ref == ref } }.distinctUntilChanged() }
        .collectAsState(initial = downloads.isDownloaded(ref))
    return TrackRowBadge.badge(done, state)
}

/** Недоступный в офлайне трек приглушён: читает флаг офлайна и «играет без сети» только в офлайне. */
@Composable
internal fun rememberRowAlpha(ref: String, available: Boolean): Float {
    if (LocalInspectionMode.current) return TrackRowBadge.alpha(available, offline = false, playsOffline = true)
    val offline by SonarApp.offline.state.collectAsState()
    val downloaded by SonarApp.downloads.downloaded.collectAsState()
    val playsOffline = remember(offline, downloaded, ref) { !offline || SonarApp.offline.isAvailable(ref) }
    return TrackRowBadge.alpha(available, offline, playsOffline)
}

@Composable
internal fun TrackBadgeView(badge: TrackBadge) {
    when (badge) {
        TrackBadge.None -> Unit
        TrackBadge.Done -> Icon(
            painterResource(R.drawable.ic_download),
            contentDescription = null,
            tint = Theme.textTertiary,
            modifier = Modifier.size(BadgeSide),
        )
        is TrackBadge.Ring -> {
            val track = Theme.textTertiary.copy(alpha = RING_TRACK_ALPHA)
            val accent = Theme.accent
            Canvas(Modifier.size(BadgeSide)) {
                val stroke = Stroke(width = RingStroke.toPx(), cap = StrokeCap.Round)
                val inset = stroke.width / 2
                val box = Size(size.width - stroke.width, size.height - stroke.width)
                drawArc(track, 0f, FULL_CIRCLE, useCenter = false, topLeft = Offset(inset, inset), size = box, style = stroke)
                drawArc(accent, START_ANGLE, FULL_CIRCLE * badge.progress, useCenter = false, topLeft = Offset(inset, inset), size = box, style = stroke)
            }
        }
    }
}

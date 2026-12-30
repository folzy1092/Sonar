package com.folzy.sonar.features.library

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.importer.ImportHead
import com.folzy.sonar.core.importer.ImportStatus
import com.folzy.sonar.core.importer.ImportStep
import com.folzy.sonar.core.importer.PlaylistImport
import com.folzy.sonar.core.model.ServiceRegistry
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Части экрана переноса (`ImportScreen.kt`): шапка источника, заголовки блоков, строки «Не нашлись» и «Треки».
// Порт `header`, `missingBlock`, `tracksBlock` из `ImportScreen.swift` iPhone.

private val HeadCover = 96.dp
private val HeadRadius = 16.dp
private val RowCover = 40.dp
private val RowRadius = 8.dp
private val StatusIconSize = 16.dp
private val SourceBadge = 20.dp
private val PairBadge = 16.dp
private const val MISSING_ALPHA = 0.6f

@Composable
fun ImportHeader(head: ImportHead, modifier: Modifier = Modifier) {
    val provider = head.service?.let { ServiceRegistry.info(it).name } ?: head.catalog?.label.orEmpty()
    val kind = if (head.album) t("Альбом") else t("Плейлист")
    Row(modifier.padding(top = Sp.s5), horizontalArrangement = Arrangement.spacedBy(Sp.s4), verticalAlignment = Alignment.CenterVertically) {
        CoverImage(head.coverUrl, HeadCover, HeadRadius)
        Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
            Row(horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) {
                head.service?.let { ServiceBadge(it, SourceBadge) }
                Text("${t(provider)} · $kind", style = TypeScale.meta.style(FontWeight.SemiBold), color = Theme.textSecondary, maxLines = 1)
            }
            Text(
                text = head.title,
                style = TypeScale.sub.style(FontWeight.Bold),
                color = Theme.text,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!head.complete) Text(t("Каталог показал только часть списка. Сохранятся только найденные треки."),
                style = TypeScale.small.style(), color = Theme.textSecondary)
            val owner = head.owner.takeIf { it.isNotEmpty() }
            Text(
                text = listOfNotNull(owner, tracksCount(head.total)).joinToString(" · "),
                style = TypeScale.small.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun BlockTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = TypeScale.sub.style(FontWeight.SemiBold),
        color = Theme.text,
        maxLines = 1,
        modifier = modifier.padding(top = Sp.s6, bottom = Sp.s2),
    )
}

/** Ненайденный трек: обложка, названия и пилюля «Искать вручную» (поиск по «исполнитель название»). */
@Composable
fun MissingRow(track: Track, onSearch: () -> Unit, modifier: Modifier = Modifier, number: Int? = null) {
    Row(
        modifier.fillMaxWidth().pressable(onClick = onSearch).heightIn(min = 48.dp).padding(vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(track.coverUrl, RowCover, RowRadius)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
            TrackTexts(track, number = number)
            Text(
                text = t("Искать вручную"),
                style = TypeScale.meta.style(FontWeight.SemiBold),
                color = Theme.text,
                modifier = Modifier.background(Theme.raised, CircleShape).padding(horizontal = Sp.s3, vertical = Sp.s2),
            )
        }
    }
}

/** Строка источника: шага нет — «Ищу…» (пока идёт поиск), ненайденный — ✕, с парой — бейдж сервиса пары, иначе ✓ «Как есть». */
@Composable
fun SourceRow(
    track: Track,
    step: ImportStep?,
    running: Boolean,
    modifier: Modifier = Modifier,
    number: Int? = null,
    repeatOf: Int? = null,
    ambiguous: Boolean = false,
    manual: Boolean = false,
    onChoose: (() -> Unit)? = null,
) {
    val missing = step?.status == ImportStatus.Missing
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp)
            .then(if (onChoose == null) Modifier else Modifier.pressable(onClick = onChoose))
            .padding(vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(Sp.s3),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(track.coverUrl, RowCover, RowRadius, Modifier.alpha(if (missing) MISSING_ALPHA else 1f))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
            TrackTexts(track, number = number)
            StatusLine(track, step, running)
            if (ambiguous) Text(
                t("Для разных треков выбрана одна версия. Проверь совпадение."),
                style = TypeScale.meta.style(), color = Theme.textSecondary,
            ) else if (repeatOf != null) Text(
                t("Повтор строки {n}", mapOf("n" to repeatOf.toString())),
                style = TypeScale.meta.style(), color = Theme.textSecondary,
            )
            if (manual) Text(t("Выбрано вручную"), style = TypeScale.meta.style(), color = Theme.textSecondary)
            if (onChoose != null) Text(t("Выбрать версию"), style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.accent)
        }
    }
}

@Composable
private fun TrackTexts(track: Track, modifier: Modifier = Modifier, number: Int? = null) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val title = if (number == null) track.title else "$number · ${track.title}"
        Text(title, style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(track.artist, style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StatusLine(track: Track, step: ImportStep?, running: Boolean) {
    val pair = PlaylistImport.pair(step, track)
    Row(horizontalArrangement = Arrangement.spacedBy(Sp.s1), verticalAlignment = Alignment.CenterVertically) {
        when {
            step == null -> if (running) StatusText(t("Ищу…"), Theme.textTertiary)
            step.status == ImportStatus.Missing -> {
                StatusIcon(R.drawable.ic_close, Theme.danger)
                StatusText(t("Не нашёлся"), Theme.danger)
            }
            pair != null -> {
                ServiceRegistry.serviceOf(pair.ref)?.let { ServiceBadge(it, PairBadge) }
                StatusText("${pair.artist} — ${pair.title}", Theme.textSecondary)
            }
            else -> {
                StatusIcon(R.drawable.ic_check, Theme.success)
                StatusText(t("Как есть"), Theme.textSecondary)
            }
        }
    }
}

@Composable
private fun StatusIcon(icon: Int, tint: androidx.compose.ui.graphics.Color) {
    Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(StatusIconSize))
}

@Composable
private fun StatusText(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(text, style = TypeScale.meta.style(), color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

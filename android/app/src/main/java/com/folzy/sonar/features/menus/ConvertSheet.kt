package com.folzy.sonar.features.menus

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.model.Service
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.core.providers.ConvertResult
import com.folzy.sonar.core.providers.Converter
import com.folzy.sonar.core.providers.MusicCore
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.ListenCapsule
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.format.tracksCount
import com.folzy.sonar.ui.theme.Ctl
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.launch

// «Конвертировать на другой сервис» — порт `ConvertSheet` iPhone (`Features/Menus/ConvertSheet.swift`): для каждого трека
// ищется пара на выбранном сервисе (`Converter` поверх `TrackMatch`: артист, название, длительность ±3 с). Итог — сколько
// нашлось и кого нет; найденное можно сразу слушать или добавить в Любимые. Лист открывает меню списка (`ListToolsMenu`,
// как «⋯» плейлиста на iPhone) и конвертирует весь список. Сервисы — те же три, что в `Service`, как на iPhone.
// **Менять в обоих местах: iOS, Android.**

private val ServiceChipPadding = 20.dp
private val MissingCoverSide = 40.dp
private val MissingCoverRadius = 8.dp
private const val DISABLED_ALPHA = 0.5f
private const val RUNNING_ALPHA = 0.7f

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConvertSheet(
    title: String,
    tracks: List<Track>,
    core: MusicCore,
    isLiked: (Track) -> Boolean,
    onLike: (Track) -> Unit,
    onPlay: (List<Track>, String) -> Unit,
    onSay: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var target by remember { mutableStateOf(Service.Yandex) }
    var running by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<ConvertResult?>(null) }

    fun run() {
        running = true
        val service = target
        scope.launch {
            val converted = Converter.convert(tracks, service, core)
            result = converted
            running = false
        }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(Modifier.verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = Sp.gutter)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(t("Конвертировать"), style = TypeScale.h2.style(), color = Theme.text, modifier = Modifier.weight(1f))
                CircleButton(R.drawable.ic_close, t("Закрыть"), onDismiss, size = 44.dp, iconSize = 20.dp)
            }
            Text(
                text = "«$title» · " + tracksCount(tracks.size),
                style = TypeScale.body.style(),
                color = Theme.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Sp.s1),
            )
            // сервисов три и больше — капсулы по ширине названия, лента прокручивается
            Row(
                Modifier.fillMaxWidth().padding(top = Sp.s6).horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                for (service in Service.entries) {
                    ServiceChip(t(service.title), selected = target == service, enabled = !running) {
                        target = service
                        result = null
                    }
                }
            }
            val done = result
            if (done != null) {
                Summary(done, tracks.size, title, target, isLiked, onLike, onPlay, onSay, onDismiss)
                if (done.failed.isNotEmpty()) {
                    Text(t("{service} не ответил", mapOf("service" to t(target.title))), style = TypeScale.body.style(), color = Theme.textSecondary)
                    for (track in done.failed) MissingRow(track)
                    ListenCapsule(title = t("Повторить"), icon = R.drawable.ic_refresh, onClick = {
                        if (!running) { result = null; run() }
                    }, enabled = !running, modifier = Modifier.fillMaxWidth().padding(top = Sp.s3))
                }
            } else {
                ListenCapsule(
                    title = ConvertLogic.searchTitle(running, t(target.title)),
                    icon = R.drawable.ic_transfer,
                    onClick = ::run,
                    enabled = !running && tracks.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().padding(top = Sp.s6).graphicsLayer { alpha = if (running) RUNNING_ALPHA else 1f },
                )
                if (running) {
                    Box(Modifier.fillMaxWidth().padding(top = Sp.s5), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Theme.textSecondary, modifier = Modifier.size(28.dp), strokeWidth = 2.dp)
                    }
                }
            }
            Spacer(Modifier.height(Sp.s6))
        }
    }
}

@Composable
private fun ServiceChip(name: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .heightIn(min = Ctl.l)
            .graphicsLayer { alpha = if (enabled) 1f else DISABLED_ALPHA }
            .pressable(scale = 0.94f, enabled = enabled, onClick = onClick)
            .background(if (selected) Theme.accent else Theme.raised, CircleShape)
            .padding(horizontal = ServiceChipPadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = name,
            style = TypeScale.body.style(FontWeight.SemiBold),
            color = if (selected) Theme.accentInk else Theme.text,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun Summary(
    result: ConvertResult,
    total: Int,
    title: String,
    target: Service,
    isLiked: (Track) -> Boolean,
    onLike: (Track) -> Unit,
    onPlay: (List<Track>, String) -> Unit,
    onSay: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    Column(Modifier.padding(top = Sp.s6), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
        Text(ConvertLogic.summary(result, total), style = TypeScale.sub.style(FontWeight.SemiBold), color = Theme.text)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
            ListenCapsule(
                title = t("Слушать"),
                icon = R.drawable.ic_play_fill,
                onClick = {
                    onPlay(result.found, title + " · " + t(target.title))
                    onDismiss()
                },
                enabled = result.found.isNotEmpty(),
                modifier = Modifier.weight(1f),
            )
            Box(Modifier.graphicsLayer { alpha = if (result.found.isNotEmpty()) 1f else DISABLED_ALPHA }) {
                CircleButton(
                    icon = R.drawable.ic_heart,
                    contentDescription = t("Добавить найденное в Любимые"),
                    onClick = {
                        if (result.found.isEmpty()) return@CircleButton
                        val added = ConvertLogic.newLikes(result.found, isLiked)
                        // новый лайк встаёт наверх — кладём с конца, чтобы порядок списка сохранился
                        for (track in added.asReversed()) onLike(track)
                        onSay(ConvertLogic.likedToast(added.size))
                    },
                    size = Ctl.l,
                )
            }
        }
        if (result.missing.isNotEmpty()) {
            Text(t("Не нашлось"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.textSecondary, modifier = Modifier.padding(top = Sp.s2))
            for (track in result.missing) MissingRow(track)
        }
    }
}

@Composable
private fun MissingRow(track: Track) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s3), verticalAlignment = Alignment.CenterVertically) {
        CoverImage(track.coverUrl, MissingCoverSide, MissingCoverRadius)
        Column(Modifier.weight(1f)) {
            Text(track.title, style = TypeScale.body.style(), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist, style = TypeScale.small.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

package com.folzy.sonar.features.player.blend

import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.core.account.FreeTestMode
import com.folzy.sonar.core.blend.SetCurve
import com.folzy.sonar.core.blend.SetEnergy
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.blend.SetBuilder
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.features.library.PlaylistCopy
import com.folzy.sonar.playback.PlaybackService
import com.folzy.sonar.playback.blend.BlendSetItem
import com.folzy.sonar.playback.blend.BlendSetTime
import com.folzy.sonar.playback.blend.SetIssue
import com.folzy.sonar.playback.blend.issue
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.CoverImage
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

// Лист сет-билдера (docs/PACK_2.md §1) — порт `ios/Sonar/Features/Player/SetBuilderSheet.swift` ↔
// `windows/src/app/SetBuilder.svelte`: кривая энергии, прогресс анализа, порядок с темпом и тональностью у каждой строки,
// «гладкий / есть скачки» и действия. Логика — `BlendSetStore` + `SetBuilder` (общий фикстур-тест с ПК). **Менять во всех
// местах.** Сет живёт, пока лист открыт: закрыли — `BlendSetStore.close()` бросает недосчитанные анализы.
// Отличие от iPhone: после «В мои плейлисты» вместо плашки с «Открыть» — тост (на Android общей плашки над листами нет).

private const val COVER_SIDE_DP = 40
private const val COVER_RADIUS_DP = 6
private const val INDEX_WIDTH_DP = 22
private const val DOT_DP = 6
private const val TAG_ALPHA = 0.06f
private const val DISABLED_ALPHA = 0.4f
private const val UNANALYZED_ALPHA = 0.6f
private const val ACTION_HEIGHT_DP = 48
private const val SECONDARY_HEIGHT_DP = 40

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SetBuilderSheet(session: String, source: () -> List<Track>, onDismiss: () -> Unit) {
    val store = SonarApp.blendSets
    val current by store.state.collectAsState()
    if (current.session != session || current.tracks.isEmpty()) return
    val owner = SonarApp.account.ownerGeneration.collectAsState().value
    if (current.ownerGeneration != owner) {
        LaunchedEffect(session) {
            store.ownerChanged(session, owner)
            onDismiss()
        }
        return
    }
    val activity = LocalActivity.current
    // Поворот меняет только окно. Анализ, кривая и порядок остаются у того же стора.
    DisposableEffect(activity, session) {
        onDispose { if (activity?.isChangingConfigurations != true) store.close(session) }
    }
    ModalBottomSheet(
        onDismissRequest = onDismiss, sheetMaxWidth = 720.dp, containerColor = Theme.background,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        SetBuilderContent(source, onDismiss)
    }
}

@Composable
private fun SetBuilderContent(source: () -> List<Track>, onDismiss: () -> Unit) {
    val store = SonarApp.blendSets
    // Обработчики должны сверять именно показанный снимок, а не читать новое значение делегата.
    val state = store.state.collectAsState().value
    var editing by rememberSaveable(state.session) { mutableStateOf(state.energy != null) }
    val shuffled by remember { PlaybackService.state.map { it.shuffle }.distinctUntilChanged() }
        .collectAsState(PlaybackService.state.value.shuffle)
    val offline by SonarApp.offline.state.collectAsState()
    val context = LocalContext.current
    LaunchedEffect(state.session, state.revision, state.analyzing) {
        if (state.minutes > 0 && !state.analyzing && state.timed == null && !state.timeFailed) {
            val bridge = SonarApp.blendBridge
            store.forecast(state, bridge.settings(), bridge.crossfadeSec, bridge.pitchLinked) { ref, duration ->
                SonarApp.lyrics.blendVocals(ref, duration)?.timing
            }
        }
    }
    val result = if (state.analyzing) null else store.result()
    val visible = result ?: state.pending?.result
    val review = rememberSetFileReview(state, result, offline, source)
    val issue = state.issue(result, source(), shuffled, offline) { review?.allows(it) == true }
    val ready = result != null && issue != SetIssue.ORDER && review?.busy != true
    var showPairs by rememberSaveable(state.session) { mutableStateOf(false) }
    var versions by rememberSaveable(state.session) { mutableStateOf(false) }
    if (versions && state.sourceList != null && result != null) {
        SetVersionsSheet(state, source, onDismiss = { versions = false }) {
            editing = store.state.value.energy != null
            versions = false
        }
    }
    fun valid(play: Boolean): Boolean {
        if (state !== store.state.value) return false
        if (offline != SonarApp.offline.isOn) return false
        val latest = state.issue(result, source(), PlaybackService.state.value.shuffle, offline) { ref ->
            review?.allows(ref) == true
        }
        if (latest == null || !play && latest != SetIssue.ORDER) return true
        Toast.makeText(context, t(latest.message), Toast.LENGTH_SHORT).show()
        return false
    }
    // отключено дистанционно (`core/flags/RemoteFlags.kt`): «Играть со сведением» неактивна, «В мои плейлисты» работает
    val blendOff = rememberBlendRemoteOff()
    val deepUser = rememberBlendDeepUser()
    val blendLocked = BlendDeepLock.locked(deepUser)
    val savedText = t("Сохранено в мои плейлисты")
    val copyWord = t("копия")

    BoxWithConstraints(
        Modifier.fillMaxWidth().navigationBarsPadding().padding(start = Sp.gutter, end = Sp.gutter, bottom = Sp.s5),
    ) {
        val rebuildMaxWidth = maxWidth * 0.48f
        val header: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                        Text(store.title, style = TypeScale.sub.style(), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        BlendLabel(t("Кривая энергии"))
                    }
                    BlendPill(
                        if (editing) t("Пресеты") else t("Изменить"), selected = false,
                        modifier = Modifier.widthIn(max = rebuildMaxWidth).heightIn(min = ACTION_HEIGHT_DP.dp),
                    ) { editing = !editing }
                }
                if (editing) {
                    SetEnergyEditor(state.energy ?: SetEnergy.preset(state.curve)) {
                        if (state.session == store.state.value.session) store.setEnergy(it)
                    }
                } else {
                    // Переключение панели не сбрасывает правки, только явный выбор пресета.
                    Curves(selected = state.curve.takeIf { state.energy == null }) {
                        if (state.session == store.state.value.session) store.setCurve(it)
                    }
                }
                BlendLabel(t("Длина сета"))
                BlendChoices(
                    BlendSetTime.lengths,
                    { if (it == 0) t("Весь список") else t("{n} мин", mapOf("n" to it.toString())) },
                    { it == state.minutes }, { if (state.session == store.state.value.session) store.setMinutes(it) },
                )
                BlendScreensLogic.cutNote(state.cut, SetBuilder.MAX_TRACKS)?.let {
                    Text(it, style = TypeScale.meta.style(), color = Theme.textTertiary)
                }
                if (state.pinsDoNotFit) {
                    Text(t("Закреплённые места не помещаются. Оставили прежний порядок."),
                        style = TypeScale.small.style(), color = Theme.text)
                } else if (state.timeFailed) {
                    Text(t("Не удалось узнать скорость треков. Выбери длительность ещё раз."),
                        style = TypeScale.small.style(), color = Theme.textSecondary)
                }
                if (state.analyzing) {
                    Analyzing(state.done, state.total)
                } else if (state.minutes != 0) {
                    val forecast = state.timed
                    when {
                        forecast == null && state.timeFailed -> Unit
                        forecast == null -> Text(
                            t("Считаю длительность…"), style = TypeScale.small.style(), color = Theme.textSecondary,
                            minLines = state.pending?.let {
                                BlendScreensLogic.forecastLines(it, state.minutes, SonarApp.blendBridge.shuffledOrRepeated).size
                            } ?: 1,
                        )
                        else -> {
                            val lines = BlendScreensLogic.forecastLines(forecast, state.minutes, SonarApp.blendBridge.shuffledOrRepeated)
                            Column(verticalArrangement = Arrangement.spacedBy(Sp.s1)) {
                                Text(lines.first(), style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text)
                                lines.drop(1).forEach { Text(it, style = TypeScale.meta.style(), color = Theme.textSecondary) }
                            }
                        }
                    }
                }
                if (visible != null) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = ACTION_HEIGHT_DP.dp),
                        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            BlendScreensLogic.setSummary(visible)?.let {
                                Text(it, style = TypeScale.small.style(), color = if (visible.jumps > 0) Theme.text else Theme.textSecondary)
                            }
                            if (state.pins.isNotEmpty()) {
                                Text(t("Закреплено {n}", mapOf("n" to state.pins.size.toString())),
                                    style = TypeScale.meta.style(), color = Theme.textSecondary)
                            }
                        }
                        val checkHere = review != null && review.report == null
                        if (review != null && checkHere) {
                            BlendPill(
                                t("Проверить офлайн"), selected = false, enabled = ready,
                                modifier = Modifier.weight(1f).heightIn(min = ACTION_HEIGHT_DP.dp),
                            ) { review.check() }
                        }
                        if (visible.analyzed >= 2) {
                            BlendPill(
                                t("Пересобрать"), selected = false, enabled = store.canRebuild(),
                                modifier = (if (checkHere) Modifier.weight(1f) else Modifier.widthIn(max = rebuildMaxWidth))
                                    .heightIn(min = ACTION_HEIGHT_DP.dp),
                            ) { if (state === store.state.value) store.rebuild() }
                        }
                    }
                    if (review != null && issue != SetIssue.ORDER) SetOfflinePanel(review, rebuildMaxWidth)
                    SetMapButton(showPairs, !blendOff && !blendLocked, { showPairs = it })
                    if (state.sourceList != null) {
                        BlendPill(t("Версии сета"), false, Modifier.fillMaxWidth().heightIn(min = ACTION_HEIGHT_DP.dp),
                            enabled = ready) { versions = true }
                    }
                }
            }
        }
        val footer: @Composable () -> Unit = {
            Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
                if (issue == SetIssue.UNAVAILABLE && offline) {
                    if (review?.report != null) {
                        Text(t("Недоступно в офлайне"), style = TypeScale.small.style(), color = Theme.text)
                    }
                } else if (issue != null) {
                    Text(t(issue.message), style = TypeScale.small.style(), color = Theme.text)
                } else if (blendOff) {
                    Text(BlendScreensLogic.remoteOffNote(), style = TypeScale.meta.style(), color = Theme.textTertiary)
                } else if (blendLocked) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
                        Icon(painterResource(R.drawable.ic_lock), contentDescription = null, modifier = Modifier.size(16.dp),
                            tint = Theme.textSecondary)
                        Text(FreeTestMode.deepReason(FreeTestMode.activeFor(deepUser?.id)),
                            style = TypeScale.meta.style(), color = Theme.textSecondary)
                    }
                }
                Actions(
                    ready = ready,
                    canPlay = ready && issue == null && !blendOff && !blendLocked,
                    onPlay = {
                        review?.beforePlay(onTimingChanged = {
                            Toast.makeText(context, t("Скорость или переходы изменились. Проверь длительность ещё раз."),
                                Toast.LENGTH_SHORT).show()
                        }) {
                            SonarApp.account.withCurrentOwner(state.ownerGeneration) {
                                if (valid(play = true)) store.play(SonarApp.blendBridge)
                            }
                            if (store.state.value.session != state.session) onDismiss()
                        }
                    },
                    onCancel = onDismiss,
                    onSave = save@{
                        if (!valid(play = false)) return@save
                        val saved = SonarApp.account.withCurrentOwner(state.ownerGeneration) {
                            store.save { set ->
                                val playlists = SonarApp.playlists
                                val name = PlaylistCopy.copyName(set.name, playlists.playlists.value.map { it.name }, copyWord)
                                playlists.createSetCopy(name, set.tracks) != null
                            }
                        }
                        if (saved == true) {
                            Toast.makeText(context, savedText, Toast.LENGTH_SHORT).show()
                            onDismiss()
                        }
                    },
                )
            }
        }
        // Одна область прокрутки. При малой высоте или крупном тексте не перекрываем список кнопками.
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val inline = maxHeight < (340 * scale).dp
        val stackTags = maxWidth < (312 * scale).dp
        val rows = remember(visible, state.session) { visible?.let { store.rows(it) }.orEmpty() }
        Column(verticalArrangement = Arrangement.spacedBy(Sp.s3)) {
            // Высота листа не меняется, пока вместо списка идёт расчёт длительности.
            LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                item(key = "builder-controls") { Box(Modifier.padding(bottom = Sp.s3)) { header() } }
                itemsIndexed(rows, key = { _, item -> requireNotNull(item.row.slot) }) { index, item ->
                    val slot = requireNotNull(item.row.slot)
                    SetRow(index, item, pinned = slot in state.pins, stackTags = stackTags, enabled = result != null) {
                        if (state === store.state.value) store.toggle(slot)
                    }
                }
                if (inline) item(key = "builder-actions") { Box(Modifier.padding(top = Sp.s3)) { footer() } }
            }
            if (!inline) footer()
        }
    }
}

@Composable
private fun Curves(selected: SetCurve?, onPick: (SetCurve) -> Unit) {
    BlendChoices(SetCurve.entries, { t(it.title) }, { it == selected }, onPick)
}

@Composable
private fun Analyzing(done: Int, total: Int) {
    Column(Modifier.fillMaxWidth().padding(vertical = Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(BlendScreensLogic.analyzingText(done, total), style = TypeScale.small.style(mono = true), color = Theme.text)
        LinearProgressIndicator(
            progress = { done.toFloat() / maxOf(total, 1) },
            modifier = Modifier.fillMaxWidth(),
            color = Theme.accent,
            trackColor = Theme.raisedHigh,
        )
        Text(t("Темп, тональность и энергия считаются один раз и запоминаются"), style = TypeScale.meta.style(), color = Theme.textTertiary)
    }
}

@Composable
private fun SetRow(index: Int, item: BlendSetItem, pinned: Boolean, stackTags: Boolean, enabled: Boolean, toggle: () -> Unit) {
    val row = item.row
    val track = item.track
    val description = t(
        if (pinned) "Открепить «{title}» с места {n}" else "Закрепить «{title}» на месте {n}",
        mapOf("title" to track.title, "n" to (index + 1).toString()),
    )
    Row(
        Modifier.fillMaxWidth().padding(vertical = Sp.s1).alpha(if (enabled) 1f else DISABLED_ALPHA),
        horizontalArrangement = Arrangement.spacedBy(Sp.s2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "${index + 1}",
            style = TypeScale.meta.style(mono = true),
            color = Theme.textTertiary,
            textAlign = TextAlign.End,
            modifier = Modifier.widthIn(min = INDEX_WIDTH_DP.dp),
        )
        Box(Modifier.alpha(if (row.analyzed) 1f else UNANALYZED_ALPHA)) {
            CoverImage(track.coverUrl, COVER_SIDE_DP.dp, COVER_RADIUS_DP.dp)
        }
        Column(Modifier.weight(1f)) {
            Text(track.title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(track.artist, style = TypeScale.meta.style(), color = Theme.textSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (stackTags) Row(horizontalArrangement = Arrangement.spacedBy(Sp.s1)) { Tags(item) }
        }
        if (!stackTags) Tags(item)
        if (row.jump) {
            Box(
                Modifier
                    .size(DOT_DP.dp)
                    .background(Theme.danger, CircleShape)
                    .semantics { contentDescription = t("Скачок по темпу или тональности") },
            )
        }
        CircleButton(
            icon = if (pinned) R.drawable.ic_pin_fill else R.drawable.ic_pin,
            contentDescription = description, onClick = toggle, enabled = enabled,
            modifier = Modifier.semantics { selected = pinned }, size = ACTION_HEIGHT_DP.dp,
        )
    }
}

@Composable
private fun Tags(item: BlendSetItem) {
    val row = item.row
    if (row.analyzed) {
        Tag(BlendScreensLogic.bpmText(row.bpm), Theme.textSecondary)
        Tag(BlendScreensLogic.keyText(row.key), Theme.text)
    } else {
        Tag(t("без анализа"), Theme.textTertiary)
    }
}

@Composable
private fun Tag(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(
        text,
        style = TypeScale.meta.style(mono = true),
        color = color,
        maxLines = 1,
        modifier = Modifier
            .background(Theme.text.copy(alpha = TAG_ALPHA), CircleShape)
            .padding(horizontal = Sp.s2, vertical = 2.dp),
    )
}

@Composable
private fun Actions(ready: Boolean, canPlay: Boolean, onPlay: () -> Unit, onCancel: () -> Unit, onSave: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = ACTION_HEIGHT_DP.dp)
                .alpha(if (canPlay) 1f else DISABLED_ALPHA)
                .pressable(scale = 0.96f, enabled = canPlay, onClick = onPlay)
                .background(Theme.text, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text(t("Играть со сведением"), style = TypeScale.body.style(FontWeight.SemiBold), color = Theme.accentInk)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            Secondary(t("Отмена"), enabled = true, modifier = Modifier.weight(1f), onClick = onCancel)
            Secondary(t("В мои плейлисты"), enabled = ready, modifier = Modifier.weight(1f), onClick = onSave)
        }
    }
}

@Composable
private fun Secondary(title: String, enabled: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .heightIn(min = SECONDARY_HEIGHT_DP.dp)
            .alpha(if (enabled) 1f else DISABLED_ALPHA)
            .pressable(scale = 0.96f, enabled = enabled, onClick = onClick)
            .background(Theme.text.copy(alpha = TAG_ALPHA), CircleShape)
            .padding(horizontal = Sp.s2),
        contentAlignment = Alignment.Center,
    ) {
        Text(title, style = TypeScale.small.style(FontWeight.SemiBold), color = Theme.text, textAlign = TextAlign.Center)
    }
}

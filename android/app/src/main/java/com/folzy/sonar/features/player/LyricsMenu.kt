package com.folzy.sonar.features.player

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.rememberCoroutineScope
import com.folzy.sonar.core.lyrics.EditionWarning
import com.folzy.sonar.core.lyrics.LyricEdition
import com.folzy.sonar.core.lyrics.LyricsQuery
import com.folzy.sonar.core.net.OfflineFlag
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.rotate
import com.folzy.sonar.core.lyrics.LyricMark
import com.folzy.sonar.core.lyrics.LyricsDrift
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.core.lyrics.LyricsClock
import com.folzy.sonar.core.lyrics.LyricsServer
import com.folzy.sonar.core.lyrics.LyricsState
import com.folzy.sonar.core.lyrics.LyricsStore
import com.folzy.sonar.core.model.Track
import com.folzy.sonar.ui.components.CircleButton
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Меню текста — порт `LyricsMenuSheet` iPhone (`ios/Sonar/Features/Player/LyricsMenuSheet.swift`), только то, что есть на
// Android: сдвиг времени линейкой ±2 с (двойной тап — к нулю; кнопки − / + — на 100 мс), «Найти текст заново» и пометка
// «Текст добавлен в Sonar». **Менять в обоих местах: iOS, Android.** Перевод и транслитерация — не перенесены. Открывается долгим нажатием на текст (как на iPhone).

private val OffsetLabelMinWidth = 70.dp
private val NudgeSide = 44.dp
private val NudgeIcon = 18.dp
private val TextButtonHeight = 44.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricsMenuSheet(track: Track, store: LyricsStore, position: () -> Double, onReload: () -> Unit, onDismiss: () -> Unit, onCard: (() -> Unit)? = null) {
    val offsets by store.offsets.collectAsState()
    val state by store.state.collectAsState()
    val trackRef by store.trackRef.collectAsState()
    val offset = LyricsClock.offsetFromMs(offsets[track.ref])
    val seconds = t("с")
    val millis = t("мс")
    val own = (state as? LyricsState.Found)?.lyrics?.source == LyricsServer.SOURCE && trackRef == track.ref

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(
            Modifier.navigationBarsPadding().verticalScroll(rememberScrollState()).padding(start = Sp.gutter, end = Sp.gutter, bottom = Sp.s5),
            verticalArrangement = Arrangement.spacedBy(Sp.s3),
        ) {
            if (onCard != null && trackRef == track.ref &&
                (state as? LyricsState.Found)?.lyrics?.lines?.any { !it.isPause && it.text.isNotBlank() } == true) {
                TextAction(t("Карточка со строками"), Theme.text, Modifier.fillMaxWidth(), onCard)
            }
            LyricsAppearanceRows()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                DrumRuler(
                    value = offset,
                    range = -LyricsPaneLogic.OFFSET_RANGE..LyricsPaneLogic.OFFSET_RANGE,
                    step = LyricsPaneLogic.OFFSET_RULER_STEP,
                    description = t("Сдвиг текста"),
                    medium = MEDIUM_STEPS,
                    major = MAJOR_STEPS,
                    label = { value -> LyricsPaneLogic.rulerSecondsLabel(value).let { if (value == 0.0) it else "$it $seconds" } },
                    live = true,
                    onChange = { store.setOffset(it, track.ref) },
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "${LyricsPaneLogic.offsetLabel(offset)} $millis",
                    style = TypeScale.body.style(FontWeight.Medium, mono = true),
                    color = Theme.text,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    modifier = Modifier.widthIn(min = OffsetLabelMinWidth),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Sp.s3)) {
                CircleButton(
                    R.drawable.ic_dash, t("Текст позже"),
                    { store.setOffset(LyricsPaneLogic.nudgedOffset(offset, -1), track.ref) },
                    size = NudgeSide, iconSize = NudgeIcon,
                )
                CircleButton(
                    R.drawable.ic_plus, t("Текст раньше"),
                    { store.setOffset(LyricsPaneLogic.nudgedOffset(offset, 1), track.ref) },
                    size = NudgeSide, iconSize = NudgeIcon,
                )
                if (LyricsPaneLogic.canReset(offset)) {
                    TextAction(t("Сбросить"), Theme.text) { store.setOffset(0.0, track.ref) }
                }
            }
            if (trackRef == track.ref) {
                (state as? LyricsState.Found)?.let { found ->
                    DriftControls(found, position, offset) { store.calibrate(track.ref, found.original, it) }
                }
            }
            val manual by store.manual.collectAsState()
            val offline by OfflineFlag.state.collectAsState()
            val scopeKey = store.editionKey(track.ref)
            if (scopeKey != null && trackRef == track.ref && !track.ref.startsWith("local:")) {
                key(scopeKey, offline) { EditionRows(track, store, scopeKey, manual, offline, offset) }
            }
            if (manual == null && !offline) TextAction(t("Найти текст заново"), Theme.textSecondary, Modifier.fillMaxWidth(), onReload)
            if (own) {
                Text(
                    text = t("Текст добавлен в Sonar"),
                    style = TypeScale.meta.style(),
                    color = Theme.textSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun EditionRows(track: Track, store: LyricsStore, scopeKey: String, manual: LyricEdition?, offline: Boolean, offset: Double) {
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf(emptyList<LyricEdition>()) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    fun runAction(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        note = ""
        scope.launch {
            try { action() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { note = t("Не удалось проверить") }
            finally { busy = false }
        }
    }
    fun choose(row: LyricEdition?) = runAction {
        if (store.choose(track, scopeKey, row)) rows = emptyList()
        else note = t("Не удалось сохранить")
    }
    if (manual != null) {
        Text(t("Версия текста") + " · " + manual.title, style = TypeScale.small.style(), color = Theme.text)
        TextAction(t("Автовыбор"), Theme.textSecondary, Modifier.fillMaxWidth()) { choose(null) }
    }
    when {
        offline -> Text(t("Нет сети для поиска текста"), style = TypeScale.small.style(), color = Theme.textSecondary)
        busy -> Text(t("Ищу текст…"), style = TypeScale.small.style(), color = Theme.textSecondary)
        rows.isEmpty() -> TextAction(t("Найти другие версии текста"), Theme.textSecondary, Modifier.fillMaxWidth()) {
            runAction {
                rows = store.versions(track, scopeKey).filterNot { it.lyrics == manual?.lyrics }
                if (rows.isEmpty()) note = t("Другой текст не найден")
            }
        }
        else -> for (row in rows) {
            val warnings = row.warnings(LyricsQuery.of(track), offset).map {
                when (it) {
                    EditionWarning.Duration -> t("Другая длительность")
                    EditionWarning.Version -> t("Другая версия трека")
                    EditionWarning.Unaligned -> t("Нет синхронизации со словами")
                    EditionWarning.Overrun -> t("Слова выходят за конец трека")
                }
            }
            val time = row.seconds?.toInt()?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" }
            val example = row.lyrics.lines.firstOrNull { !it.isPause }?.text?.take(80)
            val label = (listOfNotNull(row.title, time, example) + warnings).joinToString(" · ")
            TextAction(label, Theme.text, Modifier.fillMaxWidth()) { choose(row) }
        }
    }
    if (note.isNotEmpty()) Text(note, style = TypeScale.small.style(), color = Theme.textSecondary)
}

@Composable
private fun TextAction(text: String, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier.heightIn(min = TextButtonHeight).pressable(onClick = onClick).padding(horizontal = Sp.s3),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = TypeScale.small.style(FontWeight.Medium), color = color, textAlign = TextAlign.Center)
    }
}

/** Деления линейки сдвига: среднее — каждые 100 мс, подпись — каждую секунду (шаг 10 мс). */
private const val MEDIUM_STEPS = 10
private const val MAJOR_STEPS = 100

@Composable
private fun DriftControls(
    found: LyricsState.Found,
    position: () -> Double,
    offset: Double,
    apply: (LyricsDrift?) -> Boolean,
) {
    val source = found.original
    if (!source.synced) return
    val rows = remember(source) { source.lines.filter { !it.isBackground && it.text.isNotBlank() } }
    if (rows.size < 2 || rows.last().start - rows.first().start < 5) return
    var selected by remember(found) { mutableIntStateOf(-1) }
    var first by remember(found) { mutableStateOf<LyricMark?>(null) }
    var error by remember(found) { mutableStateOf("") }
    val row = rows.getOrNull(selected)
    val wide = Modifier.fillMaxWidth()
    if (found.lyrics != source) {
        TextAction(t("Вернуть исходное время строк"), Theme.text, wide) {
            if (!apply(null)) error = t("Не удалось сохранить")
        }
    } else if (row == null) {
        TextAction(t("Настроить по двум отметкам"), Theme.text, wide) {
            val now = position() + offset
            selected = rows.indexOfFirst { it.start >= now }.takeIf { it >= 0 } ?: rows.lastIndex
        }
    } else {
        val anchor = first
        val minimum = anchor?.let { a -> rows.indexOfFirst { it.start - source.lines[a.line].start >= 5 } } ?: 0
        Text(t("Выбери строку и нажми в момент её начала."), color = Theme.textSecondary, style = TypeScale.small.style())
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircleButton(R.drawable.ic_chevron_right, t("Предыдущая строка"), { selected--; error = "" },
                modifier = Modifier.rotate(180f), enabled = selected > minimum, size = NudgeSide, iconSize = NudgeIcon)
            Text(row.text, Modifier.weight(1f), color = Theme.text, textAlign = TextAlign.Center, style = TypeScale.small.style())
            CircleButton(R.drawable.ic_chevron_right, t("Следующая строка"), { selected++; error = "" },
                enabled = selected < rows.lastIndex, size = NudgeSide, iconSize = NudgeIcon)
        }
        TextAction(if (anchor == null) t("Первая отметка") else t("Вторая отметка"), Theme.text, wide) {
            val point = LyricMark(row.id, position())
            if (anchor == null) {
                val next = rows.indexOfFirst { it.start >= row.start + 5 }
                if (next < 0) error = t("Для первой отметки выбери строку ближе к началу.")
                else { first = point; selected = next; error = "" }
            } else if (apply(LyricsDrift(anchor, point))) {
                first = null; selected = -1; error = ""
            } else error = t("Не удалось применить отметки. Проверь строки и время.")
        }
        TextAction(t("Отмена"), Theme.textSecondary, wide) { first = null; selected = -1; error = "" }
    }
    if (error.isNotEmpty()) Text(error, color = Theme.textSecondary, style = TypeScale.small.style())
}

package com.folzy.sonar.features.player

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
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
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
// «Текст добавлен в Sonar». **Менять в обоих местах: iOS, Android.** Размер, стиль, анимация, перевод, транслитерация и
// карточка со строками — не перенесены. Открывается долгим нажатием на текст (как на iPhone).

private val OffsetLabelMinWidth = 70.dp
private val NudgeSide = 44.dp
private val NudgeIcon = 18.dp
private val TextButtonHeight = 44.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LyricsMenuSheet(track: Track, store: LyricsStore, onReload: () -> Unit, onDismiss: () -> Unit) {
    val offsets by store.offsets.collectAsState()
    val state by store.state.collectAsState()
    val trackRef by store.trackRef.collectAsState()
    val offset = LyricsClock.offsetFromMs(offsets[track.ref])
    val seconds = t("с")
    val millis = t("мс")
    val own = (state as? LyricsState.Found)?.lyrics?.source == LyricsServer.SOURCE && trackRef == track.ref

    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Theme.background) {
        Column(
            Modifier.navigationBarsPadding().padding(start = Sp.gutter, end = Sp.gutter, bottom = Sp.s5),
            verticalArrangement = Arrangement.spacedBy(Sp.s3),
        ) {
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
            TextAction(t("Найти текст заново"), Theme.textSecondary, Modifier.fillMaxWidth(), onReload)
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
private fun TextAction(text: String, color: Color, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Row(
        modifier.heightIn(min = TextButtonHeight).pressable(onClick = onClick).padding(horizontal = Sp.s3),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = TypeScale.small.style(FontWeight.Medium), color = color, maxLines = 1)
    }
}

/** Деления линейки сдвига: среднее — каждые 100 мс, подпись — каждую секунду (шаг 10 мс). */
private const val MEDIUM_STEPS = 10
private const val MAJOR_STEPS = 100

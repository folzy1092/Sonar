package com.folzy.sonar.features.home

import com.folzy.sonar.playback.wave.WaveSources
import com.folzy.sonar.core.model.Service
import androidx.annotation.DrawableRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.folzy.sonar.R
import com.folzy.sonar.SonarApp
import com.folzy.sonar.playback.wave.WaveOptionsStore
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.playback.PlayerController
import com.folzy.sonar.playback.wave.WaveMode
import com.folzy.sonar.ui.components.pressable
import com.folzy.sonar.ui.theme.Sp
import com.folzy.sonar.ui.theme.Theme
import com.folzy.sonar.ui.theme.TypeScale

// Настроения Sonar Mix — порт `WaveModeSheet` iPhone (`ios/Sonar/Features/Home/WaveModeSheet.swift`). Режимы те же, что на
// ПК (`wave.rs` MODES) и в `WaveMode`. Плитки в две колонки, у каждой свой цвет: подсветка справа и значок; выбранная —
// контрастная. «Готово» закрывает; настроение меняет только будущие предложения (`PlayerController.setWaveMode`).
// Менять в обоих местах: iOS, Android (значки и цвета — `WaveModeStyle`).

private val TileHeight = 58.dp
private val TileRadius = 20.dp
private val TileGap = Sp.s3
private val TilePadding = Sp.s3
private val TileIcon = 20.dp
private val TileIconGap = Sp.s2
private val WidthSlack = 6.dp
private val DoneHeight = 56.dp
private const val HUE_GLOW_ALPHA = 0.28f
private const val HUE_START = 0.4f

/** Значок и цвет настроения: цвета свои у каждого, от обложки не зависят — плитки различаются. */
object WaveModeStyle {
    @DrawableRes
    fun icon(mode: WaveMode, filled: Boolean): Int = if (filled) filledIcon(mode) else outlineIcon(mode)

    @DrawableRes
    private fun outlineIcon(mode: WaveMode): Int = when (mode) {
        WaveMode.Own -> R.drawable.ic_heart
        WaveMode.Fun -> R.drawable.ic_sun
        WaveMode.Calm, WaveMode.Focus -> R.drawable.ic_headphone
        WaveMode.Sad -> R.drawable.ic_rain
        WaveMode.Hard -> R.drawable.ic_bolt
        WaveMode.Night -> R.drawable.ic_moon
        WaveMode.Sleep -> R.drawable.ic_eye_closed
        WaveMode.Popular -> R.drawable.ic_fire
        WaveMode.Fresh -> R.drawable.ic_leaf
    }

    @DrawableRes
    private fun filledIcon(mode: WaveMode): Int = when (mode) {
        WaveMode.Own -> R.drawable.ic_heart_fill
        WaveMode.Fun -> R.drawable.ic_sun_fill
        WaveMode.Calm, WaveMode.Focus -> R.drawable.ic_headphone_fill
        WaveMode.Sad -> R.drawable.ic_rain_fill
        WaveMode.Hard -> R.drawable.ic_bolt_fill
        WaveMode.Night -> R.drawable.ic_moon_fill
        WaveMode.Sleep -> R.drawable.ic_eye_closed_fill
        WaveMode.Popular -> R.drawable.ic_fire_fill
        WaveMode.Fresh -> R.drawable.ic_leaf_fill
    }

    fun hue(mode: WaveMode): Color = when (mode) {
        WaveMode.Own -> Color(0.96f, 0.55f, 0.66f)
        WaveMode.Fun -> Color(0.98f, 0.82f, 0.40f)
        WaveMode.Calm -> Color(0.55f, 0.78f, 0.85f)
        WaveMode.Sad -> Color(0.60f, 0.62f, 0.95f)
        WaveMode.Hard -> Color(0.95f, 0.45f, 0.38f)
        WaveMode.Night -> Color(0.62f, 0.50f, 0.92f)
        WaveMode.Sleep -> Color(0.60f, 0.72f, 0.98f)
        WaveMode.Popular -> Color(0.98f, 0.60f, 0.35f)
        WaveMode.Focus -> Color(0.55f, 0.88f, 0.62f)
        WaveMode.Fresh -> Color(0.62f, 0.90f, 0.48f)
    }
}

/** Лист настроений; [onDismiss] — закрыть (и по «Готово», и по смахиванию). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WaveModeSheet(player: PlayerController, onDismiss: () -> Unit) {
    val owner = remember(player) { SonarApp.account.ownerGeneration.value }
    var touched by remember(player) { mutableStateOf<WaveMode?>(null) }
    val picked = touched ?: player.waveMode
    fun finish() {
        // Закрытие кнопкой, жестом или Back применяет только явный выбор в текущем профиле.
        if (owner == SonarApp.account.ownerGeneration.value) touched?.let { mode ->
            if (mode != player.waveMode) player.setWaveMode(mode)
        }
        onDismiss()
    }
    val style = TypeScale.body.style(FontWeight.Medium)
    val titles = WaveMode.entries.associateWith { t(it.titleKey) }
    val measurer = rememberTextMeasurer(cacheSize = WaveMode.entries.size)
    val density = LocalDensity.current
    val widest = with(density) {
        titles.values.maxOf { measurer.measure(it, style = style, softWrap = false, maxLines = 1).size.width }.toDp()
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = ::finish, sheetState = sheetState, containerColor = Theme.background) {
        Column(
            Modifier
                .navigationBarsPadding()
                .padding(horizontal = Sp.gutter)
                .padding(top = Sp.s2, bottom = Sp.s3),
        ) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Text(
                    text = t("Настроения"),
                    style = TypeScale.body.style(FontWeight.Medium).copy(fontSize = 17.sp),
                    color = Theme.textSecondary,
                    modifier = Modifier.padding(start = Sp.s1),
                )
                BoxWithConstraints(Modifier.fillMaxWidth().padding(top = 14.dp)) {
                    // На узком экране или с крупным шрифтом оставляем название целиком.
                    // Считаем от доступного контейнера и реального размера шрифта в dp, а не от ориентации.
                    val columns = waveTileColumns(maxWidth.value, TileGap.value,
                        (TilePadding * 2 + TileIcon + TileIconGap + WidthSlack).value, widest.value)
                    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(TileGap)) {
                        WaveMode.entries.chunked(columns).forEach { row ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TileGap)) {
                                row.forEach { mode ->
                                    ModeTile(mode, titles.getValue(mode), style, selected = picked == mode,
                                        onClick = { touched = mode }, modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }
                Text(
                    text = t(picked.subtitleKey),
                    style = TypeScale.body.style().copy(fontSize = 15.sp),
                    color = Theme.textSecondary,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(top = 18.dp),
                )
                MixOptionsRows()
            }
            DoneButton(onClick = ::finish, modifier = Modifier.padding(top = Sp.s2))
        }
    }
}

@Composable
private fun MixOptionsRows() {
    val store = SonarApp.waveMixOptions
    val picked by store.choices.collectAsState()
    val catalog by WaveSources.state.collectAsState()
    Column(Modifier.padding(top = Sp.s4), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        Text(t("Подбор музыки"), color = Theme.text, style = TypeScale.body.style(FontWeight.Bold))
        MixChoices("Сколько нового?", picked.discovery,
            listOf("low" to "Свой круг", "medium" to "Вперемешку", "high" to "Открытия")) {
            store.set(WaveOptionsStore.DISCOVERY, it)
        }
        val hint = when (picked.discovery) {
            "low" -> "В основном те, кого ты уже слушаешь"
            "high" -> "Больше новых имён и смежных жанров"
            else -> "Привычные исполнители и немного открытий"
        }
        Text(text = t(hint), color = Theme.textSecondary, style = TypeScale.body.style())
        MixChoices("Язык треков", picked.language, listOf("any" to "Любой язык", "en" to "Английский", "ru" to "Русский")) {
            store.set(WaveOptionsStore.LANGUAGE, it)
        }
        MixChoices("Жанр", picked.genre, listOf("any" to "Любой жанр", "rap" to "Рэп и хип-хоп")) {
            store.set(WaveOptionsStore.GENRE, it)
        }
        MixChoices("Источник", catalog.service?.raw ?: "any",
            listOf("any" to "Любой сервис") + Service.entries.map { it.id.raw to it.title }) { id ->
            WaveSources.select(Service.entries.firstOrNull { it.id.raw == id }?.id)
        }
        if (picked.filtered || catalog.service != null) {
            Text(text = t("Фильтры сработают при следующем подборе."), color = Theme.textSecondary, style = TypeScale.body.style())
            Text(text = t("Сбросить фильтры"), color = Theme.text,
                modifier = Modifier.pressable(role = Role.Button, onClick = { WaveSources.select(null); store.resetFilters() }).padding(10.dp))
        }
    }
}

@Composable
private fun MixChoices(title: String, current: String, choices: List<Pair<String, String>>, select: (String) -> Unit) {
    Text(t(title), color = Theme.text, style = TypeScale.body.style(FontWeight.SemiBold))
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((key, label) in choices) {
            val checked = current == key
            Row(
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .pressable(role = Role.RadioButton, onClick = { select(key) })
                    .semantics { selected = checked }.background(Theme.raised, RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // Keep both states aligned; selection is exposed on the row, not spoken twice.
                Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                    if (checked) Icon(painterResource(R.drawable.ic_check), contentDescription = null,
                        tint = Theme.accent, modifier = Modifier.size(18.dp))
                }
                Text(text = t(label), color = Theme.text, style = TypeScale.body.style(),
                    modifier = Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun ModeTile(mode: WaveMode, title: String, style: TextStyle, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val hue = WaveModeStyle.hue(mode)
    val haptics = LocalHapticFeedback.current
    val shape = RoundedCornerShape(TileRadius)
    val ink = if (selected) Theme.background else Theme.text
    // подсветка цветом настроения справа, как свет из-за края; выбранная — контрастная заливка темы
    val fill = if (selected) {
        Modifier.background(Theme.text, shape)
    } else {
        Modifier
            .background(Theme.raised, shape)
            .background(
                Brush.horizontalGradient(
                    0f to Color.Transparent,
                    HUE_START to Color.Transparent,
                    1f to hue.copy(alpha = HUE_GLOW_ALPHA),
                ),
                shape,
            )
    }
    Row(
        modifier
            .heightIn(min = TileHeight)
            .pressable(
                scale = 0.96f,
                role = Role.RadioButton,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
            )
            .semantics { this.selected = selected }
            .then(fill)
            .padding(horizontal = TilePadding, vertical = Sp.s2),
        horizontalArrangement = Arrangement.spacedBy(TileIconGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            painterResource(WaveModeStyle.icon(mode, filled = selected)),
            contentDescription = null,
            tint = if (selected) ink else hue,
            modifier = Modifier.size(TileIcon),
        )
        Text(
            text = title,
            style = style,
            color = ink,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun DoneButton(onClick: () -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .heightIn(min = DoneHeight)
            .pressable(scale = 0.97f, onClick = onClick)
            .background(Theme.text, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = t("Готово"),
            style = TypeScale.body.style(FontWeight.SemiBold).copy(fontSize = 19.sp),
            color = Theme.background,
            maxLines = 1,
        )
    }
}

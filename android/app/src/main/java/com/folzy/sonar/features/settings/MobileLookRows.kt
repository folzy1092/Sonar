package com.folzy.sonar.features.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.folzy.sonar.R
import com.folzy.sonar.core.i18n.t
import com.folzy.sonar.ui.theme.*

private val modes = listOf("dark" to "Тёмная", "light" to "Светлая", "system" to "Как в системе")
private val tabs = listOf("standard" to "Стандартный", "rounded" to "Закруглённый", "floating" to "Плавающий", "compact" to "Компактный")
private val miniArt = listOf("cover_color" to "Цвет обложки", "cover" to "Сама обложка", "theme" to "Цвет темы")
private val covers = listOf("circle" to "Круг", "rounded" to "Закруглённая", "hidden" to "Скрыть")
private val corners = listOf("none" to "Нет", "soft" to "Мягкое", "rounded" to "Среднее", "pill" to "Круглое")
private val progress = listOf("line" to "Линия внизу", "fill" to "Заливка фона", "ring" to "Кольцо на обложке")
private val presets = listOf("minimal" to "Тихий", "capsule" to "Капсула", "deck" to "Лента", "standard" to "Обложка")
private val swatches = listOf("track" to "Под трек", "neutral" to "Neutral", "amoled" to "AMOLED") +
    mobileSwatches.keys.map { it to it.replaceFirstChar(Char::uppercaseChar) }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ChoiceRow(title: String, icon: Int, options: List<Pair<String, String>>, selected: String,
                      fallback: String = "Свой", onPick: (String) -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    LinkRow(icon, t(title), t(options.find { it.first == selected }?.second ?: fallback), { open = true })
    if (open) ModalBottomSheet(onDismissRequest = { open = false }, containerColor = Theme.background) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).selectableGroup().padding(bottom = Sp.s4)) {
            Text(t(title), style = TypeScale.sub.style(), color = Theme.text,
                modifier = Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s2).semantics { heading() })
            for ((id, label) in options) {
                val on = selected == id
                Row(Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton) { onPick(id); open = false }
                    .heightIn(min = 48.dp).padding(horizontal = Sp.gutter), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = on, onClick = null)
                    Spacer(Modifier.width(Sp.s3))
                    Text(t(label), style = TypeScale.body.style(), color = Theme.text)
                }
            }
        }
    }
}

/** Equal-width native tiles; a narrow or enlarged layout wraps labels instead of truncating the choice. */
@Composable
private fun ChoiceTiles(options: List<Pair<String, String>>, selected: String, onPick: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(Sp.s2).selectableGroup(), verticalArrangement = Arrangement.spacedBy(Sp.s2)) {
        for (pair in options.chunked(2)) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Sp.s2)) {
            for ((id, label) in pair) {
                val on = id == selected
                Box(Modifier.weight(1f).background(if (on) Theme.accent else Theme.raised, RoundedCornerShape(14.dp))
                    .selectable(on, role = Role.RadioButton) { onPick(id) }.heightIn(min = 48.dp).padding(Sp.s2),
                    contentAlignment = Alignment.Center) {
                    Text(t(label), style = TypeScale.body.style(), color = if (on) Theme.accentInk else Theme.text)
                }
            }
            if (pair.size == 1) Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
internal fun LookThemeRows() {
    val look = LocalMobileLook.current
    SettingsSection(t("Тема")) {
        ChoiceTiles(modes, look.text(MobileLook.MODE)) { look.set(MobileLook.MODE, it) }
        val swatch = if (look.flag(MobileLook.TRACK_COLOR)) "track" else look.text(MobileLook.PRESET)
        ChoiceRow("Цвет", R.drawable.ic_palette, swatches, swatch) {
            if (it == "track") look.set(MobileLook.TRACK_COLOR, true)
            else look.apply(mapOf(MobileLook.TRACK_COLOR to false, MobileLook.PRESET to it))
        }
        if (look.flag(MobileLook.TRACK_COLOR)) ChoiceRow("Сила темы под обложку", R.drawable.ic_contrast,
            listOf("weak" to "Слабо","medium" to "Средне","strong" to "Сильно"),look.text(MobileLook.STRENGTH)) {
            look.set(MobileLook.STRENGTH,it)
        }
        val cover = look.flag(MobileLook.TRACK_COLOR)
        val tints = listOf("calm" to "Спокойно","full" to "Весь интерфейс") + if (cover) listOf("duo" to "Два цвета") else emptyList()
        val tint = look.text(MobileLook.TINT).let { if (!cover && it == "duo") "full" else it }
        ChoiceRow("Подкраска",R.drawable.ic_palette,tints,tint) { look.set(MobileLook.TINT,it) }
        ChoiceRow("Стиль",R.drawable.ic_paint_brush,listOf("classic" to "Классика","echo" to "Эхо","signal" to "Сигнал","edge" to "Грань",
            "tactile" to "Тактиль","monolith" to "Монолит"),look.text(MobileLook.STYLE)) { look.set(MobileLook.STYLE,it) }
        ChoiceRow("Фон", R.drawable.ic_image_plus, listOf("standard" to "Стандартный") + miniArt.filter { it.first != "theme" } +
            listOf("custom" to "Свой"),look.text(MobileLook.BACKDROP)) { look.set(MobileLook.BACKDROP,it) }
        val background = look.text(MobileLook.BACKDROP)
        if (background == "custom") BackdropPhotoRow()
        if (background == "custom" || background == "cover") {
            BackdropSlider("Затемнение",MobileLook.DIM)
            if (android.os.Build.VERSION.SDK_INT >= 31) BackdropSlider("Размытие",MobileLook.BLUR)
        }
    }
}

@Composable
internal fun LookCornerRow() {
    val look = LocalMobileLook.current
    ChoiceRow("Скругление", R.drawable.ic_square, corners, look.mini.corners) { look.set(MobileLook.CORNERS, it) }
}

@Composable
internal fun MotionRow() {
    val look = LocalMobileLook.current
    ToggleRow(R.drawable.ic_wave, t("Анимации"), null, look.flag(MobileLook.MOTION), onChange = { look.set(MobileLook.MOTION, it) })
}

@Composable
internal fun TabLookRows() {
    val look = LocalMobileLook.current
    SettingsSection(t("Стиль вкладок")) {
        ChoiceTiles(tabs, look.text(MobileLook.TAB)) { look.set(MobileLook.TAB, it) }
        RowDivider()
        ToggleRow(R.drawable.ic_palette, t("Подстраивать вкладки"), null, look.flag(MobileLook.ADAPT), onChange = { look.set(MobileLook.ADAPT, it) })
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MiniLookRows() {
    val look = LocalMobileLook.current
    val mini = look.mini
    var showProgress by rememberSaveable { mutableStateOf(false) }
    val bits = MobileLook.flags(mini.progress)
    SettingsCard {
        val preset = MobileLook.presets.entries.firstOrNull { it.value == mini }?.key.orEmpty()
        ChoiceTiles(presets, preset) { look.apply(MobileLook.presets.getValue(it).fields()) }
        RowDivider()
        ChoiceRow("Фон", R.drawable.ic_palette, miniArt, mini.art) { look.set(MobileLook.ART, it) }
        val title = if (bits.isEmpty()) t("Нет") else progress.filter { it.first in bits }.map { t(it.second) }.joinToString(", ")
        LinkRow(R.drawable.ic_wave, t("Индикаторы прогресса"), title, { showProgress = true })
        ChoiceRow("Форма обложки", R.drawable.ic_square, covers, mini.shape) { look.set(MobileLook.SHAPE, it) }
        ChoiceRow("Скругление границ", R.drawable.ic_square, corners, mini.corners) { look.set(MobileLook.CORNERS, it) }
    }
    if (showProgress) ModalBottomSheet(onDismissRequest = { showProgress = false }, containerColor = Theme.background) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = Sp.s4)) {
            Text(t("Индикаторы прогресса"), style = TypeScale.sub.style(), color = Theme.text,
                modifier = Modifier.padding(horizontal = Sp.gutter, vertical = Sp.s2).semantics { heading() })
            ActionRow(t("Нет"), { look.set(MobileLook.PROGRESS, "none"); showProgress = false })
            for ((flag, label) in progress) {
                ToggleRow(R.drawable.ic_wave, t(label), null, flag in bits, onChange = {
                    look.set(MobileLook.PROGRESS, MobileLook.toggle(mini.progress, flag))
                })
            }
        }
    }
}

@Composable
private fun BackdropSlider(title: String, key: String) {
    val look = LocalMobileLook.current
    val current = look.number(key)
    val limit = MobileLook.ranges.getValue(key)
    var draft by remember(current) { mutableFloatStateOf(current.toFloat()) }
    Column(Modifier.fillMaxWidth().padding(horizontal = Sp.s4)) {
        Text(t(title) + ": " + draft.toInt() + (if(key == MobileLook.DIM) "%" else ""), style = TypeScale.body.style(), color = Theme.text)
        Slider(value = draft, onValueChange = { draft = it }, valueRange = limit.first.toFloat()..limit.last.toFloat(),
            steps = limit.last / (if (key == MobileLook.DIM) 5 else 1) - 1,
            onValueChangeFinished = { look.set(key, draft.toInt()) })
    }
}
